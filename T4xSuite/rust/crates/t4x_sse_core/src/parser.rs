use std::mem;
use std::sync::Arc;

use crate::{SseError, SseEvent, SseItem};

pub const DEFAULT_MAX_EVENT_BYTES: usize = 1024 * 1024;
pub const DEFAULT_MAX_LINE_BYTES: usize = 256 * 1024;

/// Limits apply to decoded UTF-8 bytes. Buffers grow only as needed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SseConfig {
    /// Non-comment fields, including one LF each, excluding the blank line.
    pub max_event_bytes: usize,
    /// One line, excluding its ending.
    pub max_line_bytes: usize,
    /// Emit a final incomplete block at EOF. Defaults to WHATWG discard behavior.
    pub emit_unterminated_on_eof: bool,
}

impl Default for SseConfig {
    fn default() -> Self {
        Self {
            max_event_bytes: DEFAULT_MAX_EVENT_BYTES,
            max_line_bytes: DEFAULT_MAX_LINE_BYTES,
            emit_unterminated_on_eof: false,
        }
    }
}

/// Cumulative telemetry since construction or the last [`SseParser::reset`].
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct SseStats {
    /// Raw bytes submitted for decoding, including any chunk that hit a limit.
    pub bytes_received: u64,
    pub events_emitted: u64,
    pub comments_emitted: u64,
    /// EOF encountered a partial line or a block without its final blank line.
    pub had_unterminated_tail: bool,
}

impl SseStats {
    fn record(&mut self, item: &SseItem) {
        let count = match item {
            SseItem::Event(_) => &mut self.events_emitted,
            SseItem::Comment(_) => &mut self.comments_emitted,
        };
        *count = count.saturating_add(1);
    }
}

/// Incremental UTF-8 and SSE decoder. An oversized input stops the stream
/// until [`Self::skip_oversized_event`], [`Self::flush_eof`] or [`Self::reset`].
#[derive(Debug)]
pub struct SseParser {
    config: SseConfig,
    stats: SseStats,
    carry: Utf8Carry,
    stream: Stream,
    failed: bool,
}

impl Default for SseParser {
    fn default() -> Self {
        Self::new()
    }
}

impl SseParser {
    pub fn new() -> Self {
        Self::with_config(SseConfig::default())
    }

    /// Limits count decoded UTF-8 bytes. The line limit excludes its ending.
    /// The event limit counts non-comment fields including one LF per field,
    /// excluding the final blank line. No buffers are preallocated to the limits.
    pub fn with_limits(max_event_bytes: usize, max_line_bytes: usize) -> Self {
        Self::with_config(SseConfig {
            max_event_bytes,
            max_line_bytes,
            ..SseConfig::default()
        })
    }

    pub fn with_config(config: SseConfig) -> Self {
        Self {
            config,
            stats: SseStats::default(),
            carry: Utf8Carry::default(),
            stream: Stream::default(),
            failed: false,
        }
    }

    /// Clear all stream state and statistics, retaining the configuration.
    pub fn reset(&mut self) {
        *self = Self::with_config(self.config);
    }

    pub fn stats(&self) -> SseStats {
        self.stats
    }

    /// Most recent accepted ID, including an explicit empty reset.
    pub fn last_event_id(&self) -> Option<&str> {
        self.stream.fields.id.as_deref()
    }

    /// Stream reconnection interval, including updates in data-less blocks.
    pub fn retry_ms(&self) -> Option<u64> {
        self.stream.fields.retry_ms
    }

    /// Return all completed items in this chunk. An error discards the batch.
    pub fn push_chunk(&mut self, chunk: &[u8]) -> Result<Vec<SseItem>, SseError> {
        let mut items = Vec::new();
        let before = self.stats;
        if let Err(error) = self.push_chunk_with(chunk, |item| items.push(item)) {
            // No items from a failed batch reach the caller.
            self.stats.events_emitted = before.events_emitted;
            self.stats.comments_emitted = before.comments_emitted;
            return Err(error);
        }
        Ok(items)
    }

