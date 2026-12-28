use crate::{Direction, WsConfig, WsError};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum Opcode {
    Continuation = 0x0,
    Text = 0x1,
    Binary = 0x2,
    Close = 0x8,
    Ping = 0x9,
    Pong = 0xa,
}

impl TryFrom<u8> for Opcode {
    type Error = WsError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0 => Ok(Self::Continuation),
            1 => Ok(Self::Text),
            2 => Ok(Self::Binary),
            8 => Ok(Self::Close),
            9 => Ok(Self::Ping),
            10 => Ok(Self::Pong),
            _ => Err(WsError::ProtocolViolation),
        }
    }
}

impl Opcode {
    pub(crate) fn is_control(self) -> bool {
        matches!(self, Self::Close | Self::Ping | Self::Pong)
    }

    fn check_flags(self, fin: bool, rsv1: bool, len: usize) -> Result<(), WsError> {
        if (self.is_control() && (!fin || len > 125))
            || (rsv1 && !matches!(self, Self::Text | Self::Binary))
            || (self == Self::Close && len == 1)
        {
            return Err(WsError::ProtocolViolation);
        }
        Ok(())
    }

    fn check_payload(self, fin: bool, rsv1: bool, payload: &[u8]) -> Result<(), WsError> {
        let text = match (self, payload) {
            (Self::Text, _) if fin && !rsv1 => payload,
            (Self::Close, [hi, lo, reason @ ..]) => match u16::from_be_bytes([*hi, *lo]) {
                1000..=1003 | 1007..=1014 | 3000..=4999 => reason,
                _ => return Err(WsError::ProtocolViolation),
            },
            _ => return Ok(()),
        };
        std::str::from_utf8(text).map_err(|_| WsError::InvalidUtf8)?;
        Ok(())
    }
}

/// One wire frame. The payload has been unmasked, with extension data intact.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Frame<'a> {
    pub direction: Direction,
    pub fin: bool,
    pub rsv1: bool,
    pub opcode: Opcode,
    pub masked: bool,
    pub payload: &'a [u8],
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CloseInfo<'a> {
    pub code: Option<u16>,
    pub reason: &'a str,
}

impl<'a> Frame<'a> {
    /// Parse a close payload, preserving custom codes seen in debugging mode.
    pub fn close_info(&self) -> Option<Result<CloseInfo<'a>, WsError>> {
        if self.opcode != Opcode::Close {
            return None;
        }
        Some(match self.payload {
            [] => Ok(CloseInfo {
                code: None,
                reason: "",
            }),
            [hi, lo, reason @ ..] => std::str::from_utf8(reason)
                .map(|reason| CloseInfo {
                    code: Some(u16::from_be_bytes([*hi, *lo])),
                    reason,
                })
                .map_err(|_| WsError::InvalidUtf8),
            [_] => Err(WsError::ProtocolViolation),
        })
    }
}

#[derive(Clone, Copy)]
pub(crate) struct Header {
    pub fin: bool,
    pub rsv1: bool,
    pub opcode: Opcode,
    pub masked: bool,
    pub payload_len: usize,
    pub header_len: usize,
    pub wire_len: usize,
}

