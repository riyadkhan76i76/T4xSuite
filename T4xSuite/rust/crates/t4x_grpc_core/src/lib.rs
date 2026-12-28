#![deny(clippy::unwrap_used, clippy::expect_used, clippy::panic)]
#![forbid(unsafe_code)]
//! Sans-I/O codecs for inspecting gRPC bodies. Use one decoder per stream direction.
//! Compression and HTTP transport belong to the caller.
//!
//! ```
//! use t4x_grpc_core::{GrpcFrame, GrpcFrameDecoder, ProtoMessage};
//!
//! let mut decoder = GrpcFrameDecoder::default();
//! decoder.feed(&[0, 0, 0, 0, 2, 8, 42]);
//! if let Some(GrpcFrame::Message { compressed: false, payload }) = decoder.next_frame()? {
//!     let message = ProtoMessage::decode(&payload)?;
//!     assert_eq!(message.to_bytes(), payload);
//! }
//! decoder.finish()?;
//! # Ok::<(), t4x_grpc_core::GrpcError>(())
//! ```

mod base64;
pub mod framing;
pub mod metadata;
pub mod protobuf;

pub use framing::*;
pub use metadata::*;
pub use protobuf::*;

use std::fmt;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GrpcError {
    InvalidFrameFlags(u8),
    MessageTooLarge { length: usize, max: usize },
    InvalidBase64,
    InvalidTrailers,
    UnexpectedEof,
    MalformedVarint,
    InvalidWireType,
    DepthLimitExceeded,
    AllocationFailed,
}

impl fmt::Display for GrpcError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidFrameFlags(flags) => write!(f, "invalid gRPC frame flags {flags:#04x}"),
            Self::MessageTooLarge { length, max } => {
                write!(f, "length {length} exceeds limit {max}")
            }
            Self::InvalidBase64 => f.write_str("invalid gRPC-Web Base64"),
            Self::InvalidTrailers => f.write_str("invalid gRPC-Web trailer block"),
            Self::UnexpectedEof => f.write_str("truncated input"),
            Self::MalformedVarint => f.write_str("malformed or overlong Protobuf varint"),
            Self::InvalidWireType => f.write_str("invalid Protobuf field number or wire type"),
            Self::DepthLimitExceeded => f.write_str("Protobuf nesting limit exceeded"),
            Self::AllocationFailed => f.write_str("buffer allocation failed"),
        }
    }
}

impl std::error::Error for GrpcError {}

impl From<std::collections::TryReserveError> for GrpcError {
    fn from(_: std::collections::TryReserveError) -> Self {
        Self::AllocationFailed
    }
}

fn copy_text(text: &str) -> Result<String, GrpcError> {
    let mut owned = String::new();
    owned.try_reserve_exact(text.len())?;
    owned.push_str(text);
    Ok(owned)
}
