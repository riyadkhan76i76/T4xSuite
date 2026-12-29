//! HTTP media types and gRPC status trailers.

use crate::GrpcError;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GrpcMode {
    GrpcProto,
    GrpcJson,
    GrpcWebProto,
    GrpcWebJson,
    GrpcWebText,
}

impl GrpcMode {
    pub const fn is_grpc_web(&self) -> bool {
        matches!(
            self,
            Self::GrpcWebProto | Self::GrpcWebJson | Self::GrpcWebText
        )
    }

    pub const fn is_base64_text(&self) -> bool {
        matches!(self, Self::GrpcWebText)
    }
}

pub fn detect_grpc_mode(content_type: &str) -> Option<GrpcMode> {
    use GrpcMode::*;
    let media_type = content_type.split(';').next()?.trim();
    [
        ("application/grpc", GrpcProto),
        ("application/grpc+proto", GrpcProto),
        ("application/grpc+json", GrpcJson),
        ("application/grpc-web", GrpcWebProto),
        ("application/grpc-web+proto", GrpcWebProto),
        ("application/grpc-web+json", GrpcWebJson),
        ("application/grpc-web-text", GrpcWebText),
        ("application/grpc-web-text+proto", GrpcWebText),
    ]
    .into_iter()
    .find_map(|(name, mode)| media_type.eq_ignore_ascii_case(name).then_some(mode))
}

/// Unrecognized codes map to UNKNOWN, as required by the gRPC protocol.
pub const fn grpc_status_name(code: u32) -> &'static str {
    match code {
        0 => "OK",
        1 => "CANCELLED",
        3 => "INVALID_ARGUMENT",
        4 => "DEADLINE_EXCEEDED",
        5 => "NOT_FOUND",
        6 => "ALREADY_EXISTS",
        7 => "PERMISSION_DENIED",
        8 => "RESOURCE_EXHAUSTED",
        9 => "FAILED_PRECONDITION",
        10 => "ABORTED",
        11 => "OUT_OF_RANGE",
        12 => "UNIMPLEMENTED",
        13 => "INTERNAL",
        14 => "UNAVAILABLE",
        15 => "DATA_LOSS",
        16 => "UNAUTHENTICATED",
        _ => "UNKNOWN",
    }
}

/// Look up a canonical gRPC status name, ignoring ASCII case.
pub fn grpc_status_code(name: &str) -> Option<u32> {
    (0..=16).find(|&code| grpc_status_name(code).eq_ignore_ascii_case(name))
}

/// Read the first status and optional message, regardless of header order or case.
pub fn extract_grpc_status(
    trailers: &[(String, String)],
) -> Option<(u32, &'static str, Option<String>)> {
    let get = |name: &str| {
        trailers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    };
    let status = get("grpc-status")?.trim();
    if !status.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let code = status.parse().ok()?;
    let message = get("grpc-message")
        .map(try_decode_grpc_message)
        .transpose()
        .ok()?;
    Some((code, grpc_status_name(code), message))
}

/// Percent-encode UTF-8 for a `grpc-message` trailer. Returns empty on allocation failure.
pub fn encode_grpc_message(message: &str) -> String {
    try_encode_grpc_message(message).unwrap_or_default()
}

pub fn try_encode_grpc_message(message: &str) -> Result<String, GrpcError> {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let escape = |b: u8| b == b'%' || !(0x20..=0x7e).contains(&b);
    let escaped = message.bytes().filter(|&b| escape(b)).count();
    let size = escaped
        .checked_mul(2)
        .and_then(|extra| message.len().checked_add(extra))
        .ok_or(GrpcError::AllocationFailed)?;
    let mut output = String::new();
    output.try_reserve_exact(size)?;
    for b in message.bytes() {
        if escape(b) {
            output.push('%');
            output.push(char::from(HEX[usize::from(b >> 4)]));
            output.push(char::from(HEX[usize::from(b & 15)]));
        } else {
            output.push(char::from(b));
        }
    }
    Ok(output)
}

/// Decode percent escapes as UTF-8 bytes. Literal `+` and malformed escapes survive.
/// Returns empty on allocation failure.
pub fn decode_grpc_message(message: &str) -> String {
    try_decode_grpc_message(message).unwrap_or_default()
}

pub fn try_decode_grpc_message(message: &str) -> Result<String, GrpcError> {
    let mut bytes = message.as_bytes();
    let mut output = Vec::new();
    output.try_reserve_exact(bytes.len())?;
    while let Some((&first, rest)) = bytes.split_first() {
        if let (b'%', [high, low, tail @ ..]) = (first, rest)
            && let (Some(hi), Some(lo)) = (
                char::from(*high).to_digit(16),
                char::from(*low).to_digit(16),
            )
        {
            output.push(((hi << 4) | lo) as u8);
            bytes = tail;
            continue;
        }
        output.push(first);
        bytes = rest;
    }
    match String::from_utf8(output) {
        Ok(text) => Ok(text),
        Err(err) => {
            // Preserve lossy UTF-8 decoding without an infallible allocation.
            let mut text = String::new();
            for chunk in err.as_bytes().utf8_chunks() {
                text.try_reserve(chunk.valid().len())?;
                text.push_str(chunk.valid());
                if !chunk.invalid().is_empty() {
                    text.try_reserve(char::REPLACEMENT_CHARACTER.len_utf8())?;
                    text.push(char::REPLACEMENT_CHARACTER);
                }
            }
            Ok(text)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn message_percent_encoding_preserves_printable_ascii_and_utf8() {
        let message = "50% + ~\r\n☃\x7f";
        let encoded = encode_grpc_message(message);
        assert_eq!(encoded, "50%25 + ~%0D%0A%E2%98%83%7F");
        assert_eq!(decode_grpc_message(&encoded), message);
        assert_eq!(decode_grpc_message("a%FFb%E2%98"), "a�b�");
    }

    #[test]
    fn mixed_case_web_trailers_and_status_lookup() -> Result<(), GrpcError> {
        let mut headers = crate::parse_grpc_web_trailers(
            b"Grpc-Message: bad%20%25\r\nGRPC-Status: 3\r\nX-Note: MixedCase\r\n",
        )?;
        assert_eq!(headers[0].0, "grpc-message");
        assert_eq!(headers[1].0, "grpc-status");
        assert_eq!(headers[2].0, "x-note");
        assert_eq!(headers[2].1, "MixedCase");
        assert_eq!(
            extract_grpc_status(&headers),
            Some((3, "INVALID_ARGUMENT", Some(crate::copy_text("bad %")?)))
        );
        headers[1].0.make_ascii_uppercase();
        headers[1].1 = crate::copy_text("99")?;
        assert_eq!(
            extract_grpc_status(&headers[1..]),
            Some((99, "UNKNOWN", None))
        );
        headers[1].1 = crate::copy_text("oops")?;
        assert_eq!(extract_grpc_status(&headers), None);
        assert_eq!(extract_grpc_status(&headers[..1]), None);
        Ok(())
    }
}
