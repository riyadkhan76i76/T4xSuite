//! In-place ICMP replies. Error messages quote the original, unmodified IP header.
use crate::ip::{self, ICMPV6};

pub fn echo_reply(buf: &mut [u8]) -> Option<usize> {
    let p = ip::parse(buf)?;
    if !p.src.is_ipv6()
        || p.protocol != ICMPV6
        || p.payload.len() < 8
        || !p.payload.starts_with(&[128, 0])
        || ip::transport_checksum(p.src, p.dst, ICMPV6, p.payload)? != 0
    {
        return None;
    }
    let (src, dst, end, len) = (p.dst, p.src, p.raw.len(), p.payload.len());
    buf.copy_within(end - len..end, 40);
    buf[40] = 129;
    ip::frame(buf, src, dst, ICMPV6, len)
}

#[derive(Clone, Copy, Debug)]
pub enum Error {
    PacketTooBig(u32),
    TimeExceeded,
    PortUnreachable,
    HostUnreachable,
}

/// Write a dual-stack ICMP error. `buf` contains the original packet followed by
/// enough spare capacity for the response, `n` is its original wire length.
pub fn error(buf: &mut [u8], n: usize, reason: Error) -> Option<usize> {
    let p = ip::parse(buf.get(..n)?)?;
    let (src, dst) = (p.dst, p.src);
    if dst.is_unspecified()
        || dst.is_multicast()
        || src.is_multicast()
        || (p.protocol == ICMPV6 && *p.payload.first()? < 128)
        || (p.protocol == 1 && matches!(*p.payload.first()?, 3 | 4 | 5 | 11 | 12))
    {
        return None;
    }
    let v6 = src.is_ipv6();
    let (kind, code, field) = match (v6, reason) {
        (true, Error::PacketTooBig(m)) => (2, 0, m),
        (true, Error::TimeExceeded) => (3, 0, 0),
        (true, Error::PortUnreachable) => (1, 4, 0),
        (true, Error::HostUnreachable) => (1, 3, 0),
        (false, Error::PacketTooBig(m)) => (3, 4, m.min(65535)),
        (false, Error::TimeExceeded) => (11, 0, 0),
        (false, Error::PortUnreachable) => (3, 3, 0),
        (false, Error::HostUnreachable) => (3, 1, 0),
    };
    let h = ip::header_len(src);
    let quote = if v6 {
        p.raw.len().min(1280 - h - 8)
    } else {
        p.raw.len() - p.payload.len() + p.payload.len().min(8)
    };
    if buf.len() < h + 8 + quote {
        return None;
    }
    buf.copy_within(..quote, h + 8);
    buf[h] = kind;
    buf[h + 1] = code;
    buf[h + 4..h + 8].copy_from_slice(&field.to_be_bytes());
    ip::frame(buf, src, dst, if v6 { ICMPV6 } else { 1 }, 8 + quote)
}
