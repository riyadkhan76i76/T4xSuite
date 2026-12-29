use crate::fake_dns::{FakeDns, OnQuery, SnoopCache};
use crate::icmpv6::{self, Error};
use crate::ip::{self, ICMPV6, TCP, UDP};
use crate::tcp_flow::{self, TcpFlow, TimeWait};
use crate::udp_flow::{self, UdpFlow};
use mio::{unix::SourceFd, Events, Interest, Poll, Token, Waker};
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::sync::{
    atomic::{AtomicBool, AtomicU64, Ordering},
    Arc, Mutex,
};
use std::time::{Duration, Instant};

const TUN: Token = Token(0);
const CONTROL: Token = Token(1);
const LIMIT: usize = 256;
const BOTH: Interest = Interest::READABLE.add(Interest::WRITABLE);

/// A synchronous cache lookup. The second argument requests IPv6 when true.
/// Callbacks execute on the reactor thread and must never block.
pub type Lookup = Box<dyn Fn(&str, bool) -> Option<IpAddr> + Send>;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RouteDecision {
    Direct,
    Redirect(SocketAddr),
    Reject,
}

/// Runs synchronously before real-address resolution on each new flow.
pub type Router = Box<dyn Fn(SocketAddr, Option<&str>) -> RouteDecision + Send>;

pub struct Config {
    /// Enable local synthetic DNS by providing a real-address cache.
    /// With no cache, ordinary UDP DNS is relayed unchanged.
    pub lookup: Option<Lookup>,
    pub fake_dns_v6: bool,
    pub router: Option<Router>,
    /// Send every eligible TCP flow to this loopback MITM listener without
    /// involving the router. UDP keeps its normal protected direct path.
    pub tcp_redirect: Option<SocketAddr>,
    /// Best-effort synthetic A/AAAA query notifications on a worker thread.
    pub on_query: Option<OnQuery>,
    /// Reject UDP/443 with an ICMP port-unreachable so clients fall back to TCP.
    pub block_quic: bool,
    /// Reject TCP/853 with a reset so Android falls back to plain DNS.
    pub block_dot: bool,
    /// TUN MTU, clamped to 576..=65535.
    pub mtu: usize,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            lookup: None,
            fake_dns_v6: false,
            router: None,
            tcp_redirect: None,
            on_query: None,
            block_quic: true,
            block_dot: true,
            mtu: ip::MTU,
        }
    }
}

#[derive(Clone, Debug)]
pub struct SessionInfo {
    pub client: SocketAddr,
    pub original_dst: SocketAddr,
    pub domain: Option<Arc<str>>,
    pub created_at: Instant,
}

#[derive(Clone, Default)]
pub struct SessionTable(Arc<Mutex<HashMap<u16, SessionInfo>>>);

impl SessionTable {
    const TTL: Duration = Duration::from_secs(60);
    /// Hard cap for redirect records that were never consumed because the
    /// loopback listener rejected or dropped the connection before lookup.
    const LIMIT: usize = 4096;

    fn try_insert(&self, port: u16, info: SessionInfo) -> io::Result<bool> {
        let mut sessions = self.0.lock().map_err(|_| io::ErrorKind::Other)?;
        sessions.retain(|_, old| {
            info.created_at.saturating_duration_since(old.created_at) <= Self::TTL
        });
        if !sessions.contains_key(&port) && sessions.len() >= Self::LIMIT {
            if let Some(oldest) = sessions
                .iter()
                .min_by_key(|(_, old)| old.created_at)
                .map(|(port, _)| *port)
            {
                sessions.remove(&oldest);
            }
        }
        if let std::collections::hash_map::Entry::Vacant(entry) = sessions.entry(port) {
            entry.insert(info);
            Ok(true)
        } else {
            Ok(false)
        }
    }

    pub fn lookup(&self, local_src_port: u16) -> Option<SessionInfo> {
        let sessions = self.0.lock().ok()?;
        sessions
            .get(&local_src_port)
            .filter(|s| s.created_at.elapsed() <= Self::TTL)
            .cloned()
    }

    pub fn take(&self, local_src_port: u16) -> Option<SessionInfo> {
        self.0
            .lock()
            .ok()?
            .remove(&local_src_port)
            .filter(|s| s.created_at.elapsed() <= Self::TTL)
    }
}

