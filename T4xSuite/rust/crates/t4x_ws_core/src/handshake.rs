//! RFC 6455 section 4.2.2 opening handshake.

const GUID: &[u8] = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

/// Compute `Sec-WebSocket-Accept` from the trimmed `Sec-WebSocket-Key` header
/// value. The key is hashed in its original Base64 representation.
pub fn compute_accept_key(sec_websocket_key: &str) -> String {
    base64_digest(sha1_with_guid(sec_websocket_key.trim().as_bytes()))
}

/// Compare the accept value with the expected 28 bytes without exiting early
/// on a mismatched byte. The encoded length is public and fixed by the RFC.
pub fn verify_accept_key(sec_websocket_key: &str, sec_websocket_accept: &str) -> bool {
    let expected = compute_accept_key(sec_websocket_key);
    if expected.len() != sec_websocket_accept.len() {
        return false;
    }
    let mut difference = 0;
    for (a, b) in expected.bytes().zip(sec_websocket_accept.bytes()) {
        difference |= std::hint::black_box(a ^ b);
    }
    difference == 0
}

fn sha1_with_guid(key: &[u8]) -> [u8; 20] {
    let mut state = [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476, 0xc3d2e1f0];
    let (blocks, remainder) = key.as_chunks::<64>();
    for block in blocks {
        compress(&mut state, block);
    }

    // At most 63 key bytes, 36 GUID bytes, a padding bit and a 64-bit length.
    let mut tail = [[0u8; 64]; 2];
    let suffix = remainder.iter().chain(GUID).copied().chain([0x80]);
    for (dest, byte) in tail.iter_mut().flatten().zip(suffix) {
        *dest = byte;
    }
    let last = usize::from(remainder.len().saturating_add(GUID.len()) >= 56);
    let bits = (key.len() as u64)
        .wrapping_add(GUID.len() as u64)
        .wrapping_mul(8);
    tail[last][56..].copy_from_slice(&bits.to_be_bytes());
    for block in &tail[..=last] {
        compress(&mut state, block);
    }

    let mut digest = [0u8; 20];
    for (bytes, word) in digest.as_chunks_mut::<4>().0.iter_mut().zip(state) {
        *bytes = word.to_be_bytes();
    }
    digest
}

fn compress(state: &mut [u32; 5], block: &[u8; 64]) {
    let mut words = [0u32; 80];
    for (word, bytes) in words.iter_mut().zip(block.as_chunks::<4>().0) {
        *word = u32::from_be_bytes(*bytes);
    }
    for i in 16usize..80 {
        words[i] = (words[i.saturating_sub(3)]
            ^ words[i.saturating_sub(8)]
            ^ words[i.saturating_sub(14)]
            ^ words[i.saturating_sub(16)])
        .rotate_left(1);
    }

    // SHA-1 specifies addition modulo 2^32 for the rounds and state update.
    let [mut a, mut b, mut c, mut d, mut e] = *state;
    for (i, word) in words.into_iter().enumerate() {
        let (f, k) = match i {
            0..=19 => ((b & c) | (!b & d), 0x5a827999),
            20..=39 => (b ^ c ^ d, 0x6ed9eba1),
            40..=59 => ((b & c) | (b & d) | (c & d), 0x8f1bbcdc),
            _ => (b ^ c ^ d, 0xca62c1d6),
        };
        let next = a
            .rotate_left(5)
            .wrapping_add(f)
            .wrapping_add(e)
            .wrapping_add(k)
            .wrapping_add(word);
        [a, b, c, d, e] = [next, a, b.rotate_left(30), c, d];
    }
    for (slot, value) in state.iter_mut().zip([a, b, c, d, e]) {
        *slot = slot.wrapping_add(value);
    }
}

fn base64_digest(digest: [u8; 20]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let symbol = |bits: u8| char::from(ALPHABET[usize::from(bits & 0x3f)]);
    let mut encoded = String::with_capacity(28);
    // A SHA-1 digest has six complete triples and one final pair.
    let mut bytes = digest.into_iter();
    while let (Some(a), Some(b)) = (bytes.next(), bytes.next()) {
        encoded.push(symbol(a >> 2));
        encoded.push(symbol((a << 4) | (b >> 4)));
        if let Some(c) = bytes.next() {
            encoded.push(symbol((b << 2) | (c >> 6)));
            encoded.push(symbol(c));
        } else {
            encoded.push(symbol(b << 2));
            encoded.push('=');
        }
    }
    encoded
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfc6455_accept_key() {
        let key = "dGhlIHNhbXBsZSBub25jZQ==";
        let accept = "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=";
        assert_eq!(compute_accept_key(key), accept);
        assert!(verify_accept_key(
            " \tdGhlIHNhbXBsZSBub25jZQ== \r\n",
            accept
        ));
        assert!(!verify_accept_key(key, "X3pPLMBiTxaQ9kYGzzhZRbK+xOo="));
        assert!(!verify_accept_key(key, "s3pPLMBiTxaQ9kYGzzhZRbK+xOoX"));
        assert!(!verify_accept_key(key, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo"));
    }

    #[test]
    fn sha1_padding_and_block_boundaries() {
        for (size, expected) in [
            (19, "yzaGyu0mcUukN7CdsSwa30tnCpc="),
            (20, "dUYRM7bOMwDmbriNIPr11x+r3E0="),
            (28, "xMWmCBqYJY4uXzUs8PNU1t+Pzro="),
            (100, "+taVhj8zzaJPYE6HHo1ugamK/Ug="),
            (128, "fF2cei3n15eZTLsjamG+VUM3i6k="),
        ] {
            assert_eq!(compute_accept_key(&"a".repeat(size)), expected);
        }
    }
}
