use crate::{Direction, Opcode, SHRINK_THRESHOLD, WsError, frame::Header, reserve_bounded};

/// One complete data message. If `rsv1` is set, the host must decompress the
/// payload and check the resulting size and (for text) UTF-8 validity.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Message<'a> {
    pub direction: Direction,
    pub opcode: Opcode,
    pub rsv1: bool,
    pub payload: &'a [u8],
}

#[derive(Clone, Copy)]
pub(crate) struct Metadata {
    pub opcode: Opcode,
    pub rsv1: bool,
}

#[derive(Default)]
pub(crate) struct Assembler {
    active: Option<Metadata>,
    bytes: Vec<u8>,
    validated: usize,
}

impl Assembler {
    pub fn reset_idle_capacity(&mut self) {
        if self.active.is_none() && self.bytes.capacity() > SHRINK_THRESHOLD {
            self.bytes = Vec::new();
        }
    }

    /// Check ordering and cumulative length as soon as the length is known.
    pub fn check(&self, header: Header, limit: usize) -> Result<(), WsError> {
        if header.opcode.is_control() {
            return Ok(());
        }
        if (header.opcode == Opcode::Continuation) != self.active.is_some() {
            return Err(WsError::ProtocolViolation);
        }
        let previous = if self.active.is_some() {
            self.bytes.len()
        } else {
            0
        };
        if previous
            .checked_add(header.payload_len)
            .ok_or(WsError::PayloadTooLarge)?
            > limit
        {
            return Err(WsError::PayloadTooLarge);
        }
        Ok(())
    }

    pub fn accept(
        &mut self,
        header: Header,
        payload: &[u8],
        limit: usize,
        strict_validation: bool,
    ) -> Result<Option<Metadata>, WsError> {
        if header.opcode.is_control() {
            if header.opcode == Opcode::Close {
                // An interrupted message can no longer be completed.
                *self = Self::default();
            }
            return Ok(None);
        }
        let meta = match self.active {
            Some(meta) => meta,
            None => {
                let meta = Metadata {
                    opcode: header.opcode,
                    rsv1: header.rsv1,
                };
                if header.fin {
                    // Single-frame messages borrow their already validated frame.
                    return Ok(Some(meta));
                }
                self.bytes.clear();
                self.validated = 0;
                self.active = Some(meta);
                meta
            }
        };
        reserve_bounded(&mut self.bytes, payload.len(), limit)?;
        self.bytes.extend_from_slice(payload);
        if strict_validation && meta.opcode == Opcode::Text && !meta.rsv1 {
            // Only an incomplete code point can carry over to the next fragment.
            let suffix = self
                .bytes
                .get(self.validated..)
                .ok_or(WsError::ProtocolViolation)?;
            self.validated = match std::str::from_utf8(suffix) {
                Ok(_) => self.bytes.len(),
                Err(e) if !header.fin && e.error_len().is_none() => self
                    .validated
                    .checked_add(e.valid_up_to())
                    .ok_or(WsError::PayloadTooLarge)?,
                Err(_) => return Err(WsError::InvalidUtf8),
            };
        }
        if header.fin {
            Ok(self.active.take())
        } else {
            Ok(None)
        }
    }

    pub fn payload(&self) -> &[u8] {
        &self.bytes
    }
}

#[cfg(test)]
mod tests {
    use crate::{
        Direction, Opcode, SHRINK_THRESHOLD, WsConfig, WsEngine, WsError, WsEvent,
        encode_server_frame,
    };

    #[test]
    fn large_assembly_is_released_only_after_message_delivery() -> Result<(), WsError> {
        let mut ws = WsEngine::new(Direction::ServerToClient, WsConfig::default());
        let chunk = vec![42; 96 * 1024];
        let mut wire = Vec::new();
        encode_server_frame(Opcode::Binary, false, false, &chunk, &mut wire)?;
        assert_eq!(ws.feed(&wire)?, wire.len());
        assert!(matches!(ws.next_event()?, Some(WsEvent::Frame(_))));
        assert_eq!(ws.next_event()?, None);
        assert!(ws.assembler.bytes.capacity() > SHRINK_THRESHOLD);

        wire.clear();
        encode_server_frame(Opcode::Continuation, true, false, &chunk, &mut wire)?;
        encode_server_frame(Opcode::Ping, true, false, b"", &mut wire)?;
        assert_eq!(ws.feed(&wire)?, wire.len());
        assert!(matches!(ws.next_event()?, Some(WsEvent::Frame(_))));
        assert!(ws.assembler.bytes.capacity() >= 192 * 1024);
        let Some(WsEvent::Message(message)) = ws.next_event()? else {
            return Err(WsError::ProtocolViolation);
        };
        assert_eq!(message.payload, chunk.repeat(2));
        assert!(matches!(ws.next_event()?, Some(WsEvent::Frame(_))));
        assert_eq!(ws.assembler.bytes.capacity(), 0);
        Ok(())
    }
}