/// Live counters shared across clones. RX and TX count complete IP packets
/// read from and successfully written to the TUN, respectively, in bytes.
#[derive(Clone, Default)]
pub struct Telemetry {
    pub rx_bytes: Arc<AtomicU64>,
    pub tx_bytes: Arc<AtomicU64>,
    pub active_tcp: Arc<AtomicU64>,
    pub active_udp: Arc<AtomicU64>,
    pub dns_queries: Arc<AtomicU64>,
    pub quic_blocked: Arc<AtomicU64>,
}

#[derive(Clone)]
pub struct Control {
    stop: Arc<AtomicBool>,
    waker: Arc<Waker>,
    telemetry: Telemetry,
}

impl Control {
    pub fn telemetry(&self) -> Telemetry {
        self.telemetry.clone()
    }

    pub fn shutdown(&self) -> io::Result<()> {
        self.stop.store(true, Ordering::Release);
        self.waker.wake()
    }
    pub fn wake(&self) -> io::Result<()> {
        self.waker.wake()
    }
}

#[derive(Hash, PartialEq, Eq, Clone, Copy, Debug)]
pub(crate) struct Key {
    pub client: SocketAddr,
    pub remote: SocketAddr,
}

impl Key {
    fn parse(p: ip::Packet<'_>) -> Option<Self> {
        Some(Self {
            client: SocketAddr::new(p.src, ip::word(p.payload, 0)?),
            remote: SocketAddr::new(p.dst, ip::word(p.payload, 2)?),
        })
    }
}

/// Queued packets occupy the front of the deque. Cleared buffers at the
/// back are reused across bursts, including for zero-length datagrams.
pub(crate) struct PacketQueue<const LIMIT: usize> {
    buffers: VecDeque<Vec<u8>>,
    queued: usize,
}

impl<const LIMIT: usize> PacketQueue<LIMIT> {
    pub fn new() -> Self {
        Self {
            buffers: VecDeque::with_capacity(LIMIT),
            queued: 0,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.queued == 0
    }

    pub fn front(&self) -> Option<&[u8]> {
        if self.is_empty() {
            return None;
        }
        self.buffers.front().map(Vec::as_slice)
    }

    pub fn push(&mut self, data: &[u8]) {
        if self.queued >= LIMIT {
            return;
        }
        if self.queued == self.buffers.len() {
            self.buffers.push_back(Vec::new());
        }
        if let Some(packet) = self.buffers.get_mut(self.queued) {
            packet.extend_from_slice(data);
            self.queued = self.queued.saturating_add(1);
        }
    }

    pub fn recycle_front(&mut self) {
        if let Some(mut packet) = self.buffers.pop_front() {
            packet.clear();
            self.buffers.push_back(packet);
            self.queued = self.queued.saturating_sub(1);
        }
    }
}

pub(crate) struct Tun {
    file: File,
    backlog: PacketQueue<1024>,
    tx_bytes: Arc<AtomicU64>,
    pub mtu: usize,
    resume_pending: bool,
}

fn write_packet(file: &mut File, bytes: &[u8]) -> io::Result<bool> {
    loop {
        match file.write(bytes) {
            Ok(n) if n == bytes.len() => return Ok(true),
            Ok(_) => return Err(io::Error::new(io::ErrorKind::WriteZero, "short TUN write")),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => return Ok(false),
            Err(e) => return Err(e),
        }
    }
}

impl Tun {
    pub(crate) fn new(fd: OwnedFd, mtu: usize, tx_bytes: Arc<AtomicU64>) -> Self {
        Self {
            file: fd.into(),
            backlog: PacketQueue::new(),
            tx_bytes,
            mtu,
            resume_pending: false,
        }
    }

    pub fn is_congested(&self) -> bool {
        self.backlog.queued >= 768
    }

