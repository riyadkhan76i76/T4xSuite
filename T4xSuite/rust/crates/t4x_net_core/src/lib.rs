#![deny(clippy::unwrap_used, clippy::expect_used, clippy::panic)]
//! Single-threaded, packet-oriented IP relay for a no-PI Linux or Android TUN.

pub mod fake_dns;
pub mod icmpv6;
pub mod ip;
pub mod reactor;
mod tcp_flow;
mod udp_flow;

pub use fake_dns::OnQuery;
pub use reactor::{
    Config, Control, Lookup, Reactor, RouteDecision, Router, SessionInfo, SessionTable, Telemetry,
};
