//! Sans-I/O [Server-Sent Events](https://html.spec.whatwg.org/multipage/server-sent-events.html).
//! Feed the decoded HTTP body to one [`SseParser`] per stream. For immediate
//! delivery without a result vector, use [`SseParser::push_chunk_with`].
//! For HTTP inspection, set [`SseConfig::emit_unterminated_on_eof`] to recover
//! a final event without a blank line, then collect [`SseParser::flush_eof`].
//!
//! ```
//! use t4x_sse_core::{SseParser, SseItem};
//!
//! let mut parser = SseParser::new();
//! assert!(parser.push_chunk(b"data: he")?.is_empty());
//! for item in parser.push_chunk(b"llo\n\n")? {
//!     if let SseItem::Event(event) = item {
//!         assert_eq!(event.data, "hello");
//!         assert_eq!(event.to_wire_bytes(), b"data: hello\n\n");
//!     }
//! }
//! parser.flush_eof()?;
//! # Ok::<(), t4x_sse_core::SseError>(())
//! ```

#![deny(clippy::unwrap_used, clippy::expect_used, clippy::panic)]
#![forbid(unsafe_code)]

mod parser;
#[cfg(test)]
mod tests;

use std::fmt::{self, Write};
use std::sync::Arc;

pub use parser::{DEFAULT_MAX_EVENT_BYTES, DEFAULT_MAX_LINE_BYTES, SseConfig, SseParser, SseStats};

/// A dispatched event, including the stream's current ID and retry interval.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SseEvent {
    /// Shared across consecutive events so a long ID is stored only once.
    /// An explicit empty ID clears the previous ID on the wire.
    pub id: Option<Arc<str>>,
    /// `None` denotes the default `message` type.
    pub event_type: Option<String>,
    pub data: String,
    pub retry_ms: Option<u64>,
}

impl SseEvent {
    /// Encode one LF-terminated block. CRLF and lone CR in user-supplied
    /// data become LF. IDs and event types containing NUL, CR or LF are
    /// omitted, as are empty event types. An empty ID remains an explicit reset.
    #[must_use]
    pub fn to_wire_bytes(&self) -> Vec<u8> {
        let mut wire = String::with_capacity(self.data.len().saturating_add(8));
        self.write_wire(&mut wire);
        wire.into_bytes()
    }

    fn write_wire(&self, wire: &mut String) {
        if let Some(id) = self
            .id
            .as_deref()
            .filter(|s| !s.contains(['\0', '\r', '\n']))
        {
            field(wire, "id: ", id);
        }
        if let Some(kind) = self
            .event_type
            .as_deref()
            .filter(|s| !s.is_empty() && !s.contains(['\0', '\r', '\n']))
        {
            field(wire, "event: ", kind);
        }
        if let Some(ms) = self.retry_ms {
            // Formatting an integer into a String is infallible.
            let _ = writeln!(wire, "retry: {ms}");
        }

        // `split` preserves the empty final field after a trailing newline.
        let mut lines = self.data.split('\n').peekable();
        while let Some(line) = lines.next() {
            let line = if lines.peek().is_some() {
                line.strip_suffix('\r').unwrap_or(line)
            } else {
                line
            };
            for part in line.split('\r') {
                field(wire, "data: ", part);
            }
        }
        wire.push('\n');
    }
}

fn field(wire: &mut String, prefix: &str, value: &str) {
    wire.push_str(prefix);
    wire.push_str(value);
    wire.push('\n');
}

/// Items are returned in wire order, including comments inside a data block.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SseItem {
    Event(SseEvent),
    /// Text after the colon and at most one optional ASCII space.
    Comment(String),
}

/// Encode items in order using [`SseEvent::to_wire_bytes`] conventions.
/// Each comment occupies one line, with CR, LF and NUL removed from its text.
#[must_use]
pub fn items_to_wire_bytes(items: &[SseItem]) -> Vec<u8> {
    let mut wire = String::new();
    for item in items {
        match item {
            SseItem::Event(event) => event.write_wire(&mut wire),
            SseItem::Comment(text) => {
                wire.push_str(": ");
                wire.extend(text.split(['\r', '\n', '\0']));
                wire.push('\n');
            }
        }
    }
    wire.into_bytes()
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SseError {
    /// A line or the current event exceeded its configured byte limit.
    EventTooLarge,
}

impl fmt::Display for SseError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SSE line or event exceeds its byte limit")
    }
}

impl std::error::Error for SseError {}
