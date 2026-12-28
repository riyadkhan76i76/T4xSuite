//! Bounded synthetic address and passive DNS caches.
use crate::ip::word;
use std::cell::Cell;
use std::collections::HashMap;
use std::hash::Hash;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::{mpsc, Arc};

pub const CAPACITY: usize = 16_384;
const V4: u32 = 0xc612_0000;
const V6: u128 = 0xfd00_7434_0078_0001_0000_0000_0000_0000;

struct Slot<K, V> {
    key: K,
    value: V,
    prev: Cell<u16>,
    next: Cell<u16>,
}

// Circular list, oldest first. Indices stay stable across touches and double
// as synthetic IP offsets. Only the reactor accesses the links.
struct Table<K, V> {
    index: HashMap<K, u16>,
    slots: Vec<Slot<K, V>>,
    oldest: Cell<u16>,
    limit: usize,
}

impl<K: Eq + Hash + Clone, V> Table<K, V> {
    fn new(limit: usize) -> Self {
        let limit = limit.min(CAPACITY);
        Self {
            index: HashMap::with_capacity(limit),
            slots: Vec::with_capacity(limit),
            oldest: Cell::new(0),
            limit,
        }
    }

    fn touch(&self, idx: u16) -> Option<&Slot<K, V>> {
        let slot = self.slots.get(usize::from(idx))?;
        let first = self.oldest.get();
        let head = &self.slots[usize::from(first)];
        let last = head.prev.get();
        if idx == first {
            self.oldest.set(slot.next.get());
        } else if idx != last {
            let prev = slot.prev.replace(last);
            let next = slot.next.replace(first);
            self.slots[usize::from(prev)].next.set(next);
            self.slots[usize::from(next)].prev.set(prev);
            self.slots[usize::from(last)].next.set(idx);
            head.prev.set(idx);
        }
        Some(slot)
    }

    fn insert_new(&mut self, key: K, value: V) -> Option<u16> {
        let idx = if self.slots.len() == self.limit {
            let idx = self.oldest.get();
            let slot = self.slots.get_mut(usize::from(idx))?;
            self.index.remove(&slot.key);
            slot.key = key.clone();
            slot.value = value;
            self.oldest.set(slot.next.get());
            idx
        } else {
            let idx = u16::try_from(self.slots.len()).ok()?;
            let first = self.oldest.get();
            let last = self
                .slots
                .get(usize::from(first))
                .map_or(idx, |s| s.prev.replace(idx));
            self.slots.push(Slot {
                key: key.clone(),
                value,
                prev: Cell::new(last),
                next: Cell::new(first),
            });
            self.slots[usize::from(last)].next.set(idx);
            idx
        };
        self.index.insert(key, idx);
        Some(idx)
    }
}

impl Table<Arc<str>, ()> {
    fn assign(&mut self, name: &str) -> Option<u16> {
        if let Some(&idx) = self.index.get(name) {
            self.touch(idx)?;
            return Some(idx);
        }
        self.insert_new(Arc::from(name), ())
    }
}

pub type OnQuery = Box<dyn Fn(&str, bool) + Send>;
struct Query {
    text: [u8; 255],
    len: usize,
    v6: bool,
}

pub struct FakeDns {
    v4: Table<Arc<str>, ()>,
    v6: Table<Arc<str>, ()>,
    pub allow_v6: bool,
    notify: Option<mpsc::SyncSender<Query>>,
}

impl Default for FakeDns {
    fn default() -> Self {
        Self::with_capacity(CAPACITY)
    }
}

impl FakeDns {
    pub fn with_capacity(limit: usize) -> Self {
        Self {
            v4: Table::new(limit),
            v6: Table::new(limit),
            allow_v6: true,
            notify: None,
        }
    }

    pub(crate) fn notify_queries(&mut self, callback: OnQuery) -> io::Result<()> {
        let (tx, rx) = mpsc::sync_channel::<Query>(256);
        std::thread::Builder::new()
            .name("t4x-dns".into())
            .spawn(move || {
                for q in rx {
                    if let Ok(name) = std::str::from_utf8(&q.text[..q.len]) {
                        callback(name, q.v6);
                    }
                }
            })?;
        self.notify = Some(tx);
        Ok(())
    }

    pub fn in_pool(addr: IpAddr) -> bool {
        match addr {
            IpAddr::V4(ip) => u32::from(ip) >> 17 == V4 >> 17,
            IpAddr::V6(ip) => u128::from(ip) >> 64 == V6 >> 64,
        }
    }

    pub fn reverse(&self, addr: IpAddr) -> Option<&str> {
        self.reverse_shared(addr).map(AsRef::as_ref)
    }

    pub(crate) fn reverse_shared(&self, addr: IpAddr) -> Option<&Arc<str>> {
        let slot = match addr {
            IpAddr::V4(ip) => self
                .v4
                .touch(u16::try_from(u32::from(ip).checked_sub(V4 + 10)?).ok()?)?,
            IpAddr::V6(ip) => self
                .v6
                .touch(u16::try_from(u128::from(ip).checked_sub(V6 + 16)?).ok()?)?,
        };
        Some(&slot.key)
    }