    pub fn send(&mut self, buf: &[u8]) -> io::Result<()> {
        if self.backlog.is_empty() && write_packet(&mut self.file, buf)? {
            self.tx_bytes.fetch_add(buf.len() as u64, Ordering::Relaxed);
            return Ok(());
        }
        // Reserve the last 256 slots for control traffic and datagrams.
        self.backlog.push(buf);
        self.resume_pending |= self.is_congested();
        Ok(())
    }
    fn flush(&mut self) -> io::Result<bool> {
        while let Some(front) = self.backlog.front() {
            if !write_packet(&mut self.file, front)? {
                break;
            }
            self.tx_bytes
                .fetch_add(front.len() as u64, Ordering::Relaxed);
            self.backlog.recycle_front();
        }
        Ok(self.backlog.queued < 128 && std::mem::take(&mut self.resume_pending))
    }
    pub fn error(&mut self, buf: &mut [u8], n: usize, reason: Error) -> io::Result<()> {
        if let Some(len) = icmpv6::error(buf, n, reason) {
            self.send(&buf[..len])?;
        }
        Ok(())
    }
}

/// Owns the TUN fd. Dropping the reactor closes it and all registered sockets.
pub struct Reactor {
    poll: Poll,
    tun: Tun,
    control: Control,
    config: Config,
    protect: Box<dyn Fn(RawFd) -> bool + Send>,
    dns: FakeDns,
    snoop_cache: Option<SnoopCache>,
    sessions: SessionTable,
    tcp: HashMap<Key, TcpFlow>,
    time_wait: HashMap<Key, TimeWait>,
    udp: HashMap<Key, UdpFlow>,
    tokens: HashMap<Token, (u8, Key)>,
    next: usize,
}

impl Reactor {
    pub fn new(
        fd: OwnedFd,
        mut config: Config,
        protect: impl Fn(RawFd) -> bool + Send + 'static,
    ) -> io::Result<(Self, Control, SessionTable)> {
        let raw = fd.as_raw_fd();
        // SAFETY: the live OwnedFd holds raw throughout both calls and registration.
        let flags = unsafe { libc::fcntl(raw, libc::F_GETFL) };
        if flags == -1 || unsafe { libc::fcntl(raw, libc::F_SETFL, flags | libc::O_NONBLOCK) } == -1
        {
            return Err(io::Error::last_os_error());
        }
        let poll = Poll::new()?;
        poll.registry().register(&mut SourceFd(&raw), TUN, BOTH)?;
        let control = Control {
            stop: Arc::new(AtomicBool::new(false)),
            waker: Arc::new(Waker::new(poll.registry(), CONTROL)?),
            telemetry: Telemetry::default(),
        };
        config.mtu = config.mtu.clamp(576, ip::MAX_PACKET);
        let tun = Tun::new(fd, config.mtu, control.telemetry.tx_bytes.clone());
        let sessions = SessionTable::default();
        let snoop_cache = config.lookup.is_none().then(SnoopCache::new);
        let mut dns = if config.lookup.is_some() {
            FakeDns::default()
        } else {
            FakeDns::with_capacity(0)
        };
        dns.allow_v6 = config.fake_dns_v6;
        if config.lookup.is_some() {
            if let Some(callback) = config.on_query.take() {
                dns.notify_queries(callback)?;
            }
        }
        Ok((
            Self {
                poll,
                tun,
                control: control.clone(),
                config,
                protect: Box::new(protect),
                dns,
                snoop_cache,
                sessions: sessions.clone(),
                tcp: HashMap::new(),
                time_wait: HashMap::new(),
                udp: HashMap::new(),
                tokens: HashMap::new(),
                next: 2,
            },
            control,
            sessions,
        ))
    }

    pub fn session_table(&self) -> SessionTable {
        self.sessions.clone()
    }

    fn token(&mut self) -> Token {
        loop {
            let t = Token(self.next);
            self.next = self.next.wrapping_add(1).max(2);
            if !self.tokens.contains_key(&t) {
                return t;
            }
        }
    }

