//! TCP endpoint on the TUN side, paired with one nonblocking kernel stream.
use crate::ip::{self, TCP};
use crate::reactor::{Key, Tun};
use mio::{net::TcpStream, Interest, Registry, Token};
use socket2::Socket;
use std::collections::{hash_map::RandomState, VecDeque};
use std::hash::BuildHasher;
use std::io::{self, Read, Write};
use std::net::Shutdown;
use std::time::{Duration, Instant};

const FIN: u8 = 1;
const SYN: u8 = 2;
const RST: u8 = 4;
const PSH: u8 = 8;
const ACK: u8 = 16;
const BUFFER: usize = 128 * 1024;
const RTO: Duration = Duration::from_secs(1);
const MAX_RTO: Duration = Duration::from_secs(60);

fn dword(b: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_be_bytes(
        b.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}

pub(crate) struct Segment<'a> {
    seq: u32,
    ack: u32,
    flags: u8,
    window: u16,
    mss: Option<u16>,
    scale: Option<u8>,
    data: &'a [u8],
}

impl<'a> Segment<'a> {
    pub fn parse(b: &'a [u8]) -> Option<Self> {
        let h = b.get(..20)?;
        let off = usize::from(h[12] >> 4) * 4;
        let mut opts = b.get(20..off)?;
        let (mut mss, mut scale) = (None, None);
        while let Some(&ty) = opts.first() {
            if ty == 0 {
                break;
            }
            if ty == 1 {
                opts = &opts[1..];
                continue;
            }
            let len = usize::from(*opts.get(1)?);
            if len < 2 {
                return None;
            }
            let opt = opts.get(..len)?;
            match (ty, len) {
                (2, 4) => mss = ip::word(opt, 2).filter(|v| *v != 0),
                (3, 3) => scale = Some(opt[2].min(14)),
                _ => (),
            }
            opts = &opts[len..];
        }
        Some(Self {
            seq: dword(h, 4)?,
            ack: dword(h, 8)?,
            flags: h[13],
            window: ip::word(h, 14)?,
            mss,
            scale,
            data: &b[off..],
        })
    }
    pub fn is_syn(&self) -> bool {
        self.flags & (SYN | ACK | RST | FIN) == SYN
    }
    pub fn reset(&self) -> Option<(u32, u32, u8)> {
        if self.flags & RST != 0 {
            return None;
        }
        if self.flags & ACK != 0 {
            return Some((self.ack, 0, RST));
        }
        let used = (self.data.len() as u32).wrapping_add((self.flags & (SYN | FIN)).count_ones());
        Some((0, self.seq.wrapping_add(used), RST | ACK))
    }
}

struct Out {
    key: Key,
    seq: u32,
    ack: u32,
    flags: u8,
    window: u16,
    scale: Option<u8>,
}

fn local_mss(key: Key, mtu: usize) -> usize {
    mtu.saturating_sub(ip::header_len(key.remote.ip()))
        .saturating_sub(20)
}

impl Out {
    // For non-SYN segments the body is already in the scratch buffer at IP+20.
    fn emit(self, tun: &mut Tun, buf: &mut [u8], len: usize) -> io::Result<()> {
        let src = self.key.remote;
        let dst = self.key.client;
        let off = ip::header_len(src.ip());
        let hlen = if self.flags & SYN == 0 {
            20
        } else if self.scale.is_some() {
            28
        } else {
            24
        };
        let Some(h) = buf.get_mut(off..off + hlen) else {
            return Ok(());
        };
        h.fill(0);
        h[..2].copy_from_slice(&src.port().to_be_bytes());
        h[2..4].copy_from_slice(&dst.port().to_be_bytes());
        h[4..8].copy_from_slice(&self.seq.to_be_bytes());
        h[8..12].copy_from_slice(&self.ack.to_be_bytes());
        h[12] = (hlen as u8 / 4) << 4;
        h[13] = self.flags;
        h[14..16].copy_from_slice(&self.window.to_be_bytes());
        if hlen >= 24 {
            h[20..22].copy_from_slice(&[2, 4]);
            h[22..24].copy_from_slice(&(local_mss(self.key, tun.mtu) as u16).to_be_bytes());
            if let Some(scale) = self.scale {
                h[24..28].copy_from_slice(&[1, 3, 3, scale]);
            }
        }
        if let Some(n) = ip::frame(buf, src.ip(), dst.ip(), TCP, hlen.saturating_add(len)) {
            tun.send(&buf[..n])?;
        }
        Ok(())
    }
}

