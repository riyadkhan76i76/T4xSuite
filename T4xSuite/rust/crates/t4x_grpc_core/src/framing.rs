//! Incremental framing for native gRPC and both gRPC-Web transports.

pub use crate::base64::{GrpcWebTextEncoder, encode_grpc_web_text};
use crate::{GrpcError, GrpcMode, base64};
use std::{borrow::Cow, collections::VecDeque};

pub const DEFAULT_MAX_MESSAGE_BYTES: usize = 16 * 1024 * 1024;
pub const DEFAULT_MAX_QUEUED_FRAMES: usize = 4096;
pub type Trailers = Vec<(String, String)>;

/// Per-stream counters. Frames count once on successful delivery or enqueue.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct GrpcStats {
    pub frames_decoded: u64,
    pub messages_decoded: u64,
    /// Includes compressed trailer blocks.
    pub trailers_decoded: u64,
    /// Includes both messages and trailer blocks with the compression bit set.
    pub compressed_frames: u64,
    /// Transport bytes supplied to the decoder, including Web text encoding.
    pub wire_bytes: u64,
}

impl GrpcStats {
    fn record_frame(&mut self, flags: u8) {
        self.frames_decoded = self.frames_decoded.saturating_add(1);
        if flags & 0x80 != 0 {
            self.trailers_decoded = self.trailers_decoded.saturating_add(1);
        } else {
            self.messages_decoded = self.messages_decoded.saturating_add(1);
        }
        if flags & 1 != 0 {
            self.compressed_frames = self.compressed_frames.saturating_add(1);
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GrpcFrame<P = Vec<u8>> {
    Message { compressed: bool, payload: P },
    Trailers { headers: Trailers },
    CompressedTrailers { payload: P },
}

impl GrpcFrame<Cow<'_, [u8]>> {
    /// Move reassembled payloads directly into the queue. Only borrowed data
    /// needs copying to outlive the caller's input buffer.
    pub fn into_owned(self) -> Result<GrpcFrame, GrpcError> {
        fn own(data: Cow<'_, [u8]>) -> Result<Vec<u8>, GrpcError> {
            match data {
                Cow::Owned(bytes) => Ok(bytes),
                Cow::Borrowed(bytes) => {
                    let mut owned = Vec::new();
                    owned.try_reserve_exact(bytes.len())?;
                    owned.extend_from_slice(bytes);
                    Ok(owned)
                }
            }
        }
        Ok(match self {
            Self::Message {
                compressed,
                payload,
            } => GrpcFrame::Message {
                compressed,
                payload: own(payload)?,
            },
            Self::CompressedTrailers { payload } => GrpcFrame::CompressedTrailers {
                payload: own(payload)?,
            },
            Self::Trailers { headers } => GrpcFrame::Trailers { headers },
        })
    }
}

/// Feed bounded transport chunks and drain `next_frame` after each feed. The
/// byte limit applies to each transmitted payload, including Web trailers.
/// Framing errors are terminal and follow any previously completed frames.
#[derive(Debug)]
pub struct GrpcFrameDecoder {
    parser: Parser,
    ready: VecDeque<GrpcFrame>,
}

impl Default for GrpcFrameDecoder {
    fn default() -> Self {
        Self::new(false, DEFAULT_MAX_MESSAGE_BYTES)
    }
}

impl GrpcFrameDecoder {
    pub fn new(is_grpc_web: bool, max_message_bytes: usize) -> Self {
        let mode = if is_grpc_web {
            GrpcMode::GrpcWebProto
        } else {
            GrpcMode::GrpcProto
        };
        Self::from_mode(mode, max_message_bytes)
    }

    pub fn from_mode(mode: GrpcMode, max_message_bytes: usize) -> Self {
        Self {
            parser: Parser {
                binary: BinaryDecoder {
                    web: mode.is_grpc_web(),
                    max: max_message_bytes,
                    ..Default::default()
                },
                text: mode.is_base64_text().then(base64::Decoder::default),
                error: None,
            },
            ready: VecDeque::new(),
        }
    }

    pub fn stats(&self) -> GrpcStats {
        self.parser.binary.stats
    }

    /// Consume the chunk now. `next_frame` reports any error in stream order.
    /// Exceeding `DEFAULT_MAX_QUEUED_FRAMES` reports `GrpcError::AllocationFailed`.
    pub fn feed(&mut self, bytes: &[u8]) {
        let _ = self
            .parser
            .feed(bytes, |frame| enqueue(&mut self.ready, frame));
    }

    pub fn next_frame(&mut self) -> Result<Option<GrpcFrame>, GrpcError> {
        if let Some(frame) = self.ready.pop_front() {
            if self.ready.is_empty() && self.ready.capacity() > 64 {
                self.ready = VecDeque::new();
            }
            return Ok(Some(frame));
        }
        self.parser.check()?;
        Ok(None)
    }

    /// Dispatch directly, bypassing the queue. Contiguous binary payloads
    /// borrow `bytes`. Fragmented payloads transfer the reassembly buffer.
    pub fn feed_with(
        &mut self,
        bytes: &[u8],
        mut emit: impl FnMut(GrpcFrame<Cow<'_, [u8]>>),
    ) -> Result<(), GrpcError> {
        self.parser.feed(bytes, |frame| {
            emit(frame);
            Ok(())
        })
    }

    /// Flush unpadded Web text and check for truncated input at EOF. Drain
    /// `next_frame` afterwards, even when using `feed_with` for Web text.
    pub fn finish(&mut self) -> Result<(), GrpcError> {
        self.parser.finish(|frame| enqueue(&mut self.ready, frame))
    }
}

fn enqueue(
    ready: &mut VecDeque<GrpcFrame>,
    frame: GrpcFrame<Cow<'_, [u8]>>,
) -> Result<(), GrpcError> {
    if ready.len() >= DEFAULT_MAX_QUEUED_FRAMES {
        return Err(GrpcError::AllocationFailed);
    }
    ready.try_reserve(1)?;
    ready.push_back(frame.into_owned()?);
    Ok(())
}

#[derive(Debug)]
struct Parser {
    binary: BinaryDecoder,
    text: Option<base64::Decoder>,
    error: Option<GrpcError>,
}

impl Parser {
    fn check(&self) -> Result<(), GrpcError> {
        self.error.map_or(Ok(()), Err)
    }

    fn feed(
        &mut self,
        bytes: &[u8],
        mut emit: impl FnMut(GrpcFrame<Cow<'_, [u8]>>) -> Result<(), GrpcError>,
    ) -> Result<(), GrpcError> {
        self.check()?;
        let stats = &mut self.binary.stats;
        stats.wire_bytes = stats.wire_bytes.saturating_add(bytes.len() as u64);
        let result = match &mut self.text {
            Some(text) => text.feed(bytes, |chunk| self.binary.feed(chunk, &mut emit)),
            None => self.binary.feed(bytes, &mut emit),
        };
        self.error = result.err();
        result
    }

    fn finish(
        &mut self,
        mut emit: impl FnMut(GrpcFrame<Cow<'_, [u8]>>) -> Result<(), GrpcError>,
    ) -> Result<(), GrpcError> {
        self.check()?;
        if let Some(text) = &mut self.text {
            self.error = text
                .finish(|chunk| self.binary.feed(chunk, &mut emit))
                .err();
        }
        if self.error.is_none() && self.binary.header_len != 0 {
            self.error = Some(GrpcError::UnexpectedEof);
        }
        self.check()
    }
}

#[derive(Debug, Default)]
struct BinaryDecoder {
    stats: GrpcStats,
    web: bool,
    max: usize,
    header: [u8; 5],
    header_len: usize,
    length: usize,
    partial: Vec<u8>,
}

impl BinaryDecoder {
    fn feed(
        &mut self,
        mut bytes: &[u8],
        emit: &mut impl FnMut(GrpcFrame<Cow<'_, [u8]>>) -> Result<(), GrpcError>,
    ) -> Result<(), GrpcError> {
        while let Some(&first) = bytes.first() {
            if self.header_len == 0
                && !matches!(first, 0 | 1)
                && !(self.web && matches!(first, 0x80 | 0x81))
            {
                return Err(GrpcError::InvalidFrameFlags(first));
            }
            if self.header_len < self.header.len() {
                let rest = &mut self.header[self.header_len..];
                let count = rest.len().min(bytes.len());
                let (chunk, tail) = bytes.split_at(count);
                rest[..count].copy_from_slice(chunk);
                self.header_len += count;
                bytes = tail;
                if self.header_len < self.header.len() {
                    break;
                }
                let [_, a, b, c, d] = self.header;
                self.length = usize::try_from(u32::from_be_bytes([a, b, c, d])).map_err(|_| {
                    GrpcError::MessageTooLarge {
                        length: usize::MAX,
                        max: self.max,
                    }
                })?;
                if self.length > self.max {
                    return Err(GrpcError::MessageTooLarge {
                        length: self.length,
                        max: self.max,
                    });
                }
            }

            // Continue here even when the header consumed the last byte. A
            // zero-length message is complete without another call to feed.
            let remaining = self
                .length
                .checked_sub(self.partial.len())
                .ok_or(GrpcError::UnexpectedEof)?;
            let (chunk, tail) = bytes.split_at(remaining.min(bytes.len()));
            let payload = if self.partial.is_empty() && chunk.len() == remaining {
                Cow::Borrowed(chunk)
            } else {
                // Grow only for actual input, never for an advertised length.
                self.partial.try_reserve(chunk.len())?;
                self.partial.extend_from_slice(chunk);
                if self.partial.len() < self.length {
                    break;
                }
                Cow::Owned(std::mem::take(&mut self.partial))
            };
            bytes = tail;
            self.header_len = 0;
            emit(match self.header[0] {
                0x80 => GrpcFrame::Trailers {
                    headers: parse_grpc_web_trailers(&payload)?,
                },
                0x81 => GrpcFrame::CompressedTrailers { payload },
                flag => GrpcFrame::Message {
                    compressed: flag == 1,
                    payload,
                },
            })?;
            self.stats.record_frame(self.header[0]);
        }
        Ok(())
    }
}

/// Also usable after the host decompresses an `0x81` payload.
pub fn parse_grpc_web_trailers(payload: &[u8]) -> Result<Trailers, GrpcError> {
    let text = std::str::from_utf8(payload).map_err(|_| GrpcError::InvalidTrailers)?;
    let mut headers = Vec::new();
    for line in text.lines().filter(|line| !line.is_empty()) {
        let (name, value) = line.split_once(':').ok_or(GrpcError::InvalidTrailers)?;
        let value = value.trim_matches([' ', '\t']);
        validate_header(name, value)?;
        headers.try_reserve(1)?;
        let mut name = crate::copy_text(name)?;
        name.make_ascii_lowercase();
        headers.push((name, crate::copy_text(value)?));
    }
    Ok(headers)
}

fn validate_header(name: &str, value: &str) -> Result<(), GrpcError> {
    if name.is_empty() || name.contains([':', '\r', '\n']) || value.contains(['\r', '\n']) {
        return Err(GrpcError::InvalidTrailers);
    }
    Ok(())
}

fn frame_buffer(flags: u8, length: usize) -> Result<Vec<u8>, GrpcError> {
    let size = u32::try_from(length).map_err(|_| GrpcError::MessageTooLarge {
        length,
        max: u32::MAX as usize,
    })?;
    let mut frame = Vec::new();
    frame.try_reserve_exact(length.checked_add(5).ok_or(GrpcError::AllocationFailed)?)?;
    frame.push(flags);
    frame.extend_from_slice(&size.to_be_bytes());
    Ok(frame)
}

pub fn try_encode_grpc_frame(compressed: bool, payload: &[u8]) -> Result<Vec<u8>, GrpcError> {
    let mut frame = frame_buffer(u8::from(compressed), payload.len())?;
    frame.extend_from_slice(payload);
    Ok(frame)
}

/// Returns an empty vector on encoding failure. An empty *message* occupies five bytes.
pub fn encode_grpc_frame(compressed: bool, payload: &[u8]) -> Vec<u8> {
    try_encode_grpc_frame(compressed, payload).unwrap_or_default()
}

pub fn try_encode_grpc_web_trailers(trailers: &[(String, String)]) -> Result<Vec<u8>, GrpcError> {
    let mut length = 0usize;
    for (key, value) in trailers {
        validate_header(key, value)?;
        length = length
            .checked_add(key.len())
            .and_then(|n| n.checked_add(value.len()))
            .and_then(|n| n.checked_add(4))
            .ok_or(GrpcError::AllocationFailed)?;
    }
    let mut frame = frame_buffer(0x80, length)?;
    for (key, value) in trailers {
        frame.extend_from_slice(key.as_bytes());
        frame.extend_from_slice(b": ");
        frame.extend_from_slice(value.as_bytes());
        frame.extend_from_slice(b"\r\n");
    }
    Ok(frame)
}

/// Returns an empty vector on invalid headers or encoding failure.
pub fn encode_grpc_web_trailers(trailers: &[(String, String)]) -> Vec<u8> {
    try_encode_grpc_web_trailers(trailers).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queue_overflow_follows_pending_frames_and_drain_frees_capacity() -> Result<(), GrpcError> {
        let mut decoder = GrpcFrameDecoder::default();
        decoder.feed(&[0; 5 * DEFAULT_MAX_QUEUED_FRAMES]);
        assert_eq!(decoder.finish(), Ok(()));
        decoder.feed(&[0; 5]);
        assert_eq!(
            decoder.stats().frames_decoded,
            DEFAULT_MAX_QUEUED_FRAMES as u64
        );
        for _ in 0..DEFAULT_MAX_QUEUED_FRAMES {
            assert!(decoder.next_frame()?.is_some());
        }
        assert_eq!(decoder.ready.capacity(), 0);
        assert_eq!(decoder.next_frame(), Err(GrpcError::AllocationFailed));
        assert_eq!(decoder.finish(), Err(GrpcError::AllocationFailed));
        Ok(())
    }

    #[test]
    fn stats_cover_direct_and_queued_frames() -> Result<(), GrpcError> {
        let mut decoder = GrpcFrameDecoder::new(true, 8);
        decoder.feed_with(&[1, 0, 0, 0, 1, 42, 0x81, 0, 0, 0, 0], |_| {})?;
        decoder.feed(&[0, 0, 0, 0, 0, 0x80, 0]);
        assert_eq!(decoder.stats().frames_decoded, 3);
        decoder.feed(&[0, 0, 0]);
        decoder.finish()?;
        assert_eq!(
            decoder.stats(),
            GrpcStats {
                frames_decoded: 4,
                messages_decoded: 2,
                trailers_decoded: 2,
                compressed_frames: 2,
                wire_bytes: 21,
            }
        );
        Ok(())
    }

    #[test]
    fn unpadded_text_delivers_final_frame_once() -> Result<(), GrpcError> {
        for (text, payload) in [("AAAAAAIIAQ", &[8, 1][..]), ("AAAAAAA", &[])] {
            let mut decoder = GrpcFrameDecoder::from_mode(GrpcMode::GrpcWebText, 2);
            for byte in text.as_bytes().chunks(1) {
                decoder.feed(byte);
            }
            assert_eq!(decoder.next_frame()?, None);
            decoder.finish()?;
            decoder.finish()?;
            assert!(matches!(decoder.next_frame()?, Some(GrpcFrame::Message {
                compressed: false, payload: data
            }) if data == payload));
            assert_eq!(decoder.next_frame()?, None);
            assert_eq!(decoder.stats().wire_bytes, text.len() as u64);
            assert_eq!(decoder.stats().frames_decoded, 1);
        }
        Ok(())
    }

    #[test]
    fn eof_flush_reports_binary_errors_and_respects_queue_limit() -> Result<(), GrpcError> {
        let mut decoder = GrpcFrameDecoder::from_mode(GrpcMode::GrpcWebText, 2);
        decoder.feed_with(b"AAAAAAIIAQ", |_| {})?;
        decoder.finish()?;
        assert!(decoder.next_frame()?.is_some());

        let mut decoder = GrpcFrameDecoder::from_mode(GrpcMode::GrpcWebText, 2);
        decoder.feed(b"AA");
        assert_eq!(decoder.finish(), Err(GrpcError::UnexpectedEof));

        let mut decoder = GrpcFrameDecoder::from_mode(GrpcMode::GrpcWebText, 2);
        for _ in 0..DEFAULT_MAX_QUEUED_FRAMES {
            decoder.feed(b"AAAAAAA=");
        }
        decoder.feed(b"AAAAAAA");
        assert_eq!(decoder.finish(), Err(GrpcError::AllocationFailed));
        assert_eq!(decoder.ready.len(), DEFAULT_MAX_QUEUED_FRAMES);
        Ok(())
    }
}