    fn open(&self, key: Key, tcp: bool) -> io::Result<Socket> {
        let ip = key.remote.ip();
        let name = self
            .dns
            .reverse_shared(ip)
            .or_else(|| self.snoop_cache.as_ref()?.reverse(ip));
        let requested = if tcp {
            self.config.tcp_redirect
        } else {
            None
        };
        let decision = match requested {
            Some(proxy) => RouteDecision::Redirect(proxy),
            None => self
                .config
                .router
                .as_ref()
                .map_or(RouteDecision::Direct, |route| {
                    route(key.remote, name.map(AsRef::as_ref))
                }),
        };
        let (addr, redirect) = match decision {
            RouteDecision::Reject => return Err(io::ErrorKind::ConnectionRefused.into()),
            RouteDecision::Redirect(proxy) => (proxy, true),
            RouteDecision::Direct => {
                let real = self
                    .dns
                    .destination(ip, |name, v6| self.config.lookup.as_ref()?(name, v6))
                    .ok_or(io::ErrorKind::AddrNotAvailable)?;
                (SocketAddr::new(real, key.remote.port()), false)
            }
        };
        let bind = match (addr.is_ipv6(), redirect) {
            (true, true) => IpAddr::V6(Ipv6Addr::LOCALHOST),
            (true, false) => IpAddr::V6(Ipv6Addr::UNSPECIFIED),
            (false, true) => IpAddr::V4(Ipv4Addr::LOCALHOST),
            (false, false) => IpAddr::V4(Ipv4Addr::UNSPECIFIED),
        };
        let (kind, proto) = if tcp {
            (Type::STREAM, Protocol::TCP)
        } else {
            (Type::DGRAM, Protocol::UDP)
        };
        // TCP, UDP and different address families can share a port number.
        // Retry a collision before publishing a new redirect to the listener.
        for _ in 0..8 {
            let socket = Socket::new(Domain::for_address(addr), kind, Some(proto))?;
            socket.set_nonblocking(true)?;
            socket.bind(&SocketAddr::new(bind, 0).into())?;
            let local_proxy = redirect && addr.ip().is_loopback();
            if !local_proxy && !(self.protect)(socket.as_raw_fd()) {
                return Err(io::ErrorKind::PermissionDenied.into());
            }
            let port = if redirect {
                let port = socket
                    .local_addr()?
                    .as_socket()
                    .ok_or(io::ErrorKind::AddrNotAvailable)?
                    .port();
                let info = SessionInfo {
                    client: key.client,
                    original_dst: key.remote,
                    domain: name.cloned(),
                    created_at: Instant::now(),
                };
                if !self.sessions.try_insert(port, info)? {
                    continue;
                }
                Some(port)
            } else {
                None
            };
            if let Err(e) = socket.connect(&addr.into()) {
                if !tcp || e.raw_os_error() != Some(libc::EINPROGRESS) {
                    if let Some(port) = port {
                        self.sessions.take(port);
                    }
                    return Err(e);
                }
            }
            return Ok(socket);
        }
        Err(io::ErrorKind::AddrInUse.into())
    }

    /// Runs on the calling thread until shutdown, TUN EOF, or a reactor I/O error.
    pub fn run(mut self) -> io::Result<()> {
        let mut events = Events::with_capacity(514);
        let mut buf = [0u8; ip::MAX_PACKET];
        while !self.control.stop.load(Ordering::Acquire) {
            let deadline = self
                .tcp
                .values()
                .map(TcpFlow::deadline)
                .chain(self.udp.values().map(UdpFlow::deadline))
                .chain(self.time_wait.values().map(|entry| entry.until))
                .min();
            let timeout = deadline.map(|d| d.saturating_duration_since(Instant::now()));
            match self.poll.poll(&mut events, timeout) {
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                other => other?,
            }
            for event in &events {
                if self.control.stop.load(Ordering::Acquire) {
                    return Ok(());
                }
                let token = event.token();
                if token == TUN {
                    if event.is_writable() {
                        self.flush_tun(&mut buf)?;
                    }
                    if event.is_readable() || event.is_read_closed() || event.is_error() {
                        loop {
                            if self.control.stop.load(Ordering::Acquire) {
                                return Ok(());
                            }
                            match self.tun.file.read(&mut buf) {
                                Ok(0) => return Ok(()),
                                Ok(n) => {
                                    self.control
                                        .telemetry
                                        .rx_bytes
                                        .fetch_add(n as u64, Ordering::Relaxed);
                                    self.packet(&mut buf, n)?;
                                }
                                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                                Err(e) => return Err(e),
                            }
                        }
                    }
                } else if let Some(&(proto, key)) = self.tokens.get(&token) {
                    if proto == TCP {
                        if let Some(flow) = self.tcp.get_mut(&key) {
                            flow.ready(&mut self.tun, &mut buf, Instant::now())?;
                        }
                    } else if let Some(flow) = self.udp.get_mut(&key) {
                        flow.ready(
                            &mut self.tun,
                            &mut buf,
                            &self.control.stop,
                            self.snoop_cache.as_mut(),
                        )?;
                    }
                }
            }
            self.sweep(&mut buf, Instant::now())?;
        }
        Ok(())
    }

    fn flush_tun(&mut self, buf: &mut [u8]) -> io::Result<()> {
        if self.tun.flush()? {
            // ET may have already delivered the only read edge.
            let now = Instant::now();
            for flow in self.tcp.values_mut() {
                if self.tun.is_congested() {
                    break;
                }
                flow.drive(&mut self.tun, buf, now)?;
            }
        }
        Ok(())
    }