pub(crate) fn control_reply(
    key: Key,
    reply: Option<(u32, u32, u8)>,
    tun: &mut Tun,
    buf: &mut [u8],
) -> io::Result<()> {
    if let Some((seq, ack, flags)) = reply {
        Out {
            key,
            seq,
            ack,
            flags,
            window: 0,
            scale: None,
        }
        .emit(tun, buf, 0)?;
    }
    Ok(())
}

struct Gap {
    seq: u32,
    data: Vec<u8>,
    fin: bool,
}

struct Receiver {
    next: u32,
    pending: VecDeque<u8>,
    gaps: Vec<Gap>,
    fin: bool,
    scale: Option<u8>,
}

impl Receiver {
    fn credit(&self) -> usize {
        let used = self
            .gaps
            .iter()
            .fold(self.pending.len(), |n, g| n.saturating_add(g.data.len()));
        BUFFER.saturating_sub(used)
    }
    fn window(&self, syn: bool) -> u16 {
        let shift = if syn { 0 } else { self.scale.unwrap_or(0) };
        (self.credit() >> shift).min(65535) as u16
    }

    fn contiguous(&mut self, seq: u32, data: &[u8], fin: bool) {
        let skip = self.next.wrapping_sub(seq) as usize;
        let Some(data) = data.get(skip..) else {
            return;
        };
        let n = data.len().min(self.credit());
        self.pending.extend(&data[..n]);
        self.next = self.next.wrapping_add(n as u32);
        if fin && n == data.len() {
            self.next = self.next.wrapping_add(1);
            self.fin = true;
            self.gaps.clear();
        }
    }

    fn receive(&mut self, seg: &Segment<'_>, stream: Option<&mut TcpStream>) {
        if self.fin {
            return;
        }
        let delta = seg.seq.wrapping_sub(self.next) as i32;
        let fin = seg.flags & FIN != 0;
        if delta > 0 {
            let size = self.gaps.iter().map(|g| g.data.len()).sum::<usize>();
            if self.gaps.len() < 16
                && size.saturating_add(seg.data.len()) <= 32768
                && (delta as usize)
                    .saturating_add(seg.data.len())
                    .saturating_add(usize::from(fin))
                    <= self.credit()
                && !self
                    .gaps
                    .iter()
                    .any(|g| g.seq == seg.seq && g.data.len() >= seg.data.len() && (g.fin || !fin))
            {
                self.gaps.push(Gap {
                    seq: seg.seq,
                    data: seg.data.into(),
                    fin,
                });
            }
            return;
        }
        // A connected, in-order stream can consume the TUN slice directly.
        // contiguous skips any accepted prefix and queues only a short write.
        if delta == 0 && self.pending.is_empty() && !seg.data.is_empty() {
            if let Some(stream) = stream {
                if let Ok(n) = stream.write(seg.data) {
                    self.next = self.next.wrapping_add(n as u32);
                }
            }
        }
        self.contiguous(seg.seq, seg.data, fin);
        self.drain_gaps();
    }

    fn drain_gaps(&mut self) {
        while let Some(idx) = self
            .gaps
            .iter()
            .position(|g| g.seq.wrapping_sub(self.next) as i32 <= 0)
        {
            let credit = self.credit();
            let gap = &mut self.gaps[idx];
            let skip = self.next.wrapping_sub(gap.seq) as usize;
            if let Some(rest) = gap.data.get(skip..) {
                if !rest.is_empty() && credit == 0 {
                    break;
                }
                let n = credit.min(rest.len());
                self.pending.extend(&rest[..n]);
                self.next = self.next.wrapping_add(n as u32);
                if n < rest.len() {
                    gap.seq = self.next;
                    gap.data.drain(..skip.saturating_add(n));
                    break;
                }
                if gap.fin {
                    self.next = self.next.wrapping_add(1);
                    self.fin = true;
                    self.gaps.clear();
                    break;
                }
            }
            self.gaps.swap_remove(idx);
        }
    }
}

