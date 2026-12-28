use crate::fake_dns::SnoopCache;
use crate::icmpv6::Error;
use crate::ip::{self, Packet, UDP};
use crate::reactor::{Key, PacketQueue, Tun};
use mio::{net::UdpSocket, Interest, Registry, Token};
use socket2::Socket;
use std::io;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

pub(crate) struct UdpFlow {
    socket: UdpSocket,
    key: Key,
    pub token: Token,
    pub closed: bool,
    last: Instant,
    pending: PacketQueue<16>,
    quote: Vec<u8>,
}

pub(crate) fn reply(key: Key, buf: &mut [u8], len: usize, tun: &mut Tun) -> io::Result<()> {
    let src = key.remote.ip();
    let off = ip::header_len(src);
    let Some(h) = buf.get_mut(off..off + 8) else {
        return Ok(());
    };
    h[..2].copy_from_slice(&key.remote.port().to_be_bytes());
    h[2..4].copy_from_slice(&key.client.port().to_be_bytes());
    let size = len.saturating_add(8);
    h[4..6].copy_from_slice(&(size as u16).to_be_bytes());
    if let Some(n) = ip::frame(buf, src, key.client.ip(), UDP, size) {
        tun.send(&buf[..n])?;
    }
    Ok(())
}

fn transmit(socket: &UdpSocket, data: &[u8]) -> io::Result<bool> {
    loop {
        match socket.send(data) {
            Ok(_) => return Ok(true),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => return Ok(false),
            Err(e) => return Err(e),
        }
    }
}

impl UdpFlow {
    pub fn new(
        socket: Socket,
        key: Key,
        token: Token,
        reg: &Registry,
        now: Instant,
    ) -> io::Result<Self> {
        let mut socket = UdpSocket::from_std(socket.into());
        reg.register(
            &mut socket,
            token,
            Interest::READABLE.add(Interest::WRITABLE),
        )?;
        Ok(Self {
            socket,
            key,
            token,
            last: now,
            closed: false,
            pending: PacketQueue::new(),
            quote: Vec::new(),
        })
    }

    pub fn deadline(&self) -> Instant {
        self.last
            .checked_add(Duration::from_secs(45))
            .unwrap_or(self.last)
    }

    pub fn send(&mut self, p: Packet<'_>, now: Instant) -> io::Result<()> {
        let data = &p.payload[8..];
        if !(self.pending.is_empty() && transmit(&self.socket, data)?) {
            self.pending.push(data);
        }
        // Keep the original packet for asynchronous ECONNREFUSED from connected UDP.
        self.quote.clear();
        self.quote.extend_from_slice(p.raw);
        self.last = now;
        Ok(())
    }

    pub fn ready(
        &mut self,
        tun: &mut Tun,
        buf: &mut [u8],
        stop: &AtomicBool,
        mut snoop: Option<&mut SnoopCache>,
    ) -> io::Result<()> {
        if self.closed {
            return Ok(());
        }
        while let Some(data) = self.pending.front() {
            match transmit(&self.socket, data) {
                Ok(true) => {
                    self.pending.recycle_front();
                }
                Ok(false) => break,
                Err(_) => {
                    self.closed = true;
                    return Ok(());
                }
            }
        }
        let off = ip::header_len(self.key.remote.ip()) + 8;
        while !stop.load(Ordering::Acquire) {
            match self.socket.recv(&mut buf[off..]) {
                Ok(len) => {
                    self.last = Instant::now();
                    if self.key.remote.port() == 53 {
                        if let Some(cache) = snoop.as_deref_mut() {
                            cache.observe(&buf[off..off.saturating_add(len)]);
                        }
                    }
                    reply(self.key, buf, len, tun)?;
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                Err(e) => {
                    if e.kind() == io::ErrorKind::ConnectionRefused {
                        let n = self.quote.len();
                        buf[..n].copy_from_slice(&self.quote);
                        tun.error(buf, n, Error::PortUnreachable)?;
                    }
                    self.closed = true;
                    break;
                }
            }
        }
        Ok(())
    }
}