    /// Emit items synchronously as they complete, including items preceding
    /// a size error. This keeps parser memory independent of the batch size.
    pub fn push_chunk_with(
        &mut self,
        chunk: &[u8],
        mut emit: impl FnMut(SseItem),
    ) -> Result<(), SseError> {
        if self.failed {
            return Err(SseError::EventTooLarge);
        }
        self.stats.bytes_received = self
            .stats
            .bytes_received
            .saturating_add(u64::try_from(chunk.len()).unwrap_or(u64::MAX));
        let mut counted = |item| {
            self.stats.record(&item);
            emit(item);
        };
        let result = self.carry.decode(chunk, |text| {
            self.stream.consume(text, &self.config, &mut counted)
        });
        self.failed = result.is_err();
        result
    }

    /// Discard the failed block, preserving the accepted ID, retry and stats.
    /// The remainder of the failing chunk is lost. Supply the next chunk at
    /// an event boundary so a suffix cannot be mistaken for a new event.
    pub fn skip_oversized_event(&mut self) {
        if self.failed {
            self.clear_pending();
        }
    }

    /// End the stream, retaining the accepted ID, retry and stats. By default
    /// an unterminated block is discarded. A prior size error is reported once
    /// more and cleared, even when EOF emission is enabled.
    pub fn flush_eof(&mut self) -> Result<Vec<SseItem>, SseError> {
        let partial_utf8 = self.carry.len != 0;
        let tail = partial_utf8 || !self.stream.line.is_empty() || self.stream.event_bytes != 0;
        self.stats.had_unterminated_tail |= tail;
        let mut items = Vec::new();
        let result = if self.failed {
            Err(SseError::EventTooLarge)
        } else if tail && self.config.emit_unterminated_on_eof {
            // Finish the line and dispatch through the normal limit checks.
            // A CR has already completed its line and may absorb the first LF.
            let ending = if partial_utf8 { "\u{fffd}\n\n" } else { "\n\n" };
            self.stream.consume(ending, &self.config, &mut |item| {
                self.stats.record(&item);
                items.push(item);
            })
        } else {
            Ok(())
        };
        self.clear_pending();
        self.stream.started = false;
        result.map(|()| items)
    }

    fn clear_pending(&mut self) {
        self.failed = false;
        self.carry = Utf8Carry::default();
        self.stream.after_cr = false;
        self.stream.line.clear();
        self.stream.event_bytes = 0;
        self.stream.fields.event_type = None;
        self.stream.fields.data.clear();
    }
}

#[derive(Debug, Default)]
struct Stream {
    started: bool,
    after_cr: bool,
    line: String,
    event_bytes: usize,
    fields: Fields,
}

impl Stream {
    fn consume(
        &mut self,
        mut text: &str,
        config: &SseConfig,
        emit: &mut impl FnMut(SseItem),
    ) -> Result<(), SseError> {
        if !self.started && !text.is_empty() {
            self.started = true;
            text = text.strip_prefix('\u{feff}').unwrap_or(text);
        }

        for piece in text.split_inclusive(['\r', '\n']) {
            let skip = self.after_cr && piece == "\n";
            self.after_cr = piece.ends_with('\r');
            if skip {
                continue;
            }

            let complete = piece.strip_suffix(['\r', '\n']);
            let part = complete.unwrap_or(piece);
            let len = self.line.len().saturating_add(part.len());
            if len > config.max_line_bytes {
                return Err(SseError::EventTooLarge);
            }
            let first = if self.line.is_empty() {
                part
            } else {
                &self.line
            };
            if len == 0 {
                self.event_bytes = 0;
            } else if !first.starts_with(':') {
                // Reserve the normalized line ending even before it arrives.
                if len >= config.max_event_bytes.saturating_sub(self.event_bytes) {
                    return Err(SseError::EventTooLarge);
                }
                if complete.is_some() {
                    self.event_bytes = self.event_bytes.saturating_add(len).saturating_add(1);
                }
            }

            // Borrow whole lines directly from the caller's chunk. Only
            // fragmented lines need to pass through the reusable scratch space.
            if complete.is_none() {
                self.line.push_str(part);
            } else if self.line.is_empty() {
                self.fields.process(part, emit);
            } else {
                self.line.push_str(part);
                self.fields.process(&self.line, emit);
                self.line.clear();
            }
        }
        Ok(())
    }
}

