use super::*;
use Direction::{ClientToServer, ServerToClient};

fn frame(ws: &mut WsEngine) -> Result<Frame<'_>, WsError> {
    match ws.next_event()? {
        Some(WsEvent::Frame(frame)) => Ok(frame),
        _ => Err(WsError::ProtocolViolation),
    }
}

fn message(ws: &mut WsEngine) -> Result<Message<'_>, WsError> {
    match ws.next_event()? {
        Some(WsEvent::Message(message)) => Ok(message),
        _ => Err(WsError::ProtocolViolation),
    }
}

#[test]
fn large_frame_storage_is_released_when_drained() -> Result<(), WsError> {
    let mut ws = WsEngine::new(ServerToClient, WsConfig::default());
    let data = vec![42; 2 << 20];
    let mut wire = Vec::new();
    encode_server_frame(Opcode::Binary, true, false, &data, &mut wire)?;
    assert_eq!(ws.feed(&wire)?, wire.len());
    assert_eq!(frame(&mut ws)?.payload, data);
    assert!(ws.input.capacity() > SHRINK_THRESHOLD);
    assert_eq!(message(&mut ws)?.payload, data);
    assert_eq!(ws.next_event()?, None);
    assert_eq!((ws.cursor, ws.input.capacity()), (0, 0));
    ws.feed(b"\x81\x02ok")?;
    assert_eq!(frame(&mut ws)?.payload, b"ok");
    assert_eq!(message(&mut ws)?.payload, b"ok");
    Ok(())
}

#[test]
fn close_ends_direction_in_same_or_later_feed() -> Result<(), WsError> {
    for opcode in [
        Opcode::Text,
        Opcode::Binary,
        Opcode::Continuation,
        Opcode::Ping,
        Opcode::Pong,
        Opcode::Close,
    ] {
        for same_feed in [true, false] {
            let mut ws = WsEngine::new(ServerToClient, WsConfig::default());
            let trailing = [0x80 | opcode as u8, 0];
            ws.feed(b"\x02\x01a\x88\x00")?;
            if same_feed {
                ws.feed(&trailing)?;
            }
            assert_eq!(frame(&mut ws)?.opcode, Opcode::Binary);
            assert!(!ws.is_closed());
            assert_eq!(frame(&mut ws)?.opcode, Opcode::Close);
            assert!(ws.is_closed());
            if !same_feed {
                assert_eq!(ws.next_event()?, None);
                ws.feed(&trailing)?;
            }
            assert_eq!(ws.next_event(), Err(WsError::ProtocolViolation));
            assert_eq!(ws.feed(b""), Err(WsError::ProtocolViolation));
            assert_eq!(ws.stats().frames_decoded, 2);
            assert_eq!(ws.stats().messages_decoded, 0);
        }
    }
    Ok(())
}

#[test]
fn structured_close_round_trip() -> Result<(), WsError> {
    for (code, reason, payload) in [
        (None, "", b"".as_slice()),
        (Some(1000), "", b"\x03\xe8"),
        (Some(1001), "bye 👋", b"\x03\xe9bye \xf0\x9f\x91\x8b"),
    ] {
        for (direction, key) in [(ClientToServer, Some([1, 2, 3, 4])), (ServerToClient, None)] {
            let mut wire = Vec::new();
            encode_close_frame(code, reason, key, &mut wire)?;
            let mut ws = WsEngine::new(direction, WsConfig::default());
            ws.feed(&wire)?;
            let close = frame(&mut ws)?;
            assert_eq!(close.payload, payload);
            assert_eq!(close.close_info(), Some(Ok(CloseInfo { code, reason })));
            assert_eq!(
                Frame {
                    payload: &[1],
                    ..close
                }
                .close_info(),
                Some(Err(WsError::ProtocolViolation))
            );
            assert_eq!(
                Frame {
                    payload: b"\x03\xe8\xff",
                    ..close
                }
                .close_info(),
                Some(Err(WsError::InvalidUtf8))
            );
        }
    }
    let mut wire = vec![42];
    for (code, reason) in [
        (None, "no code"),
        (Some(1005), ""),
        (Some(1000), &"🦀".repeat(31)),
    ] {
        assert_eq!(
            encode_close_frame(code, reason, None, &mut wire),
            Err(WsError::ProtocolViolation)
        );
        assert_eq!(wire, [42]);
    }
    Ok(())
}

