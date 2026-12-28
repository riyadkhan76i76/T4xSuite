//! Borrowed wire frames. Unknown extensions and flag bits survive a round trip.
use crate::H2Error::{self, FrameSizeError, ProtocolError};

pub const PREFACE: &[u8; 24] = b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";
pub const MAX_ID: u32 = 0x7fff_ffff;
pub const DEFAULT_MAX_FRAME: usize = 16384;
pub const MAX_FRAME: usize = 0xff_ffff;
pub const END_STREAM: u8 = 1;
pub const ACK: u8 = 1;
pub const END_HEADERS: u8 = 4;
pub const PADDED: u8 = 8;
pub const PRIORITY_FLAG: u8 = 32;
pub const DATA: u8 = 0;
pub const HEADERS: u8 = 1;
pub const PRIORITY: u8 = 2;
pub const RST_STREAM: u8 = 3;
pub const SETTINGS: u8 = 4;
pub const PUSH_PROMISE: u8 = 5;
pub const PING: u8 = 6;
pub const GOAWAY: u8 = 7;
pub const WINDOW_UPDATE: u8 = 8;
pub const CONTINUATION: u8 = 9;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Frame<'a> {
    pub kind: u8,
    pub flags: u8,
    pub stream_id: u32,
    pub payload: &'a [u8],
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Priority {
    pub exclusive: bool,
    pub dependency: u32,
    pub weight: u16,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Body<'a> {
    Data(&'a [u8]),
    Headers {
        priority: Option<Priority>,
        fragment: &'a [u8],
    },
    Priority(Priority),
    Reset(u32),
    Settings(&'a [u8]),
    PushPromise {
        promised_id: u32,
        fragment: &'a [u8],
    },
    Ping(&'a [u8; 8]),
    Goaway {
        last_stream_id: u32,
        error_code: u32,
        debug: &'a [u8],
    },
    WindowUpdate(u32),
    Continuation(&'a [u8]),
    Unknown,
}

fn word(data: &[u8]) -> Result<u32, H2Error> {
    Ok(u32::from_be_bytes(
        data.try_into().map_err(|_| FrameSizeError)?,
    ))
}

fn parse_priority(data: &[u8]) -> Result<Priority, H2Error> {
    let (&weight, dep) = data.split_last().ok_or(FrameSizeError)?;
    let d = word(dep)?;
    Ok(Priority {
        exclusive: d > MAX_ID,
        dependency: d & MAX_ID,
        weight: u16::from(weight).saturating_add(1),
    })
}

pub(crate) fn length(header: &[u8], limit: usize) -> Result<usize, H2Error> {
    let &[a, b, c, ..] = header else {
        return Err(FrameSizeError);
    };
    let n = u32::from_be_bytes([0, a, b, c]) as usize;
    if n > limit {
        return Err(FrameSizeError);
    }
    Ok(n)
}

impl<'a> Frame<'a> {
    /// Returns the first complete frame and the number of bytes it occupies.
    pub fn parse(input: &'a [u8], limit: usize) -> Result<Option<(Self, usize)>, H2Error> {
        let Some((head, rest)) = input.split_at_checked(9) else {
            return Ok(None);
        };
        let n = length(head, limit)?;
        let Some(payload) = rest.get(..n) else {
            return Ok(None);
        };
        let frame = Self {
            kind: head[3],
            flags: head[4],
            stream_id: word(&head[5..])? & MAX_ID,
            payload,
        };
        Ok(Some((frame, n.saturating_add(9))))
    }

    /// Decode frame-specific syntax independently of the connection state.
    pub fn body(&self) -> Result<Body<'a>, H2Error> {
        match self.kind {
            DATA | HEADERS | PRIORITY | RST_STREAM | PUSH_PROMISE | CONTINUATION
                if self.stream_id == 0 =>
            {
                return Err(ProtocolError);
            }
            SETTINGS | PING | GOAWAY if self.stream_id != 0 => return Err(ProtocolError),
            _ => (),
        }
        let mut data = self.payload;
        if self.flags & PADDED != 0 && matches!(self.kind, DATA | HEADERS | PUSH_PROMISE) {
            let (&pad, rest) = data.split_first().ok_or(ProtocolError)?;
            let n = rest.len().checked_sub(pad as usize).ok_or(ProtocolError)?;
            data = &rest[..n];
        }
        Ok(match self.kind {
            DATA => Body::Data(data),
            HEADERS => {
                let priority = if self.flags & PRIORITY_FLAG != 0 {
                    let (p, rest) = data.split_at_checked(5).ok_or(FrameSizeError)?;
                    data = rest;
                    Some(parse_priority(p)?)
                } else {
                    None
                };
                Body::Headers {
                    priority,
                    fragment: data,
                }
            }
            PRIORITY => Body::Priority(parse_priority(data)?),
            RST_STREAM => Body::Reset(word(data)?),
            SETTINGS => {
                if !data.len().is_multiple_of(6) || (self.flags & ACK != 0 && !data.is_empty()) {
                    return Err(FrameSizeError);
                }
                Body::Settings(data)
            }
            PUSH_PROMISE => {
                let (p, fragment) = data.split_at_checked(4).ok_or(FrameSizeError)?;
                let promised_id = word(p)? & MAX_ID;
                if promised_id == 0 {
                    return Err(ProtocolError);
                }
                Body::PushPromise {
                    promised_id,
                    fragment,
                }
            }
            PING => Body::Ping(data.try_into().map_err(|_| FrameSizeError)?),
            GOAWAY => {
                let (p, debug) = data.split_at_checked(8).ok_or(FrameSizeError)?;
                Body::Goaway {
                    last_stream_id: word(&p[..4])? & MAX_ID,
                    error_code: word(&p[4..])?,
                    debug,
                }
            }
            WINDOW_UPDATE => Body::WindowUpdate(word(data)? & MAX_ID),
            CONTINUATION => Body::Continuation(data),
            _ => Body::Unknown,
        })
    }

    /// Serialize the frame envelope, including the original flags and padding.
    pub fn write_to(&self, dst: &mut Vec<u8>) -> Result<(), H2Error> {
        if self.payload.len() > MAX_FRAME {
            return Err(FrameSizeError);
        }
        if self.stream_id > MAX_ID {
            return Err(ProtocolError);
        }
        write(dst, self.kind, self.flags, self.stream_id, self.payload);
        Ok(())
    }
}

pub(crate) fn write_header(dst: &mut Vec<u8>, kind: u8, flags: u8, id: u32, len: usize) {
    dst.extend_from_slice(&(len as u32).to_be_bytes()[1..]);
    dst.extend_from_slice(&[kind, flags]);
    dst.extend_from_slice(&id.to_be_bytes());
}

pub(crate) fn write(dst: &mut Vec<u8>, kind: u8, flags: u8, id: u32, payload: &[u8]) {
    write_header(dst, kind, flags, id, payload.len());
    dst.extend_from_slice(payload);
}
