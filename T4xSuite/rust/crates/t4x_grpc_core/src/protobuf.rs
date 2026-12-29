//! Schema-free wire values. Length-delimited data is ambiguous without a schema.
//! Prefer printable text, then complete messages, otherwise preserve the bytes.

use crate::GrpcError;

pub const MAX_DEPTH: usize = 16;
const MAX_FIELD_NUMBER: u32 = (1 << 29) - 1;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ProtoMessage {
    pub fields: Vec<ProtoField>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProtoField {
    pub field_number: u32,
    pub value: ProtoValue,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProtoValue {
    Varint(u64),
    Fixed64(u64),
    String(String),
    Embedded(ProtoMessage),
    Bytes(Vec<u8>),
    Group(ProtoMessage),
    Fixed32(u32),
}

impl ProtoValue {
    pub fn as_u64(&self) -> Option<u64> {
        match self {
            Self::Varint(v) | Self::Fixed64(v) => Some(*v),
            _ => None,
        }
    }

    pub fn as_u32(&self) -> Option<u32> {
        match self {
            Self::Fixed32(v) => Some(*v),
            _ => None,
        }
    }

    /// Interpret the raw bits as a two's complement integer.
    pub fn as_i64(&self) -> Option<i64> {
        self.as_u64().map(|v| v as i64)
    }

    /// ZigZag decoding for sint32 and sint64 values.
    pub fn as_sint64(&self) -> Option<i64> {
        match self {
            Self::Varint(v) => Some(((v >> 1) as i64) ^ -((v & 1) as i64)),
            _ => None,
        }
    }

    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Self::Varint(v) => Some(*v != 0),
            _ => None,
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Self::Fixed64(v) => Some(f64::from_bits(*v)),
            _ => None,
        }
    }

    pub fn as_f32(&self) -> Option<f32> {
        self.as_u32().map(f32::from_bits)
    }

    fn wire_type(&self) -> u32 {
        match self {
            Self::Varint(_) => 0,
            Self::Fixed64(_) => 1,
            Self::String(_) | Self::Embedded(_) | Self::Bytes(_) => 2,
            Self::Group(_) => 3,
            Self::Fixed32(_) => 5,
        }
    }
}

/// Reject redundant high zero groups so the public AST can round-trip every
/// accepted input without storing the original encoding alongside each value.
fn read_varint(input: &mut &[u8], max_bytes: usize) -> Result<u64, GrpcError> {
    let mut value = 0u64;
    for shift in (0..64).step_by(7).take(max_bytes) {
        let (&byte, rest) = input.split_first().ok_or(GrpcError::UnexpectedEof)?;
        *input = rest;
        if (shift == 63 && byte > 1) || (shift != 0 && byte == 0) {
            return Err(GrpcError::MalformedVarint);
        }
        value |= u64::from(byte & 0x7f) << shift;
        if byte < 0x80 {
            return Ok(value);
        }
    }
    Err(GrpcError::MalformedVarint)
}

fn take_fixed<const N: usize>(input: &mut &[u8]) -> Result<[u8; N], GrpcError> {
    let (bytes, tail) = input
        .split_first_chunk::<N>()
        .ok_or(GrpcError::UnexpectedEof)?;
    *input = tail;
    Ok(*bytes)
}

fn classify(bytes: &[u8], depth: usize) -> Result<ProtoValue, GrpcError> {
    if let Ok(text) = std::str::from_utf8(bytes)
        && bytes
            .iter()
            .all(|b| matches!(b, b'\t' | b'\r' | b'\n' | 0x20..=0x7e | 0x80..=0xff))
    {
        return Ok(ProtoValue::String(crate::copy_text(text)?));
    }
    if bytes.len() >= 2 && depth < MAX_DEPTH {
        match ProtoMessage::decode_at(bytes, depth + 1) {
            Ok(message) if !message.fields.is_empty() => return Ok(ProtoValue::Embedded(message)),
            Err(GrpcError::AllocationFailed) => return Err(GrpcError::AllocationFailed),
            _ => (),
        }
    }
    let mut raw = Vec::new();
    raw.try_reserve_exact(bytes.len())?;
    raw.extend_from_slice(bytes);
    Ok(ProtoValue::Bytes(raw))
}

impl ProtoMessage {
    /// Decode one complete uncompressed message. Preserve repeated fields in order.
    pub fn decode(bytes: &[u8]) -> Result<Self, GrpcError> {
        Self::decode_at(bytes, 0)
    }

    fn decode_at(mut input: &[u8], depth: usize) -> Result<Self, GrpcError> {
        Self::read_fields(&mut input, depth, None)
    }

