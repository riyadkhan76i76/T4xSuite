//! Connection-scoped HPACK contexts. Discard the decoder on any decode error.
mod huffman;
use crate::H2Error::{self, CompressionError, HeaderListTooLarge};
pub use huffman::{huffman_decode, huffman_encode};
use std::collections::VecDeque;

pub const DEFAULT_TABLE_SIZE: usize = 4096;
pub const MAX_TABLE_SIZE: usize = 16384;
pub const STATIC_TABLE: [(&str, &str); 61] = [
    (":authority", ""),
    (":method", "GET"),
    (":method", "POST"),
    (":path", "/"),
    (":path", "/index.html"),
    (":scheme", "http"),
    (":scheme", "https"),
    (":status", "200"),
    (":status", "204"),
    (":status", "206"),
    (":status", "304"),
    (":status", "400"),
    (":status", "404"),
    (":status", "500"),
    ("accept-charset", ""),
    ("accept-encoding", "gzip, deflate"),
    ("accept-language", ""),
    ("accept-ranges", ""),
    ("accept", ""),
    ("access-control-allow-origin", ""),
    ("age", ""),
    ("allow", ""),
    ("authorization", ""),
    ("cache-control", ""),
    ("content-disposition", ""),
    ("content-encoding", ""),
    ("content-language", ""),
    ("content-length", ""),
    ("content-location", ""),
    ("content-range", ""),
    ("content-type", ""),
    ("cookie", ""),
    ("date", ""),
    ("etag", ""),
    ("expect", ""),
    ("expires", ""),
    ("from", ""),
    ("host", ""),
    ("if-match", ""),
    ("if-modified-since", ""),
    ("if-none-match", ""),
    ("if-range", ""),
    ("if-unmodified-since", ""),
    ("last-modified", ""),
    ("link", ""),
    ("location", ""),
    ("max-forwards", ""),
    ("proxy-authenticate", ""),
    ("proxy-authorization", ""),
    ("range", ""),
    ("referer", ""),
    ("refresh", ""),
    ("retry-after", ""),
    ("server", ""),
    ("set-cookie", ""),
    ("strict-transport-security", ""),
    ("transfer-encoding", ""),
    ("user-agent", ""),
    ("vary", ""),
    ("via", ""),
    ("www-authenticate", ""),
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Indexing {
    Incremental,
    Without,
    Never,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Header {
    pub name: Vec<u8>,
    pub value: Vec<u8>,
    pub indexing: Indexing,
}
pub type Headers = Vec<Header>;

impl Header {
    pub fn new(name: impl AsRef<[u8]>, value: impl AsRef<[u8]>) -> Self {
        let name = name.as_ref();
        let indexing = match name {
            b"authorization" | b"proxy-authorization" | b"cookie" | b"set-cookie" => {
                Indexing::Never
            }
            _ => Indexing::Incremental,
        };
        Self {
            name: name.to_vec(),
            value: value.as_ref().to_vec(),
            indexing,
        }
    }

    pub fn with_indexing(mut self, indexing: Indexing) -> Self {
        self.indexing = indexing;
        self
    }
    pub(crate) fn size(&self) -> usize {
        self.name
            .len()
            .saturating_add(self.value.len())
            .saturating_add(32)
    }
}

struct Table {
    entries: VecDeque<Header>,
    used: usize,
    capacity: usize,
}
impl Table {
    fn new(capacity: usize) -> Result<Self, H2Error> {
        if capacity > MAX_TABLE_SIZE {
            return Err(H2Error::InvalidConfig);
        }
        Ok(Self {
            entries: VecDeque::new(),
            used: 0,
            capacity,
        })
    }
    fn evict(&mut self, target: usize) {
        while self.used > target {
            let Some(old) = self.entries.pop_back() else {
                break;
            };
            self.used -= old.size();
        }
    }
    fn resize(&mut self, size: usize) {
        self.capacity = size;
        self.evict(size);
    }
    fn insert(&mut self, h: &Header) {
        let size = h.size();
        self.evict(self.capacity.saturating_sub(size));
        if size <= self.capacity {
            self.used += size;
            self.entries.push_front(h.clone());
        }
    }
    fn get(&self, index: usize) -> Result<(&[u8], &[u8]), H2Error> {
        let i = index.checked_sub(1).ok_or(CompressionError)?;
        if let Some((n, v)) = STATIC_TABLE.get(i) {
            return Ok((n.as_bytes(), v.as_bytes()));
        }
        let h = self
            .entries
            .get(i - STATIC_TABLE.len())
            .ok_or(CompressionError)?;
        Ok((&h.name, &h.value))
    }
    fn find(&self, h: &Header) -> (usize, bool) {
        let fields = STATIC_TABLE
            .iter()
            .map(|(n, v)| (n.as_bytes(), v.as_bytes()))
            .chain(
                self.entries
                    .iter()
                    .map(|x| (x.name.as_slice(), x.value.as_slice())),
            );
        let mut name = 0;
        for (i, (n, v)) in fields.enumerate() {
            if n == h.name {
                if h.indexing != Indexing::Incremental {
                    return (i + 1, false);
                }
                if v == h.value {
                    return (i + 1, true);
                }
                if name == 0 {
                    name = i + 1;
                }
            }
        }
        (name, false)
    }
}

fn byte(src: &mut &[u8]) -> Result<u8, H2Error> {
    let (&b, rest) = src.split_first().ok_or(CompressionError)?;
    *src = rest;
    Ok(b)
}
fn integer(src: &mut &[u8], bits: u8) -> Result<usize, H2Error> {
    let mask = (1u8 << bits) - 1;
    let mut n = usize::from(byte(src)? & mask);
    if n < mask as usize {
        return Ok(n);
    }
    for shift in (0..usize::BITS).step_by(7) {
        let b = byte(src)?;
        let part = usize::from(b & 127);
        if part > (usize::MAX - n) >> shift {
            return Err(CompressionError);
        }
        n += part << shift;
        if b < 128 {
            return Ok(n);
        }
    }
    Err(CompressionError)
}
fn string(src: &mut &[u8], limit: usize) -> Result<Vec<u8>, H2Error> {
    let coded = src.first().ok_or(CompressionError)? & 128 != 0;
    let len = integer(src, 7)?;
    let (data, rest) = src.split_at_checked(len).ok_or(CompressionError)?;
    *src = rest;
    if coded {
        huffman::decode_limited(data, limit)
    } else if len > limit {
        Err(HeaderListTooLarge)
    } else {
        Ok(data.to_vec())
    }
}

pub struct Decoder {
    table: Table,
    allowed: usize,
    required_min: Option<usize>,
    max_header_list_size: usize,
}
impl Decoder {
    pub fn new(table_size: usize, max_header_list_size: usize) -> Result<Self, H2Error> {
        Ok(Self {
            table: Table::new(table_size)?,
            allowed: table_size,
            required_min: None,
            max_header_list_size,
        })
    }
    /// Apply a local SETTINGS limit once acknowledged by the peer.
    pub fn set_max_table_size(&mut self, limit: usize) -> Result<(), H2Error> {
        if limit > MAX_TABLE_SIZE {
            return Err(H2Error::InvalidConfig);
        }
        if limit < self.table.capacity {
            self.required_min = Some(self.required_min.unwrap_or(limit).min(limit));
        }
        self.allowed = limit;
        Ok(())
    }
    pub fn table_bytes(&self) -> usize {
        self.table.used
    }
    pub fn decode(&mut self, mut src: &[u8]) -> Result<Headers, H2Error> {
        let mut fields = Vec::new();
        let mut budget = self.max_header_list_size;
        let mut first = None;
        while src.first().is_some_and(|b| b & 0xe0 == 0x20) {
            let size = integer(&mut src, 5)?;
            if size > self.allowed
                || self.required_min.is_some_and(|min| size > min)
                || first.is_some_and(|min| size < min)
            {
                return Err(CompressionError);
            }
            self.required_min = None;
            self.table.resize(size);
            if first.is_some() {
                break;
            }
            first = Some(size);
        }
        if self.required_min.is_some() {
            return Err(CompressionError);
        }
        while let Some(&b) = src.first() {
            if b & 0xe0 == 0x20 {
                return Err(CompressionError);
            }
            budget = budget.checked_sub(32).ok_or(HeaderListTooLarge)?;
            let h = if b & 128 != 0 {
                let (name, value) = self.table.get(integer(&mut src, 7)?)?;
                budget = budget
                    .checked_sub(name.len() + value.len())
                    .ok_or(HeaderListTooLarge)?;
                Header::new(name, value)
            } else {
                let (bits, indexing) = if b & 64 != 0 {
                    (6, Indexing::Incremental)
                } else if b & 16 != 0 {
                    (4, Indexing::Never)
                } else {
                    (4, Indexing::Without)
                };
                let index = integer(&mut src, bits)?;
                let name = if index == 0 {
                    string(&mut src, budget)?
                } else {
                    let name = self.table.get(index)?.0;
                    if name.len() > budget {
                        return Err(HeaderListTooLarge);
                    }
                    name.to_vec()
                };
                budget -= name.len();
                let value = string(&mut src, budget)?;
                budget -= value.len();
                let h = Header {
                    name,
                    value,
                    indexing,
                };
                if indexing == Indexing::Incremental {
                    self.table.insert(&h);
                }
                h
            };
            fields.push(h);
        }
        Ok(fields)
    }
}

fn put_integer(dst: &mut Vec<u8>, prefix: u8, bits: u8, mut value: usize) {
    let mask = (1u8 << bits) - 1;
    if value < mask as usize {
        dst.push(prefix | value as u8);
        return;
    }
    dst.push(prefix | mask);
    value -= mask as usize;
    while value >= 128 {
        dst.push(value as u8 | 128);
        value >>= 7;
    }
    dst.push(value as u8);
}
fn put_string(dst: &mut Vec<u8>, data: &[u8], huffman: bool) {
    if huffman {
        let coded = huffman_encode(data);
        if coded.len() <= data.len() {
            put_integer(dst, 128, 7, coded.len());
            dst.extend_from_slice(&coded);
            return;
        }
    }
    put_integer(dst, 0, 7, data.len());
    dst.extend_from_slice(data);
}

pub struct Encoder {
    table: Table,
    pending_min: Option<usize>,
    huffman: bool,
}
impl Encoder {
    pub fn new(table_size: usize, huffman: bool) -> Result<Self, H2Error> {
        Ok(Self {
            table: Table::new(table_size)?,
            pending_min: None,
            huffman,
        })
    }
    /// Choose a capacity within the peer's limit and our hard memory ceiling.
    pub fn set_max_table_size(&mut self, limit: usize) {
        let size = limit.min(MAX_TABLE_SIZE);
        if self.table.capacity != size {
            self.pending_min = Some(self.pending_min.unwrap_or(size).min(size));
            self.table.resize(size);
        }
    }
    pub fn table_bytes(&self) -> usize {
        self.table.used
    }
    pub fn encode(&mut self, fields: &[Header]) -> Vec<u8> {
        let mut dst = Vec::new();
        if let Some(min) = self.pending_min.take() {
            put_integer(&mut dst, 32, 5, min);
            if min != self.table.capacity {
                put_integer(&mut dst, 32, 5, self.table.capacity);
            }
        }
        for h in fields {
            let (index, exact) = self.table.find(h);
            if exact {
                put_integer(&mut dst, 128, 7, index);
                continue;
            }
            let (prefix, bits) = match h.indexing {
                Indexing::Incremental => (64, 6),
                Indexing::Without => (0, 4),
                Indexing::Never => (16, 4),
            };
            put_integer(&mut dst, prefix, bits, index);
            if index == 0 {
                put_string(&mut dst, &h.name, self.huffman);
            }
            put_string(&mut dst, &h.value, self.huffman);
            if h.indexing == Indexing::Incremental {
                self.table.insert(h);
            }
        }
        dst
    }
}