/// Retain only final sequence numbers after both streams have drained. This
/// allows a lost last ACK to be recovered without occupying an active socket.
pub(crate) struct TimeWait {
    pub until: Instant,
    ack: Out,
}

impl TimeWait {
    pub fn reply(&self, seg: &Segment<'_>) -> Option<(u32, u32, u8)> {
        let end = seg.seq.wrapping_add(seg.data.len() as u32).wrapping_add(1);
        (seg.flags & (FIN | RST) == FIN && end == self.ack.ack).then_some((
            self.ack.seq,
            self.ack.ack,
            ACK,
        ))
    }
}

pub(crate) struct TcpFlow {
    pub token: Token,
    pub closed: bool,
    socket: TcpStream,
    connected: bool,
    write_closed: bool,
    key: Key,
    rx: Receiver,
    // [una, next) is the unacknowledged sequence range, including SYN or FIN.
    una: u32,
    next: u32,
    sent: VecDeque<u8>,
    syn: bool,
    fin: Option<u32>,
    peer_shift: u8,
    peer_window: usize,
    mss: usize,
    cwnd: usize,
    ssthresh: usize,
    recover: u32,
    fast_retransmit: bool,
    duplicates: u8,
    retransmit: bool,
    ack_due: bool,
    last: Instant,
    retry: Option<Instant>,
    backoff: Duration,
    persist: Option<Instant>,
    persist_delay: Duration,
}

impl TcpFlow {
    pub fn new(
        socket: Socket,
        key: Key,
        token: Token,
        reg: &Registry,
        seg: &Segment<'_>,
        now: Instant,
        mtu: usize,
    ) -> io::Result<Self> {
        let mut socket = TcpStream::from_std(socket.into());
        reg.register(
            &mut socket,
            token,
            Interest::READABLE.add(Interest::WRITABLE),
        )?;
        let iss = RandomState::new().hash_one((key, now)) as u32;
        let fallback = if key.remote.is_ipv6() { 1220 } else { 536 };
        let mss = usize::from(seg.mss.unwrap_or(fallback)).min(local_mss(key, mtu));
        Ok(Self {
            token,
            closed: false,
            socket,
            connected: false,
            write_closed: false,
            key,
            rx: Receiver {
                next: seg.seq.wrapping_add(1),
                pending: VecDeque::new(),
                gaps: Vec::new(),
                fin: false,
                scale: seg.scale.map(|_| 2),
            },
            una: iss,
            next: iss.wrapping_add(1),
            sent: VecDeque::new(),
            syn: true,
            fin: None,
            peer_shift: seg.scale.unwrap_or(0),
            peer_window: usize::from(seg.window),
            mss,
            cwnd: mss.saturating_mul(16).min(mss.saturating_mul(64)),
            ssthresh: mss.saturating_mul(32),
            recover: iss.wrapping_add(1),
            fast_retransmit: false,
            duplicates: 0,
            retransmit: false,
            ack_due: false,
            last: now,
            retry: None,
            backoff: RTO,
            persist: None,
            persist_delay: RTO,
        })
    }

    fn expiry(&self) -> Instant {
        self.last
            .checked_add(Duration::from_secs(if self.fin.is_some() {
                10
            } else {
                120
            }))
            .unwrap_or(self.last)
    }
    pub fn time_wait(&self) -> Option<TimeWait> {
        (self.write_closed && self.fin.is_some() && self.una == self.next).then(|| TimeWait {
            until: self.expiry(),
            ack: self.out(self.next, ACK),
        })
    }
    pub fn deadline(&self) -> Instant {
        let mut d = self.expiry();
        if let Some(t) = self.retry {
            d = d.min(t);
        }
        if let Some(t) = self.persist {
            d = d.min(t);
        }
        d
    }