#[derive(Debug, Default)]
struct Fields {
    id: Option<Arc<str>>,
    retry_ms: Option<u64>,
    event_type: Option<String>,
    data: String,
}

impl Fields {
    fn process(&mut self, line: &str, emit: &mut impl FnMut(SseItem)) {
        if line.is_empty() {
            let event_type = self.event_type.take();
            // Every data field contributes one LF, even a bare `data` field.
            if self.data.pop().is_some() {
                emit(SseItem::Event(SseEvent {
                    id: self.id.clone(),
                    event_type,
                    data: mem::take(&mut self.data),
                    retry_ms: self.retry_ms,
                }));
            }
            return;
        }

        let (name, value) = line.split_once(':').unwrap_or((line, ""));
        let value = value.strip_prefix(' ').unwrap_or(value);
        match name {
            "" => emit(SseItem::Comment(value.to_owned())),
            "event" => self.event_type = (!value.is_empty()).then(|| value.to_owned()),
            "data" => {
                self.data.push_str(value);
                self.data.push('\n');
            }
            "id" if !value.contains('\0') => self.id = Some(Arc::from(value)),
            "retry" if value.bytes().all(|b| b.is_ascii_digit()) => {
                if let Ok(ms) = value.parse() {
                    self.retry_ms = Some(ms);
                }
            }
            _ => {}
        }
    }
}

/// Between calls, this holds only a potentially valid incomplete scalar.
#[derive(Debug, Default)]
struct Utf8Carry {
    bytes: [u8; 4],
    len: usize,
}

impl Utf8Carry {
    fn decode(
        &mut self,
        mut input: &[u8],
        mut consume: impl FnMut(&str) -> Result<(), SseError>,
    ) -> Result<(), SseError> {
        while self.len != 0 {
            let pending = input;
            let Some((&byte, rest)) = pending.split_first() else {
                return Ok(());
            };
            // An incomplete UTF-8 prefix always has 1..=3 bytes.
            let Some(slot) = self.bytes.get_mut(self.len) else {
                consume("\u{fffd}")?;
                self.len = 0;
                break;
            };
            *slot = byte;
            self.len = self.len.saturating_add(1);
            let Some(carry) = self.bytes.get(..self.len) else {
                consume("\u{fffd}")?;
                self.len = 0;
                break;
            };
            match str::from_utf8(carry) {
                Ok(scalar) => {
                    consume(scalar)?;
                    self.len = 0;
                }
                Err(error) if error.error_len().is_some() => {
                    // The new byte may begin another scalar or be a delimiter.
                    consume("\u{fffd}")?;
                    self.len = 0;
                    input = pending;
                    break;
                }
                Err(_) => {}
            }
            input = rest;
        }

        let mut chunks = input.utf8_chunks().peekable();
        while let Some(chunk) = chunks.next() {
            if !chunk.valid().is_empty() {
                consume(chunk.valid())?;
            }
            let invalid = chunk.invalid();
            if invalid.is_empty() {
                continue;
            }
            if chunks.peek().is_none()
                && str::from_utf8(invalid).is_err_and(|e| e.error_len().is_none())
            {
                self.len = invalid.len();
                self.bytes[..self.len].copy_from_slice(invalid);
            } else {
                consume("\u{fffd}")?;
            }
        }
        Ok(())
    }
}
