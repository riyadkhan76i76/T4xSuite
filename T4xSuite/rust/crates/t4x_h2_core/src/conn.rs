//! One connection per HTTP/2 hop. All methods run synchronously on the caller.
#[cfg(test)]
mod tests;

use crate::{
    H2Error::{self, *},
    Header, Headers,
    bridge::{Meta, validate},
    frame::*,
    hpack::{DEFAULT_TABLE_SIZE, Decoder, Encoder, MAX_TABLE_SIZE},
};
use std::{
    collections::{BTreeMap, VecDeque},
    mem,
    time::{Duration, Instant},
};

const INITIAL: i64 = 65535;
const MAX_MEMORY: usize = 4 * 1024 * 1024;
const MAX_EVENTS: usize = 4096;
const MAX_BLOCK: usize = 256 * 1024;
const MAX_STREAMS: usize = 4096;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role {
    Client,
    Server,
}

#[derive(Clone, Copy, Debug)]
pub struct Config {
    pub max_concurrent_streams: usize,
    pub max_header_list_size: usize,
    pub header_table_size: usize,
    pub enable_push: bool,
    /// Receive credit per stream. Larger windows also raise connection credit.
    pub initial_window_size: u32,
    /// Largest inbound frame payload advertised to the peer.
    pub max_frame_size: usize,
    /// Reject surrounding whitespace and connection-specific header fields.
    pub strict_validation: bool,
}
impl Default for Config {
    fn default() -> Self {
        Self {
            max_concurrent_streams: 100,
            max_header_list_size: 65536,
            header_table_size: DEFAULT_TABLE_SIZE,
            enable_push: false,
            initial_window_size: 1_048_576,
            max_frame_size: DEFAULT_MAX_FRAME,
            strict_validation: true,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StreamState {
    Idle,
    ReservedLocal,
    ReservedRemote,
    Open,
    HalfClosedLocal,
    HalfClosedRemote,
    Closed,
}

#[derive(Debug, PartialEq, Eq)]
pub enum H2Event {
    RequestHeaders {
        stream_id: u32,
        headers: Headers,
    },
    RequestData {
        stream_id: u32,
        payload: Vec<u8>,
        flow_len: u32,
    },
    RequestEnd {
        stream_id: u32,
    },
    ResponseHeaders {
        stream_id: u32,
        headers: Headers,
    },
    ResponseData {
        stream_id: u32,
        payload: Vec<u8>,
        flow_len: u32,
    },
    ResponseEnd {
        stream_id: u32,
    },
    Trailers {
        stream_id: u32,
        headers: Headers,
    },
    StreamReset {
        stream_id: u32,
        error_code: u32,
    },
    PushPromise {
        stream_id: u32,
        promised_id: u32,
        headers: Headers,
    },
    Goaway {
        last_stream_id: u32,
        error_code: u32,
    },
    /// Discarded DATA, including padding. Connection credit was already returned.
    DiscardedData {
        stream_id: u32,
        flow_len: u32,
    },
}

fn list_size(headers: &[Header]) -> usize {
    headers
        .iter()
        .fold(0usize, |n, h| n.saturating_add(h.size()))
}
impl H2Event {
    fn cost(&self) -> usize {
        match self {
            Self::RequestHeaders { headers, .. }
            | Self::ResponseHeaders { headers, .. }
            | Self::Trailers { headers, .. }
            | Self::PushPromise { headers, .. } => list_size(headers),
            Self::RequestData { payload, .. } | Self::ResponseData { payload, .. } => payload.len(),
            _ => 0,
        }
    }
}

#[derive(Clone, Copy, Default)]
struct Message {
    started: bool,
    closed: bool,
    remaining: Option<u64>,
}
impl Message {
    fn headers(
        &mut self,
        meta: &Meta<'_>,
        end: bool,
        head: bool,
        connect: bool,
    ) -> Result<(), H2Error> {
        if self.closed {
            return Err(StreamClosed);
        }
        if self.started {
            if !end {
                return Err(ProtocolError);
            }
        } else if meta.status.is_some_and(|s| s < 200) {
            return if end { Err(ProtocolError) } else { Ok(()) };
        } else {
            self.started = true;
            self.remaining = match meta.status {
                Some(204 | 304) => Some(0),
                Some(_) if head => Some(0),
                Some(200..=299) if connect => None,
                _ => meta.content_length,
            };
        }
        self.data(0, end)
    }
    fn data(&mut self, len: usize, end: bool) -> Result<(), H2Error> {
        if self.closed {
            return Err(StreamClosed);
        }
        if !self.started {
            return Err(ProtocolError);
        }
        if let Some(n) = self.remaining {
            let left = n.checked_sub(len as u64).ok_or(ProtocolError)?;
            if end && left != 0 {
                return Err(ProtocolError);
            }
            self.remaining = Some(left);
        }
        self.closed = end;
        Ok(())
    }
}

struct Stream {
    local: Message,
    remote: Message,
    head: bool,
    connect: bool,
    reserved: Option<StreamState>,
    send: i64,
    recv: i64,
    pending: VecDeque<u8>,
    trailers: Option<Headers>,
}
impl Stream {
    fn new(send: i64, recv: i64) -> Self {
        Self {
            local: Message::default(),
            remote: Message::default(),
            head: false,
            connect: false,
            reserved: None,
            send,
            recv,
            pending: VecDeque::new(),
            trailers: None,
        }
    }
    fn state(&self) -> StreamState {
        if let Some(state) = self.reserved {
            return state;
        }
        match (
            self.local.closed && self.pending.is_empty() && self.trailers.is_none(),
            self.remote.closed,
        ) {
            (true, true) => StreamState::Closed,
            (true, false) => StreamState::HalfClosedLocal,
            (false, true) => StreamState::HalfClosedRemote,
            (false, false) => StreamState::Open,
        }
    }
    fn headers(&mut self, local: bool, meta: &Meta<'_>, end: bool) -> Result<(), H2Error> {
        let msg = if local {
            &mut self.local
        } else {
            &mut self.remote
        };
        let mut next = *msg;
        next.headers(meta, end, self.head, self.connect)?;
        *msg = next;
        if let Some(method) = meta.method {
            self.head = method == "HEAD";
            self.connect = method == "CONNECT";
        }
        self.reserved = None;
        Ok(())
    }
    fn queued(&self) -> usize {
        // Even an empty trailer list needs a HEADERS frame on the wire.
        self.pending.len().saturating_add(
            self.trailers
                .as_deref()
                .map_or(0, |h| list_size(h).saturating_add(9)),
        )
    }
}

struct Block {
    id: u32,
    end: bool,
    promise: Option<u32>,
    bytes: Vec<u8>,
    fragments: usize,
}

/// Fixed burst budget shared across reads, including fragmented frames and ACKs.
struct ControlBudget {
    start: Instant,
    count: u32,
}
impl ControlBudget {
    fn charge(&mut self, amount: u32) -> Result<(), H2Error> {
        if self.start.elapsed() >= Duration::from_secs(1) {
            self.start = Instant::now();
            self.count = 0;
        }
        self.count = self.count.saturating_add(amount);
        if self.count > 128 {
            return Err(EnhanceYourCalm);
        }
        Ok(())
    }
}

pub struct Connection {
    role: Role,
    config: Config,
    encoder: Encoder,
    decoder: Decoder,
    preface: usize,
    got_settings: bool,
    acknowledged: bool,
    peer_limit: Option<u32>,
    peer_headers: usize,
    peer_push: bool,
    peer_connect_protocol: bool,
    peer_initial: i64,
    peer_max_frame: usize,
    input: Vec<u8>,
    block: Option<Block>,
    output: Vec<u8>,
    events: VecDeque<H2Event>,
    event_bytes: usize,
    streams: BTreeMap<u32, Stream>,
    // Unconsumed DATA on live streams, including pad lengths and padding.
    debt: BTreeMap<u32, u32>,
    send: i64,
    recv: i64,
    queued: usize,
    last_local: u32,
    last_remote: u32,
    sent_goaway: Option<u32>,
    received_goaway: Option<u32>,
    failed: bool,
    controls: ControlBudget,
}

impl Connection {
    /// Queues the client magic (client only), SETTINGS and any extra connection credit.
    pub fn new(role: Role, config: Config) -> Result<Self, H2Error> {
        if config.max_concurrent_streams > MAX_STREAMS
            || config.max_header_list_size > MAX_BLOCK
            || config.header_table_size > MAX_TABLE_SIZE
            || config.initial_window_size > MAX_ID
            || !(DEFAULT_MAX_FRAME..=MAX_FRAME).contains(&config.max_frame_size)
        {
            return Err(InvalidConfig);
        }
        let mut output = Vec::new();
        let mut settings = Vec::new();
        if role == Role::Client {
            output.extend_from_slice(PREFACE);
            settings.extend_from_slice(&[0, 2, 0, 0, 0, u8::from(config.enable_push)]);
        } else {
            // RFC 8441 clients wait for SETTINGS_ENABLE_CONNECT_PROTOCOL.
            settings.extend_from_slice(&[0, 8, 0, 0, 0, 1]);
        }
        for (key, value) in [
            (1, config.header_table_size as u32),
            (3, config.max_concurrent_streams as u32),
            (4, config.initial_window_size),
            (5, config.max_frame_size as u32),
            (6, config.max_header_list_size as u32),
        ] {
            if (key == 4 && value == INITIAL as u32)
                || (key == 5 && value == DEFAULT_MAX_FRAME as u32)
            {
                continue;
            }
            settings.extend_from_slice(&[0, key]);
            settings.extend_from_slice(&value.to_be_bytes());
        }
        write(&mut output, SETTINGS, 0, 0, &settings);
        let extra = config.initial_window_size.saturating_sub(INITIAL as u32);
        if extra != 0 {
            write(&mut output, WINDOW_UPDATE, 0, 0, &extra.to_be_bytes());
        }
        let decoder_size = if config.header_table_size == 0 {
            0
        } else {
            DEFAULT_TABLE_SIZE
        };
        Ok(Self {
            role,
            config,
            output,
            encoder: Encoder::new(DEFAULT_TABLE_SIZE, true)?,
            decoder: Decoder::new(decoder_size, config.max_header_list_size)?,
            preface: if role == Role::Server {
                0
            } else {
                PREFACE.len()
            },
            got_settings: false,
            acknowledged: false,
            peer_limit: None,
            peer_headers: usize::MAX,
            peer_push: true,
            peer_connect_protocol: false,
            peer_initial: INITIAL,
            peer_max_frame: DEFAULT_MAX_FRAME,
            input: Vec::new(),
            block: None,
            events: VecDeque::new(),
            event_bytes: 0,
            streams: BTreeMap::new(),
            debt: BTreeMap::new(),
            send: INITIAL,
            recv: INITIAL.max(i64::from(config.initial_window_size)),
            queued: 0,
            last_local: 0,
            last_remote: 0,
            sent_goaway: None,
            received_goaway: None,
            failed: false,
            controls: ControlBudget {
                start: Instant::now(),
                count: 0,
            },
        })
    }
    fn new_stream(&self) -> Stream {
        Stream::new(
            self.peer_initial,
            i64::from(self.config.initial_window_size),
        )
    }
    pub fn poll_event(&mut self) -> Option<H2Event> {
        let event = self.events.pop_front()?;
        self.event_bytes = self.event_bytes.saturating_sub(event.cost());
        Some(event)
    }
    fn event(&mut self, event: H2Event) -> Result<(), H2Error> {
        let total = self.event_bytes.saturating_add(event.cost());
        if self.events.len() >= MAX_EVENTS || total > MAX_MEMORY {
            return Err(EnhanceYourCalm);
        }
        self.event_bytes = total;
        self.events.push_back(event);
        Ok(())
    }
    pub fn take_outbound_bytes(&mut self) -> Vec<u8> {
        if !self.failed && self.queued > 0 {
            self.flush_all();
        }
        mem::take(&mut self.output)
    }
    pub fn pending_bytes(&self) -> usize {
        self.queued
    }
    /// Check this before initiating extended CONNECT on a client connection.
    pub fn peer_enable_connect_protocol(&self) -> bool {
        self.peer_connect_protocol
    }
    /// Unset until the peer sends SETTINGS_MAX_CONCURRENT_STREAMS (ID 3).
    pub fn peer_max_concurrent_streams(&self) -> Option<u32> {
        self.peer_limit
    }
    fn local_id(&self, id: u32) -> bool {
        (id & 1 == 1) == (self.role == Role::Client)
    }
    pub fn stream_state(&self, id: u32) -> StreamState {
        if let Some(s) = self.streams.get(&id) {
            return s.state();
        }
        let last = if self.local_id(id) {
            self.last_local
        } else {
            self.last_remote
        };
        if id <= last {
            StreamState::Closed
        } else {
            StreamState::Idle
        }
    }
    fn can_open(&self, local: bool) -> bool {
        let limit = if local {
            self.peer_limit
                .map_or(usize::MAX, |limit| limit as usize)
                .min(self.config.max_concurrent_streams)
        } else {
            self.config.max_concurrent_streams
        };
        self.streams
            .iter()
            .filter(|(id, s)| s.reserved.is_none() && self.local_id(**id) == local)
            .count()
            < limit
    }
    fn can_reserve(&self) -> bool {
        self.streams
            .values()
            .filter(|s| s.reserved.is_some())
            .count()
            < self.config.max_concurrent_streams
    }
    fn remove(&mut self, id: u32) {
        if let Some(s) = self.streams.remove(&id) {
            self.queued = self.queued.saturating_sub(s.queued());
        }
        if let Some(bytes) = self.debt.remove(&id) {
            self.credit_connection(bytes);
        }
    }
    // Only return bytes previously debited from the connection window.
    fn credit_connection(&mut self, bytes: u32) {
        if bytes != 0 {
            self.recv = self.recv.saturating_add(i64::from(bytes));
            write(&mut self.output, WINDOW_UPDATE, 0, 0, &bytes.to_be_bytes());
        }
    }
    fn reap(&mut self, id: u32) {
        if self.stream_state(id) == StreamState::Closed {
            self.remove(id);
        }
    }
    fn room(&self, bytes: usize) -> Result<(), H2Error> {
        if self.failed {
            return Err(ConnectionClosed);
        }
        if bytes > MAX_MEMORY.saturating_sub(self.output.len()) {
            return Err(Backpressure);
        }
        Ok(())
    }

    /// A receive error is terminal. Drain the final GOAWAY before closing.
    pub fn recv_bytes(&mut self, data: &[u8]) -> Result<(), H2Error> {
        if self.failed {
            return Err(ConnectionClosed);
        }
        if let Err(e) = self.receive(data) {
            self.failed = true;
            self.goaway(
                self.sent_goaway.unwrap_or(MAX_ID).min(self.last_remote),
                e.code(),
            );
            return Err(e);
        }
        Ok(())
    }
    fn receive(&mut self, mut data: &[u8]) -> Result<(), H2Error> {
        let magic = &PREFACE[self.preface..];
        let n = magic.len().min(data.len());
        if data[..n] != magic[..n] {
            return Err(ProtocolError);
        }
        self.preface = self.preface.saturating_add(n);
        data = &data[n..];
        while !data.is_empty() {
            if self.output.len() > MAX_MEMORY + 65536 {
                return Err(EnhanceYourCalm);
            }
            if self.input.is_empty()
                && let Some((frame, n)) = Frame::parse(data, self.config.max_frame_size)?
            {
                self.process(frame)?;
                data = &data[n..];
                continue;
            }
            // Buffer at most one incomplete wire frame, independent of caller read size.
            if self.input.len() < 9 {
                let take = 9usize.saturating_sub(self.input.len()).min(data.len());
                self.input.extend_from_slice(&data[..take]);
                data = &data[take..];
                if self.input.len() < 9 {
                    break;
                }
            }
            let total = length(&self.input, self.config.max_frame_size)?.saturating_add(9);
            let take = total.saturating_sub(self.input.len()).min(data.len());
            self.input.extend_from_slice(&data[..take]);
            data = &data[take..];
            if self.input.len() == total {
                let mut buf = mem::take(&mut self.input);
                let (frame, _) =
                    Frame::parse(&buf, self.config.max_frame_size)?.ok_or(FrameSizeError)?;
                self.process(frame)?;
                buf.clear();
                self.input = buf;
            }
        }
        Ok(())
    }
    fn process(&mut self, f: Frame<'_>) -> Result<(), H2Error> {
        let id = f.stream_id;
        let ack = f.flags & ACK != 0;
        if !self.got_settings && (f.kind != SETTINGS || ack) {
            return Err(ProtocolError);
        }
        if self.block.as_ref().map(|b| b.id) != (f.kind == CONTINUATION).then_some(id) {
            return Err(ProtocolError);
        }
        let body = match f.body() {
            Err(FrameSizeError) if f.kind == PRIORITY => return self.reset(id, FrameSizeError),
            result => result?,
        };
        match body {
            Body::Settings(data) => self.settings(data, ack),
            Body::Ping(bytes) => {
                self.controls.charge(1)?;
                if !ack {
                    write(&mut self.output, PING, ACK, 0, bytes);
                }
                Ok(())
            }
            Body::Data(bytes) => {
                self.data(id, bytes, f.payload.len() as u32, f.flags & END_STREAM != 0)
            }
            Body::Headers { fragment, .. } => self.fragment(f, fragment, None),
            Body::PushPromise {
                promised_id,
                fragment,
            } => self.fragment(f, fragment, Some(promised_id)),
            Body::Continuation(fragment) => self.fragment(f, fragment, None),
            Body::Reset(error_code) => {
                if self.stream_state(id) == StreamState::Idle {
                    return Err(ProtocolError);
                }
                if self.streams.contains_key(&id) {
                    self.remove(id);
                    self.event(H2Event::StreamReset {
                        stream_id: id,
                        error_code,
                    })?;
                }
                Ok(())
            }
            Body::WindowUpdate(n) => self.update(id, n),
            Body::Goaway {
                last_stream_id,
                error_code,
                ..
            } => {
                if self
                    .received_goaway
                    .is_some_and(|last| last_stream_id > last)
                {
                    return Err(ProtocolError);
                }
                self.received_goaway = Some(last_stream_id);
                let unprocessed: Vec<_> = self
                    .streams
                    .keys()
                    .copied()
                    .filter(|&sid| sid > last_stream_id && self.local_id(sid))
                    .collect();
                for sid in unprocessed {
                    self.remove(sid);
                }
                self.event(H2Event::Goaway {
                    last_stream_id,
                    error_code,
                })
            }
            // RFC 9113 deprecates the RFC 7540 dependency tree.
            Body::Priority(_) | Body::Unknown => Ok(()),
        }
    }
    fn settings(&mut self, data: &[u8], ack: bool) -> Result<(), H2Error> {
        if data.len() > 6 * 64 {
            return Err(EnhanceYourCalm);
        }
        self.controls
            .charge(1u32.saturating_add(data.len() as u32 / 6))?;
        if ack {
            if self.acknowledged {
                return Err(ProtocolError);
            }
            self.acknowledged = true;
            return self
                .decoder
                .set_max_table_size(self.config.header_table_size);
        }
        self.got_settings = true;
        for &[a, b, c, d, e, f] in data.as_chunks::<6>().0 {
            let val = u32::from_be_bytes([c, d, e, f]);
            match u16::from_be_bytes([a, b]) {
                1 => self.encoder.set_max_table_size(val as usize),
                2 if val > 1 || (self.role == Role::Client && val == 1) => {
                    return Err(ProtocolError);
                }
                2 => self.peer_push = val != 0,
                3 => self.peer_limit = Some(val),
                4 => {
                    if val > MAX_ID {
                        return Err(FlowControlError);
                    }
                    let delta = i64::from(val).saturating_sub(self.peer_initial);
                    for s in self.streams.values_mut() {
                        s.send = s.send.checked_add(delta).ok_or(FlowControlError)?;
                        if s.send > i64::from(MAX_ID) {
                            return Err(FlowControlError);
                        }
                    }
                    self.peer_initial = i64::from(val);
                }
                5 if !(DEFAULT_MAX_FRAME..=MAX_FRAME).contains(&(val as usize)) => {
                    return Err(ProtocolError);
                }
                5 => self.peer_max_frame = val as usize,
                6 => self.peer_headers = val as usize,
                8 if val > 1 || (self.peer_connect_protocol && val == 0) => {
                    return Err(ProtocolError);
                }
                8 => self.peer_connect_protocol = val == 1,
                _ => (),
            }
        }
        write(&mut self.output, SETTINGS, ACK, 0, &[]);
        self.flush_all();
        Ok(())
    }

    fn fragment(
        &mut self,
        f: Frame<'_>,
        fragment: &[u8],
        promise: Option<u32>,
    ) -> Result<(), H2Error> {
        let mut block = self.block.take().unwrap_or_else(|| Block {
            id: f.stream_id,
            end: f.kind == HEADERS && f.flags & END_STREAM != 0,
            promise,
            bytes: Vec::new(),
            fragments: 0,
        });
        block.fragments = block.fragments.saturating_add(1);
        if block.fragments > 128 || block.bytes.len().saturating_add(fragment.len()) > MAX_BLOCK {
            return Err(EnhanceYourCalm);
        }
        if f.flags & END_HEADERS == 0 {
            block.bytes.extend_from_slice(fragment);
            self.block = Some(block);
            return Ok(());
        }
        let fields = if block.bytes.is_empty() {
            self.decoder.decode(fragment)?
        } else {
            block.bytes.extend_from_slice(fragment);
            self.decoder.decode(&block.bytes)?
        };
        if let Some(promised) = block.promise {
            return self.promise(block.id, promised, fields);
        }
        self.headers(block.id, fields, block.end)
    }
    fn promise(&mut self, id: u32, promised: u32, headers: Headers) -> Result<(), H2Error> {
        if self.role != Role::Client
            || (!self.config.enable_push && self.acknowledged)
            || self.local_id(promised)
            || promised <= self.last_remote
            || !self.local_id(id)
            || !matches!(
                self.stream_state(id),
                StreamState::Open | StreamState::HalfClosedLocal | StreamState::Closed
            )
        {
            return Err(ProtocolError);
        }
        self.last_remote = promised;
        if !self.config.enable_push
            || !self.can_reserve()
            || self.sent_goaway.is_some()
            || self.stream_state(id) == StreamState::Closed
        {
            return self.reset(promised, RefusedStream);
        }
        let mut stream = self.new_stream();
        let Ok(meta) = validate(&headers, Some(true), false, self.config.strict_validation) else {
            return self.reset(promised, ProtocolError);
        };
        if !matches!(meta.method, Some("GET" | "HEAD"))
            || stream.headers(true, &meta, true).is_err()
        {
            return self.reset(promised, ProtocolError);
        }
        stream.reserved = Some(StreamState::ReservedRemote);
        self.streams.insert(promised, stream);
        self.event(H2Event::PushPromise {
            stream_id: id,
            promised_id: promised,
            headers,
        })
    }
    fn headers(&mut self, id: u32, mut headers: Headers, end: bool) -> Result<(), H2Error> {
        let request = self.role == Role::Server;
        match self.stream_state(id) {
            StreamState::Idle => {
                if !request || self.local_id(id) {
                    return Err(ProtocolError);
                }
                self.last_remote = id;
                if self.sent_goaway.is_some() || !self.can_open(false) {
                    return self.reset(id, RefusedStream);
                }
                self.streams.insert(id, self.new_stream());
            }
            StreamState::ReservedLocal => return Err(ProtocolError),
            // HPACK was processed even for in-flight frames after a reset.
            StreamState::Closed => return Ok(()),
            StreamState::HalfClosedRemote => return self.reset(id, StreamClosed),
            StreamState::ReservedRemote if !self.can_open(false) => {
                return self.reset(id, RefusedStream);
            }
            _ => (),
        }
        let stream = self.streams.get_mut(&id).ok_or(ProtocolError)?;
        let trailers = stream.remote.started;
        // Some origins send a redundant zero length on 204. Require :status first so
        // removing the field cannot conceal a misordered pseudo-header.
        if self.role == Role::Client
            && !self.config.strict_validation
            && !trailers
            && let Some((status, rest)) = headers.split_first()
            && status.name == b":status"
            && status.value == b"204"
            && !rest.iter().any(|h| h.name == b":status")
        {
            let mut lengths = headers
                .iter()
                .enumerate()
                .filter(|(_, h)| h.name == b"content-length");
            if let Some((index, field)) = lengths.next()
                && field.value == b"0"
                && lengths.next().is_none()
            {
                headers.remove(index);
            }
        }
        let Ok(meta) = validate(
            &headers,
            Some(request),
            trailers,
            self.config.strict_validation,
        ) else {
            return self.reset(id, ProtocolError);
        };
        if let Err(e) = stream.headers(false, &meta, end) {
            return self.reset(id, e);
        }
        let event = if trailers {
            H2Event::Trailers {
                stream_id: id,
                headers,
            }
        } else if request {
            H2Event::RequestHeaders {
                stream_id: id,
                headers,
            }
        } else {
            H2Event::ResponseHeaders {
                stream_id: id,
                headers,
            }
        };
        self.event(event)?;
        if end {
            self.end(id)?;
        }
        Ok(())
    }
    fn end(&mut self, id: u32) -> Result<(), H2Error> {
        self.reap(id);
        self.event(if self.role == Role::Server {
            H2Event::RequestEnd { stream_id: id }
        } else {
            H2Event::ResponseEnd { stream_id: id }
        })
    }
    fn data(&mut self, id: u32, bytes: &[u8], flow_len: u32, end: bool) -> Result<(), H2Error> {
        if matches!(
            self.stream_state(id),
            StreamState::Idle | StreamState::ReservedLocal | StreamState::ReservedRemote
        ) {
            return Err(ProtocolError);
        }
        self.recv = self.recv.saturating_sub(i64::from(flow_len));
        if self.recv < 0 {
            return Err(FlowControlError);
        }
        let result = if let Some(s) = self.streams.get_mut(&id) {
            s.recv = s.recv.saturating_sub(i64::from(flow_len));
            if s.recv < 0 {
                Err(FlowControlError)
            } else {
                s.remote.data(bytes.len(), end)
            }
        } else {
            Err(StreamClosed)
        };
        if let Err(e) = result {
            self.credit_connection(flow_len);
            if flow_len != 0 {
                self.event(H2Event::DiscardedData {
                    stream_id: id,
                    flow_len,
                })?;
            }
            if !self.streams.contains_key(&id) {
                return Ok(());
            }
            return self.reset(id, e);
        }
        if flow_len != 0 {
            let debt = self.debt.entry(id).or_default();
            *debt = debt.checked_add(flow_len).ok_or(FlowControlError)?;
        }
        let payload = bytes.to_vec();
        self.event(if self.role == Role::Server {
            H2Event::RequestData {
                stream_id: id,
                payload,
                flow_len,
            }
        } else {
            H2Event::ResponseData {
                stream_id: id,
                payload,
                flow_len,
            }
        })?;
        if end {
            self.end(id)?;
        }
        Ok(())
    }
    /// Return credit for consumed DATA, including pad length and padding.
    /// Late consumption after stream removal is a no-op. Its credit was returned on close.
    pub fn consume_window(&mut self, id: u32, bytes: u32) -> Result<(), H2Error> {
        if bytes == 0 || (id != 0 && self.stream_state(id) == StreamState::Closed) {
            return Ok(());
        }
        self.room(26)?;
        let debt = self.debt.get_mut(&id).ok_or(FlowControlError)?;
        *debt = debt.checked_sub(bytes).ok_or(FlowControlError)?;
        if *debt == 0 {
            self.debt.remove(&id);
        }
        self.credit_connection(bytes);
        if let Some(s) = self.streams.get_mut(&id)
            && !s.remote.closed
        {
            s.recv = s.recv.saturating_add(i64::from(bytes));
            write(&mut self.output, WINDOW_UPDATE, 0, id, &bytes.to_be_bytes());
        }
        Ok(())
    }
    fn update(&mut self, id: u32, n: u32) -> Result<(), H2Error> {
        if n == 0 {
            if self.streams.contains_key(&id) {
                return self.reset(id, ProtocolError);
            }
            return Err(ProtocolError);
        }
        if id == 0 {
            self.send = self.send.saturating_add(i64::from(n));
            if self.send > i64::from(MAX_ID) {
                return Err(FlowControlError);
            }
            self.flush_all();
        } else if let Some(s) = self.streams.get_mut(&id) {
            if s.reserved == Some(StreamState::ReservedRemote) {
                return Err(ProtocolError);
            }
            s.send = s.send.saturating_add(i64::from(n));
            if s.send > i64::from(MAX_ID) {
                return self.reset(id, FlowControlError);
            }
            self.flush(id);
        } else if self.stream_state(id) == StreamState::Idle {
            return Err(ProtocolError);
        }
        Ok(())
    }

    fn check_outgoing(&self, fields: &[Header]) -> Result<usize, H2Error> {
        let size = list_size(fields);
        if size > self.config.max_header_list_size.min(self.peer_headers) {
            return Err(HeaderListTooLarge);
        }
        // Raw strings are the upper bound. Per-field integer overhead fits
        // within the 32-byte list charge. Leave space for fragment headers.
        self.room(size.saturating_add(256))?;
        Ok(size)
    }
    fn emit_headers(&mut self, id: u32, fields: &[Header], end: bool, promise: Option<u32>) {
        let encoded = self.encoder.encode(fields);
        let mut bytes = encoded.as_slice();
        let mut kind = if promise.is_some() {
            PUSH_PROMISE
        } else {
            HEADERS
        };
        let mut flags = if end { END_STREAM } else { 0 };
        let mut prefix = promise;
        loop {
            let prefix_len = if prefix.is_some() { 4 } else { 0 };
            let n = bytes
                .len()
                .min(self.peer_max_frame.saturating_sub(prefix_len));
            let (payload, rest) = bytes.split_at(n);
            if rest.is_empty() {
                flags |= END_HEADERS;
            }
            write_header(
                &mut self.output,
                kind,
                flags,
                id,
                n.saturating_add(prefix_len),
            );
            if let Some(promised) = prefix.take() {
                self.output.extend_from_slice(&promised.to_be_bytes());
            }
            self.output.extend_from_slice(payload);
            if rest.is_empty() {
                break;
            }
            kind = CONTINUATION;
            flags = 0;
            bytes = rest;
        }
    }
    pub fn send_push_promise(
        &mut self,
        id: u32,
        promised: u32,
        fields: &[Header],
    ) -> Result<(), H2Error> {
        self.check_outgoing(fields)?;
        if self.role != Role::Server
            || !self.peer_push
            || promised > MAX_ID
            || !self.local_id(promised)
            || promised <= self.last_local
            || self.local_id(id)
            || !matches!(
                self.stream_state(id),
                StreamState::Open | StreamState::HalfClosedRemote
            )
        {
            return Err(ProtocolError);
        }
        if self.received_goaway.is_some() || self.sent_goaway.is_some() || !self.can_reserve() {
            return Err(RefusedStream);
        }
        let meta = validate(fields, Some(true), false, self.config.strict_validation)?;
        if !matches!(meta.method, Some("GET" | "HEAD")) {
            return Err(ProtocolError);
        }
        let mut stream = self.new_stream();
        stream.headers(false, &meta, true)?;
        stream.reserved = Some(StreamState::ReservedLocal);
        self.last_local = promised;
        self.streams.insert(promised, stream);
        self.emit_headers(id, fields, false, Some(promised));
        Ok(())
    }
    pub fn send_headers(&mut self, id: u32, fields: &[Header], end: bool) -> Result<(), H2Error> {
        let size = self.check_outgoing(fields)?;
        if id == 0 || id > MAX_ID {
            return Err(ProtocolError);
        }
        let request = self.role == Role::Client;
        if self.stream_state(id) == StreamState::ReservedLocal && !self.can_open(true) {
            return Err(RefusedStream);
        }
        if let Some(stream) = self.streams.get_mut(&id) {
            if stream.local.closed {
                return Err(StreamClosed);
            }
            let meta = validate(
                fields,
                Some(request),
                stream.local.started,
                self.config.strict_validation,
            )?;
            if !stream.pending.is_empty() {
                let queued = self.queued.saturating_add(size).saturating_add(9);
                if queued > MAX_MEMORY {
                    return Err(Backpressure);
                }
                stream.headers(true, &meta, end)?;
                // Defer HPACK mutations until these trailers reach the wire.
                stream.trailers = Some(fields.to_vec());
                self.queued = queued;
                return Ok(());
            }
            stream.headers(true, &meta, end)?;
        } else {
            if self.stream_state(id) == StreamState::Closed {
                return Err(StreamClosed);
            }
            if !request || !self.local_id(id) {
                return Err(ProtocolError);
            }
            if self.received_goaway.is_some() || self.sent_goaway.is_some() || !self.can_open(true)
            {
                return Err(RefusedStream);
            }
            let meta = validate(fields, Some(true), false, self.config.strict_validation)?;
            let mut s = self.new_stream();
            s.headers(true, &meta, end)?;
            self.last_local = id;
            self.streams.insert(id, s);
        }
        self.emit_headers(id, fields, end, None);
        self.reap(id);
        Ok(())
    }
    /// On Backpressure no part of this call has been accepted. Retry after
    /// draining output or receiving more peer credit.
    pub fn send_data(&mut self, id: u32, payload: &[u8], end: bool) -> Result<(), H2Error> {
        self.room(9)?;
        if payload.len() > MAX_MEMORY.saturating_sub(self.queued) {
            return Err(Backpressure);
        }
        let s = self.streams.get_mut(&id).ok_or(StreamClosed)?;
        s.local.data(payload.len(), end)?;
        if payload.is_empty() && s.pending.is_empty() {
            write(
                &mut self.output,
                DATA,
                if end { END_STREAM } else { 0 },
                id,
                &[],
            );
            self.reap(id);
            return Ok(());
        }
        // Fast path for streaming: copy straight into the wire buffer. Only
        // retain bytes that cannot yet be sent, in stream order.
        let mut rest = payload;
        if s.pending.is_empty() {
            while !rest.is_empty() && self.send > 0 && s.send > 0 {
                let room = MAX_MEMORY.saturating_sub(self.output.len().saturating_add(9));
                let n = rest
                    .len()
                    .min(self.peer_max_frame)
                    .min(self.send.min(s.send) as usize)
                    .min(room);
                if n == 0 {
                    break;
                }
                let (part, tail) = rest.split_at(n);
                write(
                    &mut self.output,
                    DATA,
                    if end && tail.is_empty() {
                        END_STREAM
                    } else {
                        0
                    },
                    id,
                    part,
                );
                self.send = self.send.saturating_sub(n as i64);
                s.send = s.send.saturating_sub(n as i64);
                rest = tail;
            }
        }
        if !rest.is_empty() {
            s.pending.extend(rest);
            self.queued = self.queued.saturating_add(rest.len());
        }
        self.reap(id);
        Ok(())
    }
    fn flush_all(&mut self) {
        if self.queued == 0 {
            return;
        }
        let ids: Vec<_> = self
            .streams
            .iter()
            .filter(|(_, s)| s.queued() != 0)
            .map(|(&id, _)| id)
            .collect();
        for id in ids {
            self.flush(id);
        }
    }
    fn flush(&mut self, id: u32) {
        let Some(s) = self.streams.get_mut(&id) else {
            return;
        };
        while !s.pending.is_empty() && self.send > 0 && s.send > 0 {
            let available = MAX_MEMORY.saturating_sub(self.output.len().saturating_add(9));
            let slice = s.pending.as_slices().0;
            let n = slice
                .len()
                .min(self.peer_max_frame)
                .min(self.send.min(s.send) as usize)
                .min(available);
            if n == 0 {
                break;
            }
            let end = n == s.pending.len() && s.local.closed && s.trailers.is_none();
            write(
                &mut self.output,
                DATA,
                if end { END_STREAM } else { 0 },
                id,
                &slice[..n],
            );
            s.pending.drain(..n);
            self.queued = self.queued.saturating_sub(n);
            s.send = s.send.saturating_sub(n as i64);
            self.send = self.send.saturating_sub(n as i64);
        }
        if s.pending.is_empty() {
            s.pending = VecDeque::new();
            if let Some(fields) = s.trailers.as_ref() {
                let size = list_size(fields);
                if self.output.len().saturating_add(size).saturating_add(256) > MAX_MEMORY {
                    return;
                }
                if let Some(fields) = s.trailers.take() {
                    self.queued = self.queued.saturating_sub(size.saturating_add(9));
                    self.emit_headers(id, &fields, true, None);
                }
            }
        } else if s.pending.capacity() > DEFAULT_MAX_FRAME
            && s.pending.len() < s.pending.capacity() / 4
        {
            s.pending.shrink_to_fit();
        }
        self.reap(id);
    }
    fn reset(&mut self, id: u32, e: H2Error) -> Result<(), H2Error> {
        self.remove(id);
        write(&mut self.output, RST_STREAM, 0, id, &e.code().to_be_bytes());
        self.event(H2Event::StreamReset {
            stream_id: id,
            error_code: e.code(),
        })
    }
    pub fn send_rst_stream(&mut self, id: u32, error_code: u32) -> Result<(), H2Error> {
        self.room(if self.debt.contains_key(&id) { 26 } else { 13 })?;
        if !self.streams.contains_key(&id) {
            return Err(StreamClosed);
        }
        self.remove(id);
        write(
            &mut self.output,
            RST_STREAM,
            0,
            id,
            &error_code.to_be_bytes(),
        );
        Ok(())
    }
    fn goaway(&mut self, last: u32, code: u32) {
        self.sent_goaway = Some(last);
        let mut payload = [0; 8];
        payload[..4].copy_from_slice(&last.to_be_bytes());
        payload[4..].copy_from_slice(&code.to_be_bytes());
        write(&mut self.output, GOAWAY, 0, 0, &payload);
    }
    pub fn send_goaway(&mut self, last_stream_id: u32, error_code: u32) -> Result<(), H2Error> {
        self.room(17)?;
        if last_stream_id > self.sent_goaway.unwrap_or(MAX_ID) {
            return Err(ProtocolError);
        }
        self.goaway(last_stream_id, error_code);
        Ok(())
    }
}