    fn out(&self, seq: u32, flags: u8) -> Out {
        Out {
            key: self.key,
            seq,
            ack: self.rx.next,
            flags,
            window: self.rx.window(flags & SYN != 0),
            scale: self.rx.scale,
        }
    }

    /// Reno growth: additive increase in slow start, then congestion avoidance,
    /// both bounded by the maximum congestion window.
    fn grow_cwnd(&mut self, acked: usize) {
        let cap = self.mss.saturating_mul(64).max(self.mss.max(1));
        if self.cwnd < self.ssthresh {
            self.cwnd = self.cwnd.saturating_add(acked);
        } else {
            let increment = self.mss.saturating_mul(acked) / self.cwnd.max(1);
            self.cwnd = self.cwnd.saturating_add(increment);
        }
        // Clamp to [1 MSS, 64 MSS] so a stalled peer can never drive room() to zero forever.
        self.cwnd = self.cwnd.min(cap).max(self.mss.max(1));
    }

    pub fn ingest(&mut self, seg: Segment<'_>, now: Instant) {
        if self.closed {
            return;
        }
        if seg.flags & RST != 0 {
            if seg.seq == self.rx.next {
                self.closed = true;
            }
            return;
        }
        if !self.connected {
            return;
        }
        if seg.flags & SYN != 0 {
            if self.syn && seg.seq.wrapping_add(1) == self.rx.next {
                self.retransmit = true;
            } else if !self.syn {
                self.ack_due = true;
            }
            return;
        }
        let delta = seg.seq.wrapping_sub(self.rx.next) as i32;
        if !self.syn && delta == -1 && seg.data.is_empty() && seg.flags & (SYN | FIN | RST) == 0 {
            self.last = now;
            self.ack_due = true;
            return;
        }
        if seg.flags & ACK == 0 {
            return;
        }
        if self.syn && (seg.ack != self.next || seg.seq != self.rx.next) {
            return;
        }
        if delta > 0 && delta as usize >= self.rx.credit() {
            self.ack_due = true;
            return;
        }
        if delta < 0
            && delta.unsigned_abs() as usize
                > seg
                    .data
                    .len()
                    .saturating_add(usize::from(seg.flags & FIN != 0))
        {
            self.ack_due = true;
            return;
        }
        let advanced = seg.ack.wrapping_sub(self.una) as usize;
        if advanced > self.next.wrapping_sub(self.una) as usize {
            self.ack_due = true;
            return;
        }
        self.last = now;
        let window = usize::from(seg.window) << self.peer_shift;
        if advanced != 0 {
            self.una = seg.ack;
            self.syn = false;
            self.sent.drain(..advanced.min(self.sent.len()));
            self.duplicates = 0;
            self.backoff = RTO;
            self.retry = if self.una == self.next {
                None
            } else {
                now.checked_add(RTO)
            };
            self.grow_cwnd(advanced);
        } else if seg.data.is_empty()
            && seg.flags & FIN == 0
            && !self.sent.is_empty()
            && window != 0
        {
            self.duplicates = self.duplicates.saturating_add(1);
            if self.duplicates == 3 && (self.una.wrapping_sub(self.recover) as i32) >= 0 {
                // RFC 6582 fast recovery: halve the window into ssthresh, then
                // retransmit one MSS once drive() runs.
                self.ssthresh = (self.cwnd / 2).max(self.mss.saturating_mul(2));
                self.cwnd = self.ssthresh;
                self.recover = self.next;
                self.backoff = RTO;
                self.retry = now.checked_add(self.backoff);
                self.fast_retransmit = true;
            }
        } else {
            self.duplicates = 0;
        }
        self.peer_window = window;
        if window != 0 {
            self.persist = None;
            self.persist_delay = RTO;
        }
        if !seg.data.is_empty() || seg.flags & FIN != 0 {
            self.rx.receive(&seg, Some(&mut self.socket));
            self.ack_due = true;
        }
    }

    fn abort(&mut self, tun: &mut Tun, buf: &mut [u8]) -> io::Result<()> {
        self.closed = true;
        let seq = if self.connected { self.next } else { 0 };
        self.out(seq, RST | ACK).emit(tun, buf, 0)
    }