#[test]
fn masked_fragments_split_utf8_and_count_each_frame_once() -> Result<(), WsError> {
    let text = "a€🦀".as_bytes();
    let mut keys = (1u8..=4).map(|n| [n; 4]);
    let mut wire = Vec::new();
    assert_eq!(
        encode_fragmented_message(Opcode::Text, false, text, 2, || keys.next(), &mut wire)?,
        4
    );
    assert_eq!(keys.next(), None);
    for opcode in [Opcode::Ping, Opcode::Pong] {
        encode_client_frame(opcode, true, false, b"!", [7; 4], &mut wire)?;
    }
    encode_close_frame(Some(1000), "", Some([8; 4]), &mut wire)?;
    let mut ws = WsEngine::new(ClientToServer, WsConfig::default());
    assert_eq!(ws.feed(&wire)?, wire.len());
    assert_eq!(ws.stats(), WsStats::default());
    for (index, chunk) in text.chunks(2).enumerate() {
        let f = frame(&mut ws)?;
        assert_eq!(
            f.opcode,
            if index == 0 {
                Opcode::Text
            } else {
                Opcode::Continuation
            }
        );
        assert_eq!(f.fin, index == 3);
        assert!(f.masked);
        assert_eq!(f.payload, chunk);
        assert_eq!(f.close_info(), None);
    }
    assert_eq!(message(&mut ws)?.payload, text);
    for opcode in [Opcode::Ping, Opcode::Pong, Opcode::Close] {
        assert_eq!(frame(&mut ws)?.opcode, opcode);
    }
    assert_eq!(ws.next_event()?, None);
    assert_eq!(
        ws.stats(),
        WsStats {
            frames_decoded: 7,
            messages_decoded: 1,
            wire_bytes: wire.len() as u64,
            payload_bytes: 12,
            pings: 1,
            pongs: 1,
            close_received: true,
        }
    );
    Ok(())
}

#[test]
fn fragmentation_validates_before_writing_and_marks_only_first_rsv1() -> Result<(), WsError> {
    let mut wire = Vec::new();
    for (opcode, size, error) in [
        (Opcode::Ping, 1, WsError::ProtocolViolation),
        (Opcode::Continuation, 1, WsError::ProtocolViolation),
        (Opcode::Binary, 0, WsError::ProtocolViolation),
        (Opcode::Text, 1, WsError::InvalidUtf8),
    ] {
        assert_eq!(
            encode_fragmented_message(opcode, false, b"a\xff", size, || None, &mut wire),
            Err(error)
        );
        assert!(wire.is_empty());
    }
    assert_eq!(
        encode_fragmented_message(Opcode::Binary, false, b"", 1, || None, &mut wire)?,
        1
    );
    assert_eq!(
        encode_fragmented_message(Opcode::Text, true, b"\xffab", 2, || None, &mut wire)?,
        2
    );
    assert_eq!(wire, b"\x82\x00\x41\x02\xffa\x80\x01b");
    Ok(())
}

#[test]
fn lenient_mode_skips_payload_checks_but_keeps_frame_rules() -> Result<(), WsError> {
    let cfg = WsConfig {
        strict_validation: false,
        ..WsConfig::default()
    };
    let mut wire = Vec::new();
    encode_raw_frame(Opcode::Text, true, false, b"\xff", None, &mut wire)?;
    encode_raw_frame(Opcode::Text, false, false, b"\xff", None, &mut wire)?;
    encode_raw_frame(Opcode::Continuation, true, false, b"a", None, &mut wire)?;
    encode_raw_frame(Opcode::Close, true, false, b"\x03\xedbye", None, &mut wire)?;
    let mut ws = WsEngine::new(ServerToClient, cfg);
    ws.feed(&wire)?;
    assert_eq!(frame(&mut ws)?.payload, b"\xff");
    assert_eq!(message(&mut ws)?.payload, b"\xff");
    assert_eq!(frame(&mut ws)?.payload, b"\xff");
    assert_eq!(frame(&mut ws)?.payload, b"a");
    assert_eq!(message(&mut ws)?.payload, b"\xffa");
    assert_eq!(
        frame(&mut ws)?.close_info(),
        Some(Ok(CloseInfo {
            code: Some(1005),
            reason: "bye"
        }))
    );
    let mut ws = WsEngine::new(ServerToClient, cfg);
    ws.feed(b"\x09\x00")?;
    assert_eq!(ws.next_event(), Err(WsError::ProtocolViolation));
    assert_eq!(ws.stats(), WsStats::default());
    Ok(())
}
