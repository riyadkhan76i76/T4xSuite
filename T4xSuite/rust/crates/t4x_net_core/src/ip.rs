//! IP framing. The parser excludes link padding and rejects fragments needing reassembly.
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

pub const TCP: u8 = 6;
pub const UDP: u8 = 17;
pub const ICMPV6: u8 = 58;
pub const MTU: usize = 1500;
pub(crate) const MAX_PACKET: usize = u16::MAX as usize;

#[derive(Clone, Copy, Debug)]
pub struct Packet<'a> {
    pub src: IpAddr,
    pub dst: IpAddr,
    pub protocol: u8,
    pub hop_limit: u8,
    pub raw: &'a [u8],
    pub payload: &'a [u8],
}

pub(crate) fn word(b: &[u8], i: usize) -> Option<u16> {
    Some(u16::from_be_bytes(b.get(i..)?.get(..2)?.try_into().ok()?))
}

pub fn parse(bytes: &[u8]) -> Option<Packet<'_>> {
    match bytes.first()? >> 4 {
        4 => {
            let header = bytes.get(..20)?;
            let ihl = usize::from(header[0] & 15) * 4;
            let raw = bytes.get(..usize::from(word(header, 2)?))?;
            if ihl < 20 || word(header, 6)? & 0x3fff != 0 {
                return None;
            }
            Some(Packet {
                src: Ipv4Addr::from(<[u8; 4]>::try_from(&header[12..16]).ok()?).into(),
                dst: Ipv4Addr::from(<[u8; 4]>::try_from(&header[16..20]).ok()?).into(),
                protocol: header[9],
                hop_limit: header[8],
                raw,
                payload: raw.get(ihl..)?,
            })
        }
        6 => {
            let h = bytes.get(..40)?;
            let raw = bytes.get(..40 + usize::from(word(h, 4)?))?;
            let mut next = h[6];
            let mut payload = &raw[40..];
            let mut count = 0;
            while matches!(next, 0 | 43 | 44 | 60) {
                if count == 8 {
                    return None;
                }
                let ext = payload.get(..8)?;
                let len = if next == 44 {
                    if word(ext, 2)? != 0 {
                        return None;
                    }
                    8
                } else {
                    (usize::from(ext[1]) + 1) * 8
                };
                next = ext[0];
                payload = payload.get(len..)?;
                count += 1;
            }
            Some(Packet {
                src: Ipv6Addr::from(<[u8; 16]>::try_from(&h[8..24]).ok()?).into(),
                dst: Ipv6Addr::from(<[u8; 16]>::try_from(&h[24..40]).ok()?).into(),
                protocol: next,
                hop_limit: h[7],
                raw,
                payload,
            })
        }
        _ => None,
    }
}

fn sum(data: &[u8]) -> u64 {
    let (pairs, tail) = data.as_chunks::<2>();
    let n: u64 = pairs
        .iter()
        .map(|&p| u64::from(u16::from_be_bytes(p)))
        .sum();
    n + tail.first().map_or(0, |&v| u64::from(v) << 8)
}

fn finish(mut n: u64) -> u16 {
    while n > 0xffff {
        n = (n & 0xffff) + (n >> 16);
    }
    !(n as u16)
}

pub fn checksum(data: &[u8]) -> u16 {
    finish(sum(data))
}

/// RFC 1071 over the upper-layer message and the appropriate IP pseudo-header.
/// The result is zero when verifying an intact checksummed message.
pub fn transport_checksum(src: IpAddr, dst: IpAddr, protocol: u8, data: &[u8]) -> Option<u16> {
    let pseudo = match (src, dst) {
        (IpAddr::V4(s), IpAddr::V4(d)) => {
            sum(&s.octets()) + sum(&d.octets()) + u64::from(u16::try_from(data.len()).ok()?)
        }
        (IpAddr::V6(s), IpAddr::V6(d)) => {
            sum(&s.octets())
                + sum(&d.octets())
                + sum(&u32::try_from(data.len()).ok()?.to_be_bytes())
        }
        _ => return None,
    };
    Some(finish(pseudo + u64::from(protocol) + sum(data)))
}

pub(crate) fn header_len(addr: IpAddr) -> usize {
    if addr.is_ipv6() {
        40
    } else {
        20
    }
}

/// Complete an in-place packet with payload already at the fixed IP header offset.
pub(crate) fn frame(
    buf: &mut [u8],
    src: IpAddr,
    dst: IpAddr,
    proto: u8,
    len: usize,
) -> Option<usize> {
    let off = header_len(src);
    let size = off.checked_add(len)?;
    let (h, body) = buf.get_mut(..size)?.split_at_mut(off);
    h.fill(0);
    match (src, dst) {
        (IpAddr::V4(s), IpAddr::V4(d)) => {
            h[0] = 0x45;
            h[2..4].copy_from_slice(&u16::try_from(size).ok()?.to_be_bytes());
            h[6] = 0x40;
            h[8] = 64;
            h[9] = proto;
            h[12..16].copy_from_slice(&s.octets());
            h[16..20].copy_from_slice(&d.octets());
            let check = checksum(h);
            h[10..12].copy_from_slice(&check.to_be_bytes());
        }
        (IpAddr::V6(s), IpAddr::V6(d)) => {
            h[0] = 0x60;
            h[4..6].copy_from_slice(&u16::try_from(len).ok()?.to_be_bytes());
            h[6] = proto;
            h[7] = 64;
            h[8..24].copy_from_slice(&s.octets());
            h[24..40].copy_from_slice(&d.octets());
        }
        _ => return None,
    }
    let pos = match proto {
        TCP => 16,
        UDP => 6,
        ICMPV6 | 1 => 2,
        _ => return None,
    };
    body.get_mut(pos..pos + 2)?.fill(0);
    let mut check = if proto == 1 {
        checksum(body)
    } else {
        transport_checksum(src, dst, proto, body)?
    };
    if check == 0 && proto == UDP {
        check = 0xffff;
    }
    body[pos..pos + 2].copy_from_slice(&check.to_be_bytes());
    Some(size)
}