    pub fn ready(&mut self, tun: &mut Tun, buf: &mut [u8], now: Instant) -> io::Result<()> {
        if self.closed {
            return Ok(());
        }
        if !matches!(self.socket.take_error(), Ok(None)) {
            return self.abort(tun, buf);
        }
        if !self.connected {
            match self.socket.peer_addr() {
                Ok(_) => {
                    self.connected = true;
                    self.retransmit = true;
                    self.retry = now.checked_add(RTO);
                    self.last = now;
                }
                Err(e)
                    if e.kind() == io::ErrorKind::NotConnected
                        || e.raw_os_error() == Some(libc::EINPROGRESS) =>
                {
                    return Ok(())
                }
                Err(_) => return self.abort(tun, buf),
            }
        }
        self.drive(tun, buf, now)
    }

    fn flush(&mut self) -> io::Result<()> {
        let before = self.rx.window(false);
        let next = self.rx.next;
        while !self.rx.pending.is_empty() {
            match self.socket.write(self.rx.pending.as_slices().0) {
                Ok(0) => return Err(io::ErrorKind::WriteZero.into()),
                Ok(n) => {
                    self.rx.pending.drain(..n);
                    self.rx.drain_gaps();
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e),
            }
        }
        if self.rx.next != next || self.rx.window(false) > before {
            self.ack_due = true;
        }
        if self.rx.fin && self.rx.pending.is_empty() && !self.write_closed {
            if let Err(e) = self.socket.shutdown(Shutdown::Write) {
                if e.kind() != io::ErrorKind::NotConnected {
                    return Err(e);
                }
            }
            self.write_closed = true;
        }
        Ok(())
    }

    fn resend(&self, tun: &mut Tun, buf: &mut [u8], probe: bool) -> io::Result<()> {
        if self.syn {
            return self.out(self.una, SYN | ACK).emit(tun, buf, 0);
        }
        let off = ip::header_len(self.key.remote.ip()) + 20;
        let count = self.sent.len().min(if probe { 1 } else { self.mss });
        for (dst, src) in buf[off..off + count].iter_mut().zip(&self.sent) {
            *dst = *src;
        }
        let fin = count == 0 && self.fin == Some(self.una);
        self.out(self.una, ACK | if fin { FIN } else { 0 })
            .emit(tun, buf, count)
    }

    pub fn drive(&mut self, tun: &mut Tun, buf: &mut [u8], now: Instant) -> io::Result<()> {
        if self.closed || !self.connected {
            return Ok(());
        }
        if self.fast_retransmit {
            self.fast_retransmit = false;
            if !tun.is_congested() && !self.sent.is_empty() {
                self.resend(tun, buf, false)?;
            }
        }
        if self.retransmit {
            self.retransmit = false;
            self.resend(tun, buf, false)?;
        }
        if self.syn {
            return Ok(());
        }
        if self.flush().is_err() {
            return self.abort(tun, buf);
        }
        if self.ack_due {
            self.out(self.next, ACK).emit(tun, buf, 0)?;
            self.ack_due = false;
        }
        if self.fin.is_some() {
            if self.write_closed && self.una == self.next {
                self.closed = true;
            }
            return Ok(());
        }
        let off = ip::header_len(self.key.remote.ip()) + 20;
        // Also try reading after a window update. ET may have fired while we
        // were unable to consume the upstream bytes, with no further edge due.
        while !tun.is_congested() {
            let room = self.peer_window.min(self.cwnd).min(BUFFER).saturating_sub(self.sent.len());
            if room == 0 {
                if self.peer_window == 0 && self.sent.is_empty() && self.persist.is_none() {
                    match self.socket.peek(&mut buf[..1]) {
                        Ok(_) => self.persist = now.checked_add(self.persist_delay),
                        Err(e) if e.kind() == io::ErrorKind::WouldBlock => (),
                        Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                        Err(_) => return self.abort(tun, buf),
                    }
                }
                break;
            }
            let cap = room.min(self.mss);
            let n = match self.socket.read(&mut buf[off..off + cap]) {
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                Err(_) => return self.abort(tun, buf),
            };
            self.last = now;
            if self.retry.is_none() {
                self.retry = now.checked_add(self.backoff);
            }
            if n == 0 {
                self.fin = Some(self.next);
                self.out(self.next, FIN | ACK).emit(tun, buf, 0)?;
                self.next = self.next.wrapping_add(1);
                break;
            }
            self.sent.extend(&buf[off..off + n]);
            self.out(self.next, ACK | PSH).emit(tun, buf, n)?;
            self.next = self.next.wrapping_add(n as u32);
        }
        Ok(())
    }