    // Groups share the parent's cursor and end at a matching tag instead of a length.
    fn read_fields(input: &mut &[u8], depth: usize, group: Option<u32>) -> Result<Self, GrpcError> {
        if depth > MAX_DEPTH {
            return Err(GrpcError::DepthLimitExceeded);
        }
        let mut fields = Vec::new();
        while !input.is_empty() {
            let tag =
                u32::try_from(read_varint(input, 5)?).map_err(|_| GrpcError::InvalidWireType)?;
            let field_number = tag >> 3;
            if field_number == 0 {
                return Err(GrpcError::InvalidWireType);
            }
            let value = match tag & 7 {
                0 => ProtoValue::Varint(read_varint(input, 10)?),
                1 => ProtoValue::Fixed64(u64::from_le_bytes(take_fixed(input)?)),
                2 => {
                    let length = usize::try_from(read_varint(input, 10)?)
                        .map_err(|_| GrpcError::UnexpectedEof)?;
                    let (bytes, tail) = input
                        .split_at_checked(length)
                        .ok_or(GrpcError::UnexpectedEof)?;
                    *input = tail;
                    classify(bytes, depth)?
                }
                3 => ProtoValue::Group(Self::read_fields(input, depth + 1, Some(field_number))?),
                4 if group == Some(field_number) => return Ok(Self { fields }),
                5 => ProtoValue::Fixed32(u32::from_le_bytes(take_fixed(input)?)),
                _ => return Err(GrpcError::InvalidWireType),
            };
            fields.try_reserve(1)?;
            fields.push(ProtoField {
                field_number,
                value,
            });
        }
        if group.is_some() {
            return Err(GrpcError::UnexpectedEof);
        }
        Ok(Self { fields })
    }

    /// Iterate over all occurrences in wire order.
    pub fn fields_by_number(&self, field_number: u32) -> impl Iterator<Item = &ProtoField> {
        self.fields
            .iter()
            .filter(move |f| f.field_number == field_number)
    }

    pub fn first_field(&self, field_number: u32) -> Option<&ProtoValue> {
        self.fields_by_number(field_number).next().map(|f| &f.value)
    }

    /// Replace the first occurrence or append. Field numbers are checked on serialization.
    pub fn try_set_field(&mut self, field_number: u32, value: ProtoValue) -> Result<(), GrpcError> {
        if let Some(field) = self
            .fields
            .iter_mut()
            .find(|f| f.field_number == field_number)
        {
            field.value = value;
        } else {
            self.fields.try_reserve(1)?;
            self.fields.push(ProtoField {
                field_number,
                value,
            });
        }
        Ok(())
    }

    /// Set the first occurrence or append. Use `try_set_field` to detect allocation failure.
    pub fn set_varint(&mut self, field_number: u32, value: u64) {
        let _ = self.try_set_field(field_number, ProtoValue::Varint(value));
    }

    /// Set the first occurrence or append. Use `try_set_field` to detect allocation failure.
    pub fn set_string(&mut self, field_number: u32, value: String) {
        let _ = self.try_set_field(field_number, ProtoValue::String(value));
    }

    /// Set the first occurrence or append. Use `try_set_field` to detect allocation failure.
    pub fn set_bytes(&mut self, field_number: u32, value: Vec<u8>) {
        let _ = self.try_set_field(field_number, ProtoValue::Bytes(value));
    }

    /// Remove every occurrence, preserving the order of the remaining fields.
    pub fn remove_field(&mut self, field_number: u32) -> usize {
        let before = self.fields.len();
        self.fields.retain(|f| f.field_number != field_number);
        before - self.fields.len()
    }

    /// Use `try_to_bytes` to distinguish invalid edits from an empty message.
    pub fn to_bytes(&self) -> Vec<u8> {
        self.try_to_bytes().unwrap_or_default()
    }

    pub fn try_to_bytes(&self) -> Result<Vec<u8>, GrpcError> {
        let mut output = Vec::new();
        self.write(&mut output, 0)?;
        Ok(output)
    }

