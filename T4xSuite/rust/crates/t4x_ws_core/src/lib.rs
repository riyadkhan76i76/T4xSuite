#![deny(clippy::unwrap_used, clippy::expect_used, clippy::panic)]
#![forbid(unsafe_code)]
//! Sans-I/O RFC 6455 framing. Use one [`WsEngine`] per direction after the
//! opening handshake. Drain events after each feed, then submit any remainder.
//!
//! ```
//! use t4x_ws_core::{Direction, WsConfig, WsEngine, WsEvent, WsError};
//! # fn main() -> Result<(), WsError> {
//! let mut engine = WsEngine::new(Direction::ServerToClient, WsConfig::default());
//! let mut input = b"\x81\x02hi".as_slice();
//! while !input.is_empty() {
//!     let accepted = engine.feed(input)?;
//!     input = input.get(accepted..).ok_or(WsError::ProtocolViolation)?;
//!     while let Some(event) = engine.next_event()? {
//!         if let WsEvent::Message(message) = event {
//!             assert_eq!(message.payload, b"hi");
//!         }
//!     }
//! }
//! # Ok(())
//! # }
//! ```

mod assembler;
mod frame;
mod handshake;
#[cfg(test)]
mod tests;

pub use assembler::Message;
pub use frame::{
    CloseInfo, Frame, Opcode, encode_client_frame, encode_close_frame, encode_fragmented_message,
    encode_raw_frame, encode_server_frame,
};
pub use handshake::{compute_accept_key, verify_accept_key};

use assembler::{Assembler, Metadata};
use frame::Header;

const SHRINK_THRESHOLD: usize = 64 * 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Direction {
    ClientToServer,
    ServerToClient,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct WsConfig {
    /// Allow RFC 7692 RSV1 on the first data frame. Disable when unnegotiated.
    pub allow_rsv1: bool,
    /// Validate text, close codes and close reasons. Disable only for debugging.
    /// Frame structure, masking, ordering and size limits always apply.
    pub strict_validation: bool,
    /// Maximum wire payload size of an individual frame, excluding its header.
    pub max_frame_bytes: usize,
    /// Maximum sum of data payload sizes before any extension decompression.
    pub max_message_bytes: usize,
}

impl Default for WsConfig {
    fn default() -> Self {
        Self {
            allow_rsv1: true,
            strict_validation: true,
            max_frame_bytes: 4 << 20,
            max_message_bytes: 16 << 20,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum WsError {
    ProtocolViolation,
    InvalidUtf8,
    PayloadTooLarge,
    AllocationFailed,
}

impl std::fmt::Display for WsError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::ProtocolViolation => "invalid WebSocket framing",
            Self::InvalidUtf8 => "invalid WebSocket UTF-8 payload",
            Self::PayloadTooLarge => "WebSocket payload exceeds size limit",
            Self::AllocationFailed => "could not reserve WebSocket buffer",
        })
    }
}

impl std::error::Error for WsError {}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum WsEvent<'a> {
    Frame(Frame<'a>),
    Message(Message<'a>),
}

/// Saturating counters for successfully decoded frames in one direction.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct WsStats {
    pub frames_decoded: u64,
    /// Complete data messages, counted when the final frame is decoded.
    pub messages_decoded: u64,
    /// Headers, masking keys and payloads, including control frames.
    pub wire_bytes: u64,
    /// Frame payloads before extension decompression, including control frames.
    pub payload_bytes: u64,
    pub pings: u64,
    pub pongs: u64,
    pub close_received: bool,
}

impl WsStats {
    fn record(&mut self, header: Header, message_complete: bool) {
        self.frames_decoded = self.frames_decoded.saturating_add(1);
        self.messages_decoded = self
            .messages_decoded
            .saturating_add(u64::from(message_complete));
        self.wire_bytes = self.wire_bytes.saturating_add(header.wire_len as u64);
        self.payload_bytes = self.payload_bytes.saturating_add(header.payload_len as u64);
        match header.opcode {
            Opcode::Ping => self.pings = self.pings.saturating_add(1),
            Opcode::Pong => self.pongs = self.pongs.saturating_add(1),
            Opcode::Close => self.close_received = true,
            _ => {}
        }
    }
}

// Grow geometrically without rounding a maximum-size frame up to twice its cap.
fn reserve_bounded(buf: &mut Vec<u8>, extra: usize, limit: usize) -> Result<(), WsError> {
    let required = buf
        .len()
        .checked_add(extra)
        .ok_or(WsError::PayloadTooLarge)?;
    if required > limit {
        return Err(WsError::PayloadTooLarge);
    }
    if required > buf.capacity() {
        let target = buf
            .capacity()
            .saturating_mul(2)
            .max(64)
            .max(required)
            .min(limit);
        let grow = target
            .checked_sub(buf.len())
            .ok_or(WsError::PayloadTooLarge)?;
        buf.try_reserve_exact(grow)
            .map_err(|_| WsError::AllocationFailed)?;
    }
    Ok(())
}