    pub fn timer(&mut self, tun: &mut Tun, buf: &mut [u8], now: Instant) -> io::Result<()> {
        if self.expiry() <= now {
            if !self.connected {
                return self.abort(tun, buf);
            }
            self.closed = true;
            return Ok(());
        }
        if self.retry.is_some_and(|d| d <= now) {
            // RFC 5681/6582 retransmission timeout: collapse the window to one
            // segment, refresh ssthresh from the flight size, and leave fast
            // recovery so the next 3-dup-ACK loss can retransmit again.
            let flight = self.sent.len();
            let half = if flight >= self.mss.saturating_mul(2) {
                flight / 2
            } else {
                self.cwnd / 2
            };
            self.ssthresh = half.max(self.mss.saturating_mul(2));
            self.cwnd = self.mss.max(1);
            self.duplicates = 0;
            self.fast_retransmit = false;
            self.recover = self.next;
            self.resend(tun, buf, self.peer_window == 0)?;
            self.backoff = self.backoff.saturating_mul(2).min(MAX_RTO);
            self.retry = now.checked_add(self.backoff);
        }
        if self.persist.is_some_and(|d| d <= now) {
            // Probe just outside the advertised window, consuming no sequence space.
            let off = ip::header_len(self.key.remote.ip()) + 20;
            buf[off] = 0;
            self.out(self.next.wrapping_sub(1), ACK).emit(tun, buf, 1)?;
            self.persist_delay = self.persist_delay.saturating_mul(2).min(MAX_RTO);
            self.persist = now.checked_add(self.persist_delay);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, TcpListener};
    use std::os::unix::net::UnixDatagram;

    fn segment(seq: u32, flags: u8, data: &[u8]) -> Segment<'_> {
        Segment {
            seq,
            ack: 0,
            flags,
            window: 8192,
            mss: None,
            scale: None,
            data,
        }
    }

    #[test]
    fn gap_keeps_suffix_and_fin_across_short_and_zero_credit() {
        for spare in [0usize, 2] {
            let start = u32::MAX.wrapping_sub(2);
            let fill = BUFFER.saturating_sub(10).saturating_sub(spare);
            let mut rx = Receiver {
                next: start,
                pending: VecDeque::from(vec![0; fill]),
                gaps: Vec::new(),
                fin: false,
                scale: None,
            };
            rx.receive(&segment(start.wrapping_add(3), ACK | FIN, b"defghi"), None);
            assert_eq!(rx.gaps.len(), 1);
            rx.receive(&segment(start, ACK, b"abcd"), None);
            assert_eq!(rx.next, start.wrapping_add(4).wrapping_add(spare as u32));
            assert!(!rx.fin);
            assert_eq!(rx.gaps.len(), 1);
            assert!(rx.gaps[0].fin);
            if spare != 0 {
                assert_eq!(rx.gaps[0].seq, rx.next);
                assert_eq!(rx.gaps[0].data, b"ghi");
            }
            // An upstream write alone must restart reassembly.
            rx.pending.drain(..fill);
            rx.drain_gaps();
            assert_eq!(rx.pending.make_contiguous(), b"abcdefghi");
            assert_eq!(rx.next, start.wrapping_add(10));
            assert!(rx.fin && rx.gaps.is_empty());
        }
    }