    fn sweep(&mut self, buf: &mut [u8], now: Instant) -> io::Result<()> {
        for flow in self.tcp.values_mut() {
            if !flow.closed && flow.deadline() <= now {
                flow.timer(&mut self.tun, buf, now)?;
            }
        }
        self.time_wait.retain(|_, entry| entry.until > now);
        self.tcp.retain(|key, f| {
            if f.closed {
                self.tokens.remove(&f.token);
                self.control
                    .telemetry
                    .active_tcp
                    .fetch_sub(1, Ordering::Relaxed);
                if let Some(state) = f.time_wait() {
                    if self.time_wait.len() >= LIMIT {
                        if let Some((&oldest, _)) =
                            self.time_wait.iter().min_by_key(|(_, s)| s.until)
                        {
                            self.time_wait.remove(&oldest);
                        }
                    }
                    self.time_wait.insert(*key, state);
                }
            }
            !f.closed
        });
        self.udp.retain(|_, f| {
            let keep = !f.closed && f.deadline() > now;
            if !keep {
                self.tokens.remove(&f.token);
                self.control
                    .telemetry
                    .active_udp
                    .fetch_sub(1, Ordering::Relaxed);
            }
            keep
        });
        Ok(())
    }

    fn packet(&mut self, buf: &mut [u8], n: usize) -> io::Result<()> {
        let Some(p) = ip::parse(&buf[..n]) else {
            return Ok(());
        };
        if p.src.is_ipv4() && ip::checksum(&p.raw[..p.raw.len() - p.payload.len()]) != 0 {
            return Ok(());
        }
        if p.raw.len() > self.config.mtu {
            return self
                .tun
                .error(buf, n, Error::PacketTooBig(self.config.mtu as u32));
        }
        if p.hop_limit <= 1 {
            return self.tun.error(buf, n, Error::TimeExceeded);
        }
        if p.protocol == ICMPV6 {
            if let Some(len) = icmpv6::echo_reply(&mut buf[..n]) {
                self.tun.send(&buf[..len])?;
            }
            return Ok(());
        }
        if !matches!(p.protocol, UDP | TCP) {
            return Ok(());
        }
        let Some(key) = Key::parse(p) else {
            return Ok(());
        };
        let no_check = p.protocol == UDP && ip::word(p.payload, 6) == Some(0);
        if (no_check && p.src.is_ipv6())
            || (!no_check && ip::transport_checksum(p.src, p.dst, p.protocol, p.payload) != Some(0))
        {
            return Ok(());
        }
        let now = Instant::now();
        if p.protocol == UDP {
            if p.payload.len() < 8
                || ip::word(p.payload, 4).map(usize::from) != Some(p.payload.len())
            {
                return Ok(());
            }
            if self.config.block_quic && key.remote.port() == 443 {
                self.control
                    .telemetry
                    .quic_blocked
                    .fetch_add(1, Ordering::Relaxed);
                return self.tun.error(buf, n, Error::PortUnreachable);
            }
            if key.remote.port() == 53 {
                self.control
                    .telemetry
                    .dns_queries
                    .fetch_add(1, Ordering::Relaxed);
            }
            if key.remote.port() == 53 && self.config.lookup.is_some() {
                let offset = ip::header_len(p.src) + 8;
                let size = p.payload.len() - 8;
                let end = p.raw.len();
                if end - size != offset {
                    buf.copy_within(end - size..end, offset);
                }
                if let Some(len) = self.dns.answer(&mut buf[offset..], size) {
                    udp_flow::reply(key, buf, len, &mut self.tun)?;
                }
                return Ok(());
            }
            if !self.udp.contains_key(&key) {
                if self.udp.len() >= LIMIT {
                    return Ok(());
                }
                let t = self.token();
                let Ok(flow) = self
                    .open(key, false)
                    .and_then(|s| UdpFlow::new(s, key, t, self.poll.registry(), now))
                else {
                    return self.tun.error(buf, n, Error::HostUnreachable);
                };
                self.udp.insert(key, flow);
                self.tokens.insert(t, (UDP, key));
                self.control
                    .telemetry
                    .active_udp
                    .fetch_add(1, Ordering::Relaxed);
            }
            if let Some(f) = self.udp.get_mut(&key) {
                if f.closed {
                    return Ok(());
                }
                if let Err(e) = f.send(p, now) {
                    f.closed = true;
                    let reason = if e.kind() == io::ErrorKind::ConnectionRefused {
                        Error::PortUnreachable
                    } else {
                        Error::HostUnreachable
                    };
                    self.tun.error(buf, n, reason)?;
                }
            }
        } else {
            let Some(seg) = tcp_flow::Segment::parse(p.payload) else {
                return Ok(());
            };
            if self.config.block_dot && key.remote.port() == 853 {
                return tcp_flow::control_reply(key, seg.reset(), &mut self.tun, buf);
            }
            if !self.tcp.contains_key(&key) {
                if seg.is_syn() {
                    self.time_wait.remove(&key);
                } else if let Some(entry) = self.time_wait.get(&key) {
                    return tcp_flow::control_reply(key, entry.reply(&seg), &mut self.tun, buf);
                }
                if !seg.is_syn() || self.tcp.len() >= LIMIT {
                    return tcp_flow::control_reply(key, seg.reset(), &mut self.tun, buf);
                }
                let t = self.token();
                let Ok(flow) = self.open(key, true).and_then(|s| {
                    TcpFlow::new(s, key, t, self.poll.registry(), &seg, now, self.config.mtu)
                }) else {
                    return tcp_flow::control_reply(key, seg.reset(), &mut self.tun, buf);
                };
                self.tokens.insert(t, (TCP, key));
                self.tcp.insert(key, flow);
                self.control
                    .telemetry
                    .active_tcp
                    .fetch_add(1, Ordering::Relaxed);
            }
            if let Some(f) = self.tcp.get_mut(&key) {
                // The next datagram in this ET drain can repeat a FIN before
                // sweep has moved the completed connection into TIME_WAIT.
                if f.closed {
                    if let Some(entry) = f.time_wait() {
                        return tcp_flow::control_reply(key, entry.reply(&seg), &mut self.tun, buf);
                    }
                    return Ok(());
                }
                f.ingest(seg, now);
                f.drive(&mut self.tun, buf, now)?;
            }
        }
        Ok(())
    }
}

impl Drop for Reactor {
    fn drop(&mut self) {
        self.control
            .telemetry
            .active_tcp
            .store(0, Ordering::Relaxed);
        self.control
            .telemetry
            .active_udp
            .store(0, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::os::unix::net::UnixDatagram;

    const RST: u8 = 4;
    const ACK: u8 = 16;

    #[test]
    fn redirect_port_collisions_preserve_live_sessions_and_prune_expired_ones() -> io::Result<()> {
        let table = SessionTable::default();
        let info = SessionInfo {
            client: (Ipv4Addr::LOCALHOST, 1234).into(),
            original_dst: (Ipv4Addr::LOCALHOST, 80).into(),
            domain: None,
            created_at: Instant::now(),
        };
        let mut old = info.clone();
        old.created_at = info
            .created_at
            .checked_sub(Duration::from_secs(61))
            .ok_or(io::ErrorKind::InvalidInput)?;
        assert!(table.try_insert(1, old)?);
        assert!(table.try_insert(2, info.clone())?);
        assert!(!table.try_insert(
            2,
            SessionInfo {
                domain: Some(Arc::from("new.example")),
                ..info.clone()
            }
        )?);
        assert!(table.lookup(2).is_some_and(|s| s.domain.is_none()));
        assert!(table.try_insert(1, info)?);
        Ok(())
    }

    #[test]
    fn session_take_removes_the_exact_redirect_entry() -> io::Result<()> {
        let table = SessionTable::default();
        let info = SessionInfo {
            client: (Ipv4Addr::LOCALHOST, 1234).into(),
            original_dst: (Ipv4Addr::LOCALHOST, 443).into(),
            domain: Some(Arc::from("taken.example")),
            created_at: Instant::now(),
        };
        assert!(table.try_insert(41000, info.clone())?);
        assert_eq!(table.lookup(41000).and_then(|s| s.domain).as_deref(), Some("taken.example"));
        let taken = table.take(41000).ok_or(io::ErrorKind::NotFound)?;
        assert_eq!(taken.original_dst.port(), 443);
        assert!(table.take(41000).is_none());
        Ok(())
    }

    #[test]
    fn session_table_honors_hard_cap_and_drops_oldest_redirects() -> io::Result<()> {
        let table = SessionTable::default();
        let base = Instant::now();
        let total = u32::try_from(SessionTable::LIMIT).unwrap_or(4096) + 128;
        for port in 0..total {
            let info = SessionInfo {
                client: (Ipv4Addr::LOCALHOST, 1234).into(),
                original_dst: (Ipv4Addr::LOCALHOST, 80).into(),
                domain: Some(Arc::from(format!("cap-{port}.example"))),
                created_at: base + Duration::from_micros(u64::from(port)),
            };
            assert!(table.try_insert(u16::try_from(port).unwrap_or(u16::MAX), info)?);
        }
        let len = table.0.lock().map_err(|_| io::ErrorKind::Other)?.len();
        assert!(len <= SessionTable::LIMIT, "session table grew to {len}");
        // The newest records survive while the oldest redirects were evicted.
        assert!(table.lookup(u16::try_from(total - 1).unwrap_or(u16::MAX)).is_some());
        assert!(table.lookup(0).is_none());
        Ok(())
    }

    #[test]
    fn session_table_concurrent_inserts_and_takes_stay_bounded() -> io::Result<()> {
        let table = SessionTable::default();
        let barrier = Arc::new(std::sync::Barrier::new(6));
        let mut workers = Vec::new();
        for worker in 0..4u16 {
            let table = table.clone();
            let barrier = barrier.clone();
            workers.push(std::thread::spawn(move || {
                barrier.wait();
                for index in 0..2048u16 {
                    let port = worker.wrapping_mul(4096).wrapping_add(index);
                    let info = SessionInfo {
                        client: (Ipv4Addr::LOCALHOST, port).into(),
                        original_dst: (Ipv4Addr::LOCALHOST, 443).into(),
                        domain: None,
                        created_at: Instant::now(),
                    };
                    let _ = table.try_insert(port, info);
                    let _ = table.take(port);
                    let _ = table.lookup(port);
                }
            }));
        }
        for _ in 0..2 {
            let table = table.clone();
            let barrier = barrier.clone();
            workers.push(std::thread::spawn(move || {
                barrier.wait();
                for port in 0..4096u16 {
                    let _ = table.take(port);
                }
            }));
        }
        for worker in workers {
            assert!(worker.join().is_ok());
        }
        let len = table.0.lock().map_err(|_| io::ErrorKind::Other)?.len();
        assert!(len <= SessionTable::LIMIT, "session table grew to {len}");
        Ok(())
    }

    #[test]
    fn dot_and_quic_refusals_are_stateless_and_counted() -> io::Result<()> {
        let (fd, peer) = UnixDatagram::pair()?;
        peer.set_nonblocking(true)?;
        let config = Config {
            lookup: None,
            fake_dns_v6: true,
            router: None,
            tcp_redirect: None,
            on_query: None,
            block_quic: true,
            block_dot: true,
            mtu: ip::MTU,
        };
        let (mut reactor, control, _) = Reactor::new(fd.into(), config, |_| true)?;
        let mut buf = [0u8; ip::MAX_PACKET];

        let tcp = tcp_syn(853);
        let n = tcp.len();
        buf[..n].copy_from_slice(&tcp);
        reactor.packet(&mut buf, n)?;
        let mut reply = [0u8; ip::MTU];
        let size = peer.recv(&mut reply)?;
        let p = ip::parse(&reply[..size]).ok_or(io::ErrorKind::InvalidData)?;
        assert_eq!(p.protocol, ip::TCP);
        assert_eq!(p.payload[13] & (RST | ACK), RST | ACK);
        assert!(reactor.tcp.is_empty() && reactor.udp.is_empty());

        let udp = udp_packet(443);
        let n = udp.len();
        buf[..n].copy_from_slice(&udp);
        reactor.packet(&mut buf, n)?;
        let size = peer.recv(&mut reply)?;
        let p = ip::parse(&reply[..size]).ok_or(io::ErrorKind::InvalidData)?;
        assert_eq!(p.protocol, 1);
        assert_eq!(&p.payload[..2], &[3, 3]);
        assert_eq!(control.telemetry.quic_blocked.load(Ordering::Relaxed), 1);
        assert!(reactor.udp.is_empty());
        Ok(())
    }

    fn tcp_syn(dst_port: u16) -> Vec<u8> {
        let src = IpAddr::from([10, 0, 0, 2]);
        let dst = IpAddr::from([8, 8, 8, 8]);
        let mut packet = vec![0u8; 40];
        packet[0] = 0x45;
        packet[2..4].copy_from_slice(&40u16.to_be_bytes());
        packet[8] = 64;
        packet[9] = ip::TCP;
        packet[12..16].copy_from_slice(&[10, 0, 0, 2]);
        packet[16..20].copy_from_slice(&[8, 8, 8, 8]);
        let ip_check = ip::checksum(&packet[..20]);
        packet[10..12].copy_from_slice(&ip_check.to_be_bytes());
        packet[20..22].copy_from_slice(&53000u16.to_be_bytes());
        packet[22..24].copy_from_slice(&dst_port.to_be_bytes());
        packet[24..28].copy_from_slice(&100u32.to_be_bytes());
        packet[32] = 5 << 4;
        packet[33] = 2;
        packet[34..36].copy_from_slice(&65535u16.to_be_bytes());
        let check = ip::transport_checksum(src, dst, ip::TCP, &packet[20..]).unwrap_or(0);
        packet[36..38].copy_from_slice(&check.to_be_bytes());
        packet
    }

    fn udp_packet(dst_port: u16) -> Vec<u8> {
        let src = IpAddr::from([10, 0, 0, 2]);
        let dst = IpAddr::from([8, 8, 8, 8]);
        let mut packet = vec![0u8; 31];
        let total = packet.len() as u16;
        packet[0] = 0x45;
        packet[2..4].copy_from_slice(&total.to_be_bytes());
        packet[8] = 64;
        packet[9] = ip::UDP;
        packet[12..16].copy_from_slice(&[10, 0, 0, 2]);
        packet[16..20].copy_from_slice(&[8, 8, 8, 8]);
        let ip_check = ip::checksum(&packet[..20]);
        packet[10..12].copy_from_slice(&ip_check.to_be_bytes());
        packet[20..22].copy_from_slice(&53000u16.to_be_bytes());
        packet[22..24].copy_from_slice(&dst_port.to_be_bytes());
        packet[24..26].copy_from_slice(&11u16.to_be_bytes());
        packet[20 + 8..].copy_from_slice(&[1, 2, 3]);
        let check = ip::transport_checksum(src, dst, ip::UDP, &packet[20..]).unwrap_or(0);
        packet[26..28].copy_from_slice(&check.to_be_bytes());
        packet
    }

    #[test]
    fn tun_low_water_resumes_tcp_without_a_second_read_edge() -> io::Result<()> {
        let (fd, peer) = UnixDatagram::pair()?;
        peer.set_nonblocking(true)?;
        let (mut reactor, _, _) = Reactor::new(fd.into(), Config::default(), |_| true)?;
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let client = std::net::TcpStream::connect(listener.local_addr()?)?;
        let (mut server, _) = listener.accept()?;
        let key = Key {
            client: client.local_addr()?,
            remote: client.peer_addr()?,
        };
        client.set_nonblocking(true)?;
        let mut buf = [0; ip::MTU];
        let mut header = [0; 24];
        header[12..16].copy_from_slice(&[0x60, 2, 0x20, 0]);
        header[20..].copy_from_slice(&[2, 4, 0, 1]); // MSS 1
        let syn = tcp_flow::Segment::parse(&header).ok_or(io::ErrorKind::InvalidData)?;
        let now = Instant::now();
        let mut flow = TcpFlow::new(
            client.into(),
            key,
            Token(2),
            reactor.poll.registry(),
            &syn,
            now,
            ip::MTU,
        )?;
        flow.ready(&mut reactor.tun, &mut buf, now)?;
        let n = peer.recv(&mut buf)?;
        let reply = ip::parse(&buf[..n]).ok_or(io::ErrorKind::InvalidData)?;
        let iss = u32::from_be_bytes(
            reply.payload[4..8]
                .try_into()
                .map_err(|_| io::ErrorKind::InvalidData)?,
        );
        header[4..8].copy_from_slice(&1u32.to_be_bytes());
        header[8..12].copy_from_slice(&iss.wrapping_add(1).to_be_bytes());
        header[13] = 16;
        flow.ingest(
            tcp_flow::Segment::parse(&header).ok_or(io::ErrorKind::InvalidData)?,
            now,
        );
        for _ in 0..767 {
            reactor.tun.backlog.push(&[0]);
        }
        server.write_all(b"ab")?;
        flow.ready(&mut reactor.tun, &mut buf, now)?;
        assert_eq!(reactor.tun.backlog.queued, 768);
        reactor.tcp.insert(key, flow);
        let mut received = Vec::new();
        while !reactor.tun.backlog.is_empty() {
            reactor.flush_tun(&mut buf)?;
            while let Ok(n) = peer.recv(&mut buf) {
                if let Some(p) = ip::parse(&buf[..n]) {
                    received.extend_from_slice(&p.payload[20..]);
                }
            }
        }
        assert_eq!(received, b"ab");
        Ok(())
    }
}