    fn write(&self, out: &mut Vec<u8>, depth: usize) -> Result<(), GrpcError> {
        if depth > MAX_DEPTH {
            return Err(GrpcError::DepthLimitExceeded);
        }
        for ProtoField {
            field_number,
            value,
        } in &self.fields
        {
            if !(1..=MAX_FIELD_NUMBER).contains(field_number) {
                return Err(GrpcError::InvalidWireType);
            }
            let tag = (field_number << 3) | value.wire_type();
            put_varint(out, u64::from(tag))?;
            match value {
                ProtoValue::Varint(v) => put_varint(out, *v)?,
                ProtoValue::Fixed64(v) => append(out, &v.to_le_bytes())?,
                ProtoValue::Fixed32(v) => append(out, &v.to_le_bytes())?,
                ProtoValue::String(s) => put_delimited(out, s.as_bytes())?,
                ProtoValue::Bytes(b) => put_delimited(out, b)?,
                ProtoValue::Group(message) => {
                    message.write(out, depth + 1)?;
                    put_varint(out, u64::from((field_number << 3) | 4))?;
                }
                ProtoValue::Embedded(message) => {
                    // Reserve one length byte. Only move data if the encoded
                    // child needs a wider prefix, avoiding a Vec per child.
                    let prefix = out.len();
                    append(out, &[0])?;
                    let start = out.len();
                    message.write(out, depth + 1)?;
                    let end = out.len();
                    let length = end.checked_sub(start).ok_or(GrpcError::AllocationFailed)?;
                    let mut scratch = [0; 10];
                    let encoded = varint(length as u64, &mut scratch);
                    let extra = encoded.len().saturating_sub(1);
                    let dest = start
                        .checked_add(extra)
                        .ok_or(GrpcError::AllocationFailed)?;
                    if extra != 0 {
                        out.try_reserve(extra)?;
                        out.resize(
                            end.checked_add(extra).ok_or(GrpcError::AllocationFailed)?,
                            0,
                        );
                        out.copy_within(start..end, dest);
                    }
                    out[prefix..dest].copy_from_slice(encoded);
                }
            }
        }
        Ok(())
    }
}

fn append(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), GrpcError> {
    out.try_reserve(bytes.len())?;
    out.extend_from_slice(bytes);
    Ok(())
}

fn varint(mut value: u64, buf: &mut [u8; 10]) -> &[u8] {
    for (i, byte) in buf.iter_mut().enumerate() {
        *byte = (value & 0x7f) as u8;
        value >>= 7;
        if value == 0 {
            return &buf[..=i];
        }
        *byte |= 0x80;
    }
    buf
}

fn put_varint(out: &mut Vec<u8>, value: u64) -> Result<(), GrpcError> {
    append(out, varint(value, &mut [0; 10]))
}

fn put_delimited(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), GrpcError> {
    put_varint(out, bytes.len() as u64)?;
    append(out, bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn groups_preserve_nested_fields_and_parent_cursor() -> Result<(), GrpcError> {
        // Field 16 contains a varint and an empty group, then field 1 follows it.
        let wire = [0x83, 1, 8, 42, 0x13, 0x14, 0x84, 1, 8, 7];
        let message = ProtoMessage::decode(&wire)?;
        let Some(ProtoValue::Group(child)) = message.first_field(16) else {
            return Err(GrpcError::InvalidWireType);
        };
        assert_eq!(child.first_field(1), Some(&ProtoValue::Varint(42)));
        assert_eq!(
            child.first_field(2),
            Some(&ProtoValue::Group(ProtoMessage::default()))
        );
        assert_eq!(message.first_field(1), Some(&ProtoValue::Varint(7)));
        assert_eq!(message.try_to_bytes()?, wire);
        Ok(())
    }

    #[test]
    fn groups_enforce_depth_in_both_directions() -> Result<(), GrpcError> {
        let mut wire = [12; MAX_DEPTH * 2];
        wire[..MAX_DEPTH].fill(11);
        let message = ProtoMessage::decode(&wire)?;
        assert_eq!(message.try_to_bytes()?, wire);
        assert_eq!(
            ProtoMessage::decode(&[11; MAX_DEPTH + 1]),
            Err(GrpcError::DepthLimitExceeded)
        );
        let mut deeper = ProtoMessage::default();
        deeper.try_set_field(1, ProtoValue::Group(message))?;
        assert_eq!(deeper.try_to_bytes(), Err(GrpcError::DepthLimitExceeded));
        Ok(())
    }

    #[test]
    fn editing_preserves_repeated_fields_until_removed() -> Result<(), GrpcError> {
        let mut message = ProtoMessage::decode(&[8, 1, 16, 2, 8, 3])?;
        message.set_varint(1, 150);
        message.set_string(2, crate::copy_text("edited")?);
        let mut raw = Vec::new();
        raw.try_reserve_exact(1)?;
        raw.push(0xff);
        message.set_bytes(3, raw);
        message.set_varint(4, 0);
        assert_eq!(message.first_field(1), Some(&ProtoValue::Varint(150)));
        assert!(
            message
                .fields_by_number(1)
                .map(|f| f.value.as_u64())
                .eq([Some(150), Some(3)])
        );
        let wire = message.try_to_bytes()?;
        assert_eq!(
            wire,
            b"\x08\x96\x01\x12\x06edited\x08\x03\x1a\x01\xff\x20\x00"
        );
        let mut decoded = ProtoMessage::decode(&wire)?;
        assert_eq!(decoded, message);
        assert_eq!(decoded.remove_field(1), 2);
        assert_eq!(decoded.remove_field(1), 0);
        assert_eq!(decoded.first_field(1), None);
        assert_eq!(ProtoMessage::decode(&decoded.try_to_bytes()?)?, decoded);
        Ok(())
    }
}