/// A streaming decoder. Client frames must be masked and server frames unmasked.
/// Errors from `next_event` are terminal. Discard the engine on protocol failure.
pub struct WsEngine {
    direction: Direction,
    config: WsConfig,
    input: Vec<u8>,
    cursor: usize,
    header: Option<Header>,
    assembler: Assembler,
    pending: Option<(Header, Metadata)>,
    stats: WsStats,
    failed: Option<WsError>,
}

impl WsEngine {
    pub fn new(direction: Direction, config: WsConfig) -> Self {
        Self {
            direction,
            config,
            input: Vec::new(),
            cursor: 0,
            header: None,
            assembler: Assembler::default(),
            pending: None,
            stats: WsStats::default(),
            failed: None,
        }
    }

    /// Whether this direction has received a close frame.
    pub fn is_closed(&self) -> bool {
        self.stats.close_received
    }

    pub fn stats(&self) -> WsStats {
        self.stats
    }

    fn reset_idle_input(&mut self) {
        if self.cursor == self.input.len()
            && self.pending.is_none()
            && self.header.is_none()
            && self.input.capacity() > SHRINK_THRESHOLD
        {
            self.input = Vec::new();
            self.cursor = 0;
        }
    }

    /// Buffer up to one maximum wire frame's worth of input. Returns the number
    /// of bytes accepted. If short, drain events before feeding the remainder.
    pub fn feed(&mut self, bytes: &[u8]) -> Result<usize, WsError> {
        if let Some(error) = self.failed {
            return Err(error);
        }
        self.reset_idle_input();
        let limit = self.config.max_frame_bytes.saturating_add(14);
        let live = self
            .input
            .len()
            .checked_sub(self.cursor)
            .ok_or(WsError::ProtocolViolation)?;
        let room = limit.checked_sub(live).ok_or(WsError::PayloadTooLarge)?;
        let count = room.min(bytes.len());
        let spare = self.input.capacity().saturating_sub(self.input.len());
        if self.cursor != 0 && (live == 0 || spare < count) {
            // A checked cursor bounds the source. The destination starts at zero.
            self.input.copy_within(self.cursor.., 0);
            self.input.truncate(live);
            self.cursor = 0;
        }
        reserve_bounded(&mut self.input, count, limit)?;
        self.input
            .extend_from_slice(bytes.get(..count).ok_or(WsError::ProtocolViolation)?);
        Ok(count)
    }

    /// Emit a frame first, then its complete data message if one is ready.
    /// Control frames emit only a frame. `None` means more input is needed.
    pub fn next_event(&mut self) -> Result<Option<WsEvent<'_>>, WsError> {
        if let Some(error) = self.failed {
            return Err(error);
        }
        let (header, message) = if let Some((header, meta)) = self.pending.take() {
            (header, Some(meta))
        } else {
            match self.advance() {
                Ok(Some(header)) => (header, None),
                Ok(None) => return Ok(None),
                Err(error) => {
                    self.failed = Some(error);
                    return Err(error);
                }
            }
        };
        let end = self
            .cursor
            .checked_add(header.wire_len)
            .ok_or(WsError::PayloadTooLarge)?;
        let start = self
            .cursor
            .checked_add(header.header_len)
            .ok_or(WsError::PayloadTooLarge)?;
        let payload = self
            .input
            .get(start..end)
            .ok_or(WsError::ProtocolViolation)?;
        // Retain the wire bytes until both events have been delivered, even
        // when the caller feeds more data between the frame and its message.
        if self.pending.is_none() {
            self.cursor = end;
        }
        let direction = self.direction;
        Ok(Some(match message {
            Some(meta) => WsEvent::Message(Message {
                direction,
                opcode: meta.opcode,
                rsv1: meta.rsv1,
                payload: if header.opcode == Opcode::Continuation {
                    self.assembler.payload()
                } else {
                    payload
                },
            }),
            None => WsEvent::Frame(Frame {
                direction,
                fin: header.fin,
                rsv1: header.rsv1,
                opcode: header.opcode,
                masked: header.masked,
                payload,
            }),
        }))
    }

    fn advance(&mut self) -> Result<Option<Header>, WsError> {
        self.reset_idle_input();
        let input = self
            .input
            .get_mut(self.cursor..)
            .ok_or(WsError::ProtocolViolation)?;
        let limit = self.config.max_message_bytes;
        let header = match self.header {
            Some(header) => header,
            None => {
                // Any pending message borrowing the assembler has now been delivered.
                self.assembler.reset_idle_capacity();
                if self.stats.close_received && !input.is_empty() {
                    return Err(WsError::ProtocolViolation);
                }
                let Some(header) = Header::parse(input, self.direction, &self.config)? else {
                    return Ok(None);
                };
                self.assembler.check(header, limit)?;
                self.header = Some(header);
                header
            }
        };
        let Some(wire) = input.get_mut(..header.wire_len) else {
            return Ok(None);
        };
        let payload = header.decode(wire, self.config.strict_validation)?;
        self.pending = self
            .assembler
            .accept(header, payload, limit, self.config.strict_validation)?
            .map(|meta| (header, meta));
        self.stats.record(header, self.pending.is_some());
        self.header = None;
        Ok(Some(header))
    }
}