    /// Resolve synthetic destinations through a local, nonblocking address cache.
    /// Literal destinations bypass the cache. Unassigned pool addresses fail closed.
    pub fn destination(
        &self,
        addr: IpAddr,
        lookup: impl FnOnce(&str, bool) -> Option<IpAddr>,
    ) -> Option<IpAddr> {
        if !Self::in_pool(addr) {
            return Some(addr);
        }
        lookup(self.reverse(addr)?, addr.is_ipv6()).filter(|a| !Self::in_pool(*a))
    }

    /// Replace a one-question DNS message with a response, ignoring additional OPT data.
    /// `size` excludes writable tail space. Malformed questions are discarded.
    pub fn answer(&mut self, buf: &mut [u8], size: usize) -> Option<usize> {
        let query = buf.get(..size)?;
        let flags = word(query, 2)?;
        if flags & 0xf800 != 0 || word(query, 4)? != 1 {
            return None;
        }
        let mut wire = [0u8; 255];
        let (len, end) = decode_name(query, 12, &mut wire)?;
        let ty = word(query, end)?;
        let class = word(query, end.checked_add(2)?)?;
        let mut text = [0u8; 255];
        let name_len = write_name(wire.get(..len)?, &mut text)?;
        let name = std::str::from_utf8(text.get(..name_len)?).ok()?;
        let qend = len.checked_add(16)?;
        let rlen = match (class, ty) {
            (1, 1) => 4,
            (1, 28) if self.allow_v6 => 16,
            _ => 0,
        };
        let total = if rlen == 0 {
            qend
        } else {
            qend.checked_add(12)?.checked_add(rlen)?
        };
        if buf.len() < total {
            return None;
        }
        if let Some(tx) = &self.notify {
            if class == 1 && matches!(ty, 1 | 28) && !name.is_empty() {
                let _ = tx.try_send(Query {
                    text,
                    len: name.len(),
                    v6: ty == 28,
                });
            }
        }
        buf[2..4].copy_from_slice(&(0x8080 | flags & 0x0100).to_be_bytes());
        buf[6..12].fill(0);
        buf[12..12 + len].copy_from_slice(&wire[..len]);
        buf[12 + len..14 + len].copy_from_slice(&ty.to_be_bytes());
        buf[14 + len..qend].copy_from_slice(&class.to_be_bytes());
        if rlen == 0 || name.is_empty() {
            return Some(qend);
        }
        let table = if ty == 1 { &mut self.v4 } else { &mut self.v6 };
        let Some(idx) = table.assign(name) else {
            buf[3] |= 2;
            return Some(qend);
        };
        buf[7] = 1;
        let rr = &mut buf[qend..total];
        rr[..12].copy_from_slice(&[0xc0, 12, 0, ty as u8, 0, 1, 0, 0, 0, 60, 0, rlen as u8]);
        if ty == 1 {
            rr[12..]
                .copy_from_slice(&Ipv4Addr::from((V4 + 10).checked_add(u32::from(idx))?).octets());
        } else {
            rr[12..]
                .copy_from_slice(&Ipv6Addr::from((V6 + 16).checked_add(u128::from(idx))?).octets());
        }
        Some(total)
    }
}

fn write_name(wire: &[u8], text: &mut [u8; 255]) -> Option<usize> {
    let mut i = 0usize;
    while let Some(&n) = wire.get(i) {
        if n == 0 {
            let name = text.get_mut(..i.saturating_sub(1))?;
            name.make_ascii_lowercase();
            return Some(name.len());
        }
        let end = i.checked_add(usize::from(n))?;
        let next = end.checked_add(1)?;
        text.get_mut(i..end)?
            .copy_from_slice(wire.get(i.checked_add(1)?..next)?);
        *text.get_mut(end)? = b'.';
        i = next;
    }
    None
}

// Expand the QNAME before re-encoding. A pointer might otherwise reference
// additional records that are absent from the answer.
fn decode_name(q: &[u8], mut at: usize, out: &mut [u8; 255]) -> Option<(usize, usize)> {
    let mut end = None;
    let mut len = 0usize;
    let mut jumps = 0;
    loop {
        let b = *q.get(at)?;
        if b & 0xc0 == 0xc0 {
            if jumps >= 16 {
                return None;
            }
            jumps += 1;
            end.get_or_insert(at.checked_add(2)?);
            at = usize::from(word(q, at)? & 0x3fff);
            if at < 12 {
                return None;
            }
            continue;
        }
        if b > 63 {
            return None;
        }
        let n = usize::from(b) + 1;
        let label = q.get(at..at.checked_add(n)?)?;
        if label[1..]
            .iter()
            .any(|c| !c.is_ascii_graphic() || *c == b'.')
        {
            return None;
        }
        out.get_mut(len..len.checked_add(n)?)?
            .copy_from_slice(label);
        len = len.checked_add(n)?;
        at = at.checked_add(n)?;
        if b == 0 {
            return Some((len, end.unwrap_or(at)));
        }
    }
}