impl Header {
    // Decode the length before waiting for the mask or body so limits apply early.
    pub fn parse(
        input: &[u8],
        direction: Direction,
        cfg: &WsConfig,
    ) -> Result<Option<Self>, WsError> {
        let [first, second, rest @ ..] = input else {
            return Ok(None);
        };
        let fin = first & 0x80 != 0;
        let rsv1 = first & 0x40 != 0;
        let masked = second & 0x80 != 0;
        if first & 0x30 != 0
            || (rsv1 && !cfg.allow_rsv1)
            || masked != (direction == Direction::ClientToServer)
        {
            return Err(WsError::ProtocolViolation);
        }
        let opcode = Opcode::try_from(first & 0x0f)?;
        let marker = second & 0x7f;
        opcode.check_flags(fin, rsv1, usize::from(marker))?;
        let (payload_len, prefix_len) = match marker {
            126 => {
                let Some(bytes) = rest.first_chunk::<2>() else {
                    return Ok(None);
                };
                let len = u16::from_be_bytes(*bytes);
                if len < 126 {
                    return Err(WsError::ProtocolViolation);
                }
                (usize::from(len), 4usize)
            }
            127 => {
                let Some(bytes) = rest.first_chunk::<8>() else {
                    return Ok(None);
                };
                let len = u64::from_be_bytes(*bytes);
                if len <= u64::from(u16::MAX) || len >> 63 != 0 {
                    return Err(WsError::ProtocolViolation);
                }
                (
                    usize::try_from(len).map_err(|_| WsError::PayloadTooLarge)?,
                    10,
                )
            }
            len => (usize::from(len), 2),
        };
        if payload_len > cfg.max_frame_bytes {
            return Err(WsError::PayloadTooLarge);
        }
        let header_len = prefix_len
            .checked_add(if masked { 4 } else { 0 })
            .ok_or(WsError::PayloadTooLarge)?;
        let wire_len = header_len
            .checked_add(payload_len)
            .ok_or(WsError::PayloadTooLarge)?;
        Ok(Some(Self {
            fin,
            rsv1,
            opcode,
            masked,
            payload_len,
            header_len,
            wire_len,
        }))
    }

    pub fn decode(self, wire: &mut [u8], strict_validation: bool) -> Result<&[u8], WsError> {
        let (header, payload) = wire
            .split_at_mut_checked(self.header_len)
            .ok_or(WsError::ProtocolViolation)?;
        if self.masked {
            let key = header.last_chunk::<4>().ok_or(WsError::ProtocolViolation)?;
            xor_mask(payload, *key);
        }
        if strict_validation {
            self.opcode.check_payload(self.fin, self.rsv1, payload)?;
        }
        Ok(payload)
    }
}

fn xor_mask(bytes: &mut [u8], key: [u8; 4]) {
    // Peel at most seven bytes and rotate the key to the aligned body's phase.
    let offset = bytes.as_ptr().align_offset(8).min(bytes.len());
    let Some((prefix, body)) = bytes.split_at_mut_checked(offset) else {
        return;
    };
    for (byte, k) in prefix.iter_mut().zip(key.into_iter().cycle()) {
        *byte ^= k;
    }
    let [a, b, c, d] = key;
    let pattern = match offset % 4 {
        0 => [a, b, c, d, a, b, c, d],
        1 => [b, c, d, a, b, c, d, a],
        2 => [c, d, a, b, c, d, a, b],
        _ => [d, a, b, c, d, a, b, c],
    };
    let mask = u64::from_ne_bytes(pattern);
    let (words, tail) = body.as_chunks_mut::<8>();
    for word in words {
        *word = (u64::from_ne_bytes(*word) ^ mask).to_ne_bytes();
    }
    for (byte, k) in tail.iter_mut().zip(pattern) {
        *byte ^= k;
    }
}

/// Append a client frame to `out`. Supply a fresh, unpredictable key from the
/// host's cryptographic random source for each frame (RFC 6455 section 5.3).
pub fn encode_client_frame(
    opcode: Opcode,
    fin: bool,
    rsv1: bool,
    payload: &[u8],
    key: [u8; 4],
    out: &mut Vec<u8>,
) -> Result<(), WsError> {
    encode(opcode, fin, rsv1, payload, Some(key), out)
}

/// Append an unmasked server frame to `out`. Clear the vector between writes to
/// reuse its storage. For fragmented text, the caller validates the full message.
pub fn encode_server_frame(
    opcode: Opcode,
    fin: bool,
    rsv1: bool,
    payload: &[u8],
    out: &mut Vec<u8>,
) -> Result<(), WsError> {
    encode(opcode, fin, rsv1, payload, None, out)
}

fn encode(
    opcode: Opcode,
    fin: bool,
    rsv1: bool,
    payload: &[u8],
    key: Option<[u8; 4]>,
    out: &mut Vec<u8>,
) -> Result<(), WsError> {
    opcode.check_payload(fin, rsv1, payload)?;
    encode_raw_frame(opcode, fin, rsv1, payload, key, out)
}