    #[test]
    fn syn_ack_waits_for_ready_and_keepalive_refreshes_expiry() -> io::Result<()> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let client = std::net::TcpStream::connect(listener.local_addr()?)?;
        let key = Key {
            client: client.local_addr()?,
            remote: client.peer_addr()?,
        };
        client.set_nonblocking(true)?;
        let poll = mio::Poll::new()?;
        let (fd, peer) = UnixDatagram::pair()?;
        peer.set_nonblocking(true)?;
        let mut tun = Tun::new(fd.into(), ip::MTU, Default::default());
        let mut buf = [0; ip::MTU];
        let start = Instant::now();
        let syn = || segment(u32::MAX, SYN, &[]);
        let mut flow = TcpFlow::new(
            client.into(),
            key,
            Token(2),
            poll.registry(),
            &syn(),
            start,
            tun.mtu,
        )?;
        let ready = start
            .checked_add(Duration::from_secs(2))
            .ok_or(io::ErrorKind::InvalidInput)?;
        flow.ingest(syn(), start);
        flow.drive(&mut tun, &mut buf, start)?;
        flow.timer(&mut tun, &mut buf, ready)?;
        assert!(flow.retry.is_none());
        assert!(matches!(peer.recv(&mut buf), Err(e) if e.kind() == io::ErrorKind::WouldBlock));
        flow.ready(&mut tun, &mut buf, ready)?;
        let n = peer.recv(&mut buf)?;
        let sent = ip::parse(&buf[..n])
            .and_then(|p| Segment::parse(p.payload))
            .ok_or(io::ErrorKind::InvalidData)?;
        assert_eq!((sent.flags, sent.ack), (SYN | ACK, 0));
        assert_eq!(flow.retry, ready.checked_add(RTO));
        let ack = sent.seq.wrapping_add(1);
        flow.ingest(
            Segment {
                ack,
                ..segment(0, ACK, &[])
            },
            ready,
        );
        let old_expiry = flow.deadline();
        let probe = old_expiry
            .checked_sub(RTO)
            .ok_or(io::ErrorKind::InvalidInput)?;
        flow.ingest(
            Segment {
                ack,
                ..segment(u32::MAX, ACK, &[])
            },
            probe,
        );
        assert_eq!(flow.last, probe);
        assert!(flow.ack_due && flow.deadline() > old_expiry);
        assert_eq!(flow.rx.next, 0);
        Ok(())
    }

    #[test]
    fn rto_and_fast_retransmit_reset_recovery_state_and_refire() -> io::Result<()> {
        use std::collections::BTreeMap;

        fn client_ack(ack: u32) -> Segment<'static> {
            Segment {
                ack,
                ..segment(5001, ACK, &[])
            }
        }
        fn drain(peer: &UnixDatagram, emitted: &mut BTreeMap<u32, Vec<u8>>, buf: &mut [u8]) {
            while let Ok(n) = peer.recv(buf) {
                if let Some(seg) = ip::parse(&buf[..n]).and_then(|p| Segment::parse(p.payload)) {
                    if !seg.data.is_empty() {
                        emitted.entry(seg.seq).or_insert_with(|| seg.data.to_vec());
                    }
                }
            }
        }

        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let client = std::net::TcpStream::connect(listener.local_addr()?)?;
        let (mut server, _) = listener.accept()?;
        let key = Key {
            client: client.local_addr()?,
            remote: client.peer_addr()?,
        };
        client.set_nonblocking(true)?;
        let poll = mio::Poll::new()?;
        let (fd, peer) = UnixDatagram::pair()?;
        peer.set_nonblocking(true)?;
        let mut tun = Tun::new(fd.into(), ip::MTU, Default::default());
        let mut buf = [0u8; ip::MTU];
        let now = Instant::now();
        let mss = 1000usize;
        let syn = || Segment {
            seq: 5000,
            ack: 0,
            flags: SYN,
            window: 65535,
            mss: Some(mss as u16),
            scale: None,
            data: &[],
        };
        let mut flow = TcpFlow::new(
            client.into(),
            key,
            Token(2),
            poll.registry(),
            &syn(),
            now,
            tun.mtu,
        )?;
        assert_eq!(flow.mss, mss);
        assert_eq!(flow.ssthresh, 32 * mss);
        flow.ingest(syn(), now);
        flow.ready(&mut tun, &mut buf, now)?;
        let n = peer.recv(&mut buf)?;
        let iss = ip::parse(&buf[..n])
            .and_then(|p| Segment::parse(p.payload))
            .ok_or(io::ErrorKind::InvalidData)?
            .seq;
        let first = iss.wrapping_add(1);
        flow.ingest(client_ack(first), now);
        assert!(!flow.syn);
        let mut emitted: BTreeMap<u32, Vec<u8>> = BTreeMap::new();

        let batch1: Vec<u8> = (0..8 * mss).map(|i| (i % 251) as u8).collect();
        server.write_all(&batch1)?;
        flow.drive(&mut tun, &mut buf, now)?;
        drain(&peer, &mut emitted, &mut buf);
        assert_eq!(flow.sent.len(), 8 * mss);
        let sent_after_batch1 = flow.next;

        // Loss #1: three duplicate ACKs must fast-retransmit and halve the window.
        let cwnd_before = flow.cwnd;
        for _ in 0..3 {
            flow.ingest(client_ack(first), now);
        }
        assert_eq!(flow.duplicates, 3);
        assert!(flow.fast_retransmit);
        assert_eq!(flow.ssthresh, (cwnd_before / 2).max(2 * mss));
        assert_eq!(flow.cwnd, flow.ssthresh);
        assert_eq!(flow.recover, sent_after_batch1);
        flow.drive(&mut tun, &mut buf, now)?;
        drain(&peer, &mut emitted, &mut buf);
        assert!(!flow.fast_retransmit);

        // RTO: no ACK arrives; the retransmission timer must reset recovery state.
        let flight = flow.sent.len();
        flow.timer(&mut tun, &mut buf, now + RTO + Duration::from_millis(1))?;
        drain(&peer, &mut emitted, &mut buf);
        assert_eq!(flow.cwnd, mss);
        assert_eq!(flow.duplicates, 0);
        assert!(!flow.fast_retransmit);
        assert_eq!(flow.recover, flow.next);
        assert_eq!(flow.ssthresh, (flight / 2).max(2 * mss));

        // Recovery: ACK everything retransmitted so far.
        let recovered = flow.recover;
        flow.ingest(client_ack(recovered), now + RTO + Duration::from_millis(2));
        assert_eq!(flow.una, recovered);
        assert!(flow.sent.is_empty());

        // Loss #2 after the RTO recovery: fast retransmit must fire again.
        let batch2: Vec<u8> = (0..8 * mss).map(|i| ((i + 7) % 251) as u8).collect();
        server.write_all(&batch2)?;
        flow.drive(&mut tun, &mut buf, now + RTO + Duration::from_millis(2))?;
        drain(&peer, &mut emitted, &mut buf);
        assert!(!flow.sent.is_empty());
        let cwnd_before2 = flow.cwnd;
        let sent_after_batch2 = flow.next;
        for _ in 0..3 {
            flow.ingest(client_ack(recovered), now + RTO + Duration::from_millis(3));
        }
        assert!(flow.fast_retransmit, "fast retransmit did not refire after RTO");
        assert_eq!(flow.ssthresh, (cwnd_before2 / 2).max(2 * mss));
        assert_eq!(flow.cwnd, flow.ssthresh);
        assert_eq!(flow.recover, sent_after_batch2);
        flow.drive(&mut tun, &mut buf, now + RTO + Duration::from_millis(3))?;
        drain(&peer, &mut emitted, &mut buf);

        // Completion: the full payload seen on the wire reconstructs in order.
        flow.ingest(client_ack(flow.next), now + RTO + Duration::from_millis(4));
        assert_eq!(flow.una, flow.next);
        assert!(flow.sent.is_empty());
        let mut full = Vec::new();
        let mut at = first;
        while let Some(chunk) = emitted.remove(&at) {
            at = at.wrapping_add(chunk.len() as u32);
            full.extend_from_slice(&chunk);
        }
        assert_eq!(full, [batch1, batch2].concat());
        Ok(())
    }
}