pub(crate) struct SnoopCache(Table<IpAddr, Arc<str>>);

impl SnoopCache {
    pub fn new() -> Self {
        Self(Table::new(4096))
    }

    pub fn reverse(&self, addr: IpAddr) -> Option<&Arc<str>> {
        let idx = *self.0.index.get(&addr)?;
        Some(&self.0.touch(idx)?.value)
    }

    // Match only the question or its CNAME chain. Never learn unrelated
    // addresses from the authority and additional sections.
    pub fn observe(&mut self, msg: &[u8]) -> Option<()> {
        if word(msg, 2)? & 0xfa0f != 0x8000 || word(msg, 4)? != 1 {
            return None;
        }
        let mut owner = [0; 255];
        let (mut len, end) = decode_name(msg, 12, &mut owner)?;
        let ty = word(msg, end)?;
        if !matches!(ty, 1 | 28) || word(msg, end.checked_add(2)?)? != 1 {
            return None;
        }
        let mut text = [0; 255];
        let name_len = write_name(owner.get(..len)?, &mut text)?;
        let name = std::str::from_utf8(text.get(..name_len)?).ok()?;
        if name.is_empty() {
            return None;
        }
        let mut shared = None;
        let mut pos = end.checked_add(4)?;
        let mut wire = [0; 255];
        for _ in 0..word(msg, 6)? {
            let (n, hdr) = decode_name(msg, pos, &mut wire)?;
            let kind = word(msg, hdr)?;
            let size = usize::from(word(msg, hdr.checked_add(8)?)?);
            let start = hdr.checked_add(10)?;
            pos = start.checked_add(size)?;
            let data = msg.get(start..pos)?;
            if word(msg, hdr.checked_add(2)?)? != 1
                || !wire.get(..n)?.eq_ignore_ascii_case(owner.get(..len)?)
            {
                continue;
            }
            if kind == 5 {
                let (alias, after) = decode_name(msg, start, &mut owner)?;
                if after != pos {
                    return None;
                }
                len = alias;
                continue;
            }
            if kind != ty {
                continue;
            }
            let addr = match (kind, size) {
                (1, 4) => IpAddr::from(<[u8; 4]>::try_from(data).ok()?),
                (28, 16) => IpAddr::from(<[u8; 16]>::try_from(data).ok()?),
                _ => continue,
            };
            if self.reverse(addr).is_some_and(|old| old.as_ref() == name) {
                continue;
            }
            let domain = shared.get_or_insert_with(|| Arc::<str>::from(name)).clone();
            if let Some(&idx) = self.0.index.get(&addr) {
                self.0.slots.get_mut(usize::from(idx))?.value = domain;
            } else {
                self.0.insert_new(addr, domain)?;
            }
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn assign_and_reverse_refresh_lru_and_disabled_aaaa_is_nodata() {
        let mut dns = FakeDns::with_capacity(3);
        assert_eq!(dns.v4.assign("one"), Some(0));
        assert_eq!(dns.v4.assign("two"), Some(1));
        assert_eq!(dns.v4.assign("three"), Some(2));
        assert_eq!(dns.v4.assign("two"), Some(1));
        let ip = IpAddr::from([198, 18, 0, 10]);
        assert_eq!(dns.reverse(ip), Some("one"));
        assert_eq!(dns.v4.assign("four"), Some(2));
        assert_eq!(dns.v4.assign("three"), Some(1));
        assert_eq!(dns.reverse(ip), Some("one"));
        dns.allow_v6 = false;
        let mut q = *b"\x12\x34\x01\0\0\x01\0\0\0\0\0\0\x01a\0\0\x1c\0\x01";
        let n = q.len();
        assert_eq!(dns.answer(&mut q, n), Some(n));
        assert_eq!(word(&q, 2), Some(0x8180));
        assert_eq!(word(&q, 6), Some(0));
        assert!(dns.v6.slots.is_empty());
    }

    #[test]
    fn snoop_compressed_alias_and_truncated_aaaa() {
        let mut cache = SnoopCache::new();
        let mut msg = b"\0\x01\x81\x80\0\x01\0\x02\0\0\0\0\x01A\0\0\x1c\0\x01".to_vec();
        msg.extend_from_slice(b"\xc0\x0c\0\x05\0\x01\0\0\0\x3c\0\x03\x01b\0");
        msg.extend_from_slice(b"\xc0\x1f\0\x1c\0\x01\0\0\0\x3c\0\x10");
        msg.extend_from_slice(&Ipv6Addr::LOCALHOST.octets());
        for n in 0..msg.len() {
            assert_eq!(cache.observe(&msg[..n]), None);
        }
        assert_eq!(cache.observe(&msg), Some(()));
        assert_eq!(
            cache.reverse(Ipv6Addr::LOCALHOST.into()).map(AsRef::as_ref),
            Some("a")
        );
        msg[13] = 12;
        msg[12] = 0xc0;
        assert_eq!(cache.observe(&msg), None);
    }
}