/// Append a close frame. A reason requires a status code and may occupy at most
/// 123 UTF-8 bytes. Supply a fresh masking key for client frames.
pub fn encode_close_frame(
    code: Option<u16>,
    reason: &str,
    key: Option<[u8; 4]>,
    out: &mut Vec<u8>,
) -> Result<(), WsError> {
    let Some(code) = code else {
        if !reason.is_empty() {
            return Err(WsError::ProtocolViolation);
        }
        return encode(Opcode::Close, true, false, &[], key, out);
    };
    let len = reason
        .len()
        .checked_add(2)
        .ok_or(WsError::PayloadTooLarge)?;
    let mut storage = [0; 125];
    let payload = storage.get_mut(..len).ok_or(WsError::ProtocolViolation)?;
    let [hi, lo, text @ ..] = payload else {
        return Err(WsError::ProtocolViolation);
    };
    [*hi, *lo] = code.to_be_bytes();
    text.copy_from_slice(reason.as_bytes());
    encode(Opcode::Close, true, false, payload, key, out)
}

/// Append a complete message and return the number of frames emitted. For a
/// client, `next_key` must supply a fresh unpredictable key for each frame.
/// For a server, use `|| None`. Empty messages still produce one final frame.
pub fn encode_fragmented_message(
    opcode: Opcode,
    rsv1: bool,
    payload: &[u8],
    max_fragment_bytes: usize,
    mut next_key: impl FnMut() -> Option<[u8; 4]>,
    out: &mut Vec<u8>,
) -> Result<usize, WsError> {
    if !matches!(opcode, Opcode::Text | Opcode::Binary) || max_fragment_bytes == 0 {
        return Err(WsError::ProtocolViolation);
    }
    opcode.check_payload(true, rsv1, payload)?;
    let start = out.len();
    let mut count = 0usize;
    let mut remaining = payload;
    loop {
        let (chunk, rest) = remaining
            .split_at_checked(remaining.len().min(max_fragment_bytes))
            .ok_or(WsError::ProtocolViolation)?;
        let kind = if count == 0 {
            opcode
        } else {
            Opcode::Continuation
        };
        if let Err(error) = encode_raw_frame(
            kind,
            rest.is_empty(),
            count == 0 && rsv1,
            chunk,
            next_key(),
            out,
        ) {
            out.truncate(start);
            return Err(error);
        }
        count = count.saturating_add(1);
        if rest.is_empty() {
            return Ok(count);
        }
        remaining = rest;
    }
}

/// Append a structurally valid frame without checking UTF-8 or close codes.
/// For debugging only. `Some(key)` masks the payload for client transmission.
pub fn encode_raw_frame(
    opcode: Opcode,
    fin: bool,
    rsv1: bool,
    payload: &[u8],
    key: Option<[u8; 4]>,
    out: &mut Vec<u8>,
) -> Result<(), WsError> {
    opcode.check_flags(fin, rsv1, payload.len())?;
    let len = i64::try_from(payload.len()).map_err(|_| WsError::PayloadTooLarge)?;
    let extra = payload
        .len()
        .checked_add(14)
        .ok_or(WsError::PayloadTooLarge)?;
    out.try_reserve(extra)
        .map_err(|_| WsError::AllocationFailed)?;
    let first = (u8::from(fin) << 7) | (u8::from(rsv1) << 6) | opcode as u8;
    let mask = u8::from(key.is_some()) << 7;
    out.push(first);
    match len {
        0..=125 => out.push(mask | u8::try_from(len).map_err(|_| WsError::PayloadTooLarge)?),
        126..=65535 => {
            out.push(mask | 126);
            out.extend_from_slice(
                &u16::try_from(len)
                    .map_err(|_| WsError::PayloadTooLarge)?
                    .to_be_bytes(),
            );
        }
        _ => {
            out.push(mask | 127);
            out.extend_from_slice(&len.to_be_bytes());
        }
    }
    if let Some(key) = key {
        out.extend_from_slice(&key);
        let start = out.len();
        out.extend_from_slice(payload);
        xor_mask(out.get_mut(start..).ok_or(WsError::ProtocolViolation)?, key);
    } else {
        out.extend_from_slice(payload);
    }
    Ok(())
}
