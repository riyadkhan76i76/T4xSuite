#![deny(clippy::unwrap_used, clippy::expect_used, clippy::panic)]
#![forbid(unsafe_code)]
#![doc = include_str!("../README.md")]

pub mod bridge;
pub mod conn;
pub mod frame;
pub mod hpack;

pub use bridge::{Http1Head, h2_headers_to_http1, http1_to_h2_headers, http1_to_h2_headers_raw};
pub use conn::{Config, Connection, H2Event, Role, StreamState};
pub use hpack::{Header, Headers, Indexing};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum H2Error {
    ProtocolError,
    FlowControlError,
    StreamClosed,
    FrameSizeError,
    RefusedStream,
    CompressionError,
    HeaderListTooLarge,
    EnhanceYourCalm,
    Backpressure,
    InvalidConfig,
    ConnectionClosed,
}

impl H2Error {
    pub fn code(self) -> u32 {
        match self {
            Self::ProtocolError => 1,
            Self::FlowControlError => 3,
            Self::StreamClosed => 5,
            Self::FrameSizeError => 6,
            Self::RefusedStream => 7,
            Self::CompressionError => 9,
            Self::HeaderListTooLarge | Self::EnhanceYourCalm => 11,
            Self::Backpressure | Self::InvalidConfig | Self::ConnectionClosed => 2,
        }
    }
}

impl std::fmt::Display for H2Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for H2Error {}
