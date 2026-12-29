use crate::GrpcError;

const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/// Incremental RFC 4648 encoder. Append to the same output or send each chunk
/// immediately. `finish` emits the final padded quantum and starts a new block.
#[derive(Default)]
pub struct GrpcWebTextEncoder {
    bits: u16,
    pending: u8,
}

impl GrpcWebTextEncoder {
    pub fn feed(&mut self, bytes: &[u8], out: &mut Vec<u8>) -> Result<(), GrpcError> {
        // Include space for the final padding so a one-shot encode needs
        // only one allocation. The carry never produces more than four
        // output characters per three input bytes (rounded up).
        let space = bytes
            .len()
            .div_ceil(3)
            .checked_mul(4)
            .ok_or(GrpcError::AllocationFailed)?;
        out.try_reserve(space)?;
        for &byte in bytes {
            self.bits = (self.bits << 8) | u16::from(byte);
            // At most four bits carried from the previous byte.
            self.pending += 8;
            while self.pending >= 6 {
                self.pending -= 6;
                out.push(ALPHABET[usize::from((self.bits >> self.pending) & 63)]);
            }
        }
        Ok(())
    }

    pub fn finish(&mut self, out: &mut Vec<u8>) -> Result<(), GrpcError> {
        if self.pending != 0 {
            out.try_reserve(if self.pending == 2 { 3 } else { 2 })?;
            let index = (self.bits << (6 - self.pending)) & 63;
            out.push(ALPHABET[usize::from(index)]);
            if self.pending == 2 {
                out.push(b'=');
            }
            out.push(b'=');
            *self = Self::default();
        }
        Ok(())
    }
}

/// Each invocation produces a self-contained block, including any padding.
pub fn encode_grpc_web_text(raw_grpc_bytes: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut encoder = GrpcWebTextEncoder::default();
    if encoder.feed(raw_grpc_bytes, &mut out).is_err() || encoder.finish(&mut out).is_err() {
        return Vec::new();
    }
    out
}

#[derive(Debug, Default)]
pub(crate) struct Decoder {
    bits: u32,
    count: u8,
    needs_pad: bool,
}

impl Decoder {
    /// Accept omitted padding only at EOF. A started `==` pair must be complete.
    pub(crate) fn finish(
        &mut self,
        mut emit: impl FnMut(&[u8]) -> Result<(), GrpcError>,
    ) -> Result<(), GrpcError> {
        match (self.count, self.needs_pad) {
            (0, false) => return Ok(()),
            (2, false) if self.bits & 15 == 0 => emit(&[(self.bits >> 4) as u8])?,
            (3, false) if self.bits & 3 == 0 => emit(&((self.bits >> 2) as u16).to_be_bytes())?,
            _ => return Err(GrpcError::InvalidBase64),
        }
        *self = Self::default();
        Ok(())
    }

    pub(crate) fn feed(
        &mut self,
        bytes: &[u8],
        mut emit: impl FnMut(&[u8]) -> Result<(), GrpcError>,
    ) -> Result<(), GrpcError> {
        for &byte in bytes {
            let sextet = match byte {
                b' ' | b'\r' | b'\n' | b'\t' => continue,
                b'=' => {
                    match (self.count, self.needs_pad) {
                        (2, false) if self.bits & 15 == 0 => {
                            self.needs_pad = true;
                            continue;
                        }
                        (2, true) => self.needs_pad = false,
                        (3, false) => (),
                        _ => return Err(GrpcError::InvalidBase64),
                    }
                    // A Web flush can split a frame, even in the middle of its header.
                    self.finish(&mut emit)?;
                    continue;
                }
                b'A'..=b'Z' => byte - b'A',
                b'a'..=b'z' => byte - b'a' + 26,
                b'0'..=b'9' => byte - b'0' + 52,
                b'+' => 62,
                b'/' => 63,
                _ => return Err(GrpcError::InvalidBase64),
            };
            if self.needs_pad {
                return Err(GrpcError::InvalidBase64);
            }
            self.bits = (self.bits << 6) | u32::from(sextet);
            self.count += 1;
            if self.count == 4 {
                let [_, a, b, c] = self.bits.to_be_bytes();
                emit(&[a, b, c])?;
                *self = Self::default();
            }
        }
        Ok(())
    }
}
