use crate::{SseConfig, SseError, SseEvent, SseItem, SseParser, SseStats, items_to_wire_bytes};

fn inspector() -> SseParser {
    SseParser::with_config(SseConfig {
        emit_unterminated_on_eof: true,
        ..SseConfig::default()
    })
}

fn event(data: &str) -> SseItem {
    SseItem::Event(SseEvent {
        data: data.into(),
        ..SseEvent::default()
    })
}

#[test]
fn inspector_emits_done_once_and_keeps_reconnection_state_until_reset() -> Result<(), SseError> {
    let mut parser = inspector();
    let body = b"id: 42\nretry: 1250\ndata: [DONE]\n";
    assert!(parser.push_chunk(body)?.is_empty());
    assert_eq!(
        parser.flush_eof()?,
        [SseItem::Event(SseEvent {
            id: Some("42".into()),
            retry_ms: Some(1250),
            data: "[DONE]".into(),
            ..SseEvent::default()
        })]
    );
    assert!(parser.flush_eof()?.is_empty());
    assert_eq!(parser.last_event_id(), Some("42"));
    assert_eq!(parser.retry_ms(), Some(1250));
    assert_eq!(
        parser.stats(),
        SseStats {
            bytes_received: body.len() as u64,
            events_emitted: 1,
            comments_emitted: 0,
            had_unterminated_tail: true,
        }
    );

    parser.reset();
    assert_eq!(parser.stats(), SseStats::default());
    assert_eq!(parser.last_event_id(), None);
    assert_eq!(parser.retry_ms(), None);
    parser.push_chunk(b"data: next")?;
    assert_eq!(parser.flush_eof()?, [event("next")]);
    Ok(())
}

#[test]
fn strict_eof_discards_only_pending_fields_and_tracks_tail() -> Result<(), SseError> {
    let mut parser = SseParser::new();
    parser.push_chunk(b"id: keep\nretry: 30\nevent: old\ndata: discard\nid: partial")?;
    assert!(parser.flush_eof()?.is_empty());
    assert!(parser.stats().had_unterminated_tail);
    assert_eq!(parser.stats().events_emitted, 0);
    assert_eq!(parser.last_event_id(), Some("keep"));
    assert_eq!(parser.retry_ms(), Some(30));
    assert_eq!(
        parser.push_chunk(b"\xef\xbb\xbfdata: new\n\n")?,
        [SseItem::Event(SseEvent {
            id: Some("keep".into()),
            retry_ms: Some(30),
            data: "new".into(),
            ..SseEvent::default()
        })]
    );
    Ok(())
}

#[test]
fn inspector_finishes_utf8_and_emits_trailing_comment_before_event() -> Result<(), SseError> {
    let mut parser = inspector();
    let body = b"data: hello\r\n: bye \xf0\x9f\x8c";
    for byte in body.chunks(1) {
        assert!(parser.push_chunk(byte)?.is_empty());
    }
    assert_eq!(
        parser.flush_eof()?,
        [SseItem::Comment("bye \u{fffd}".into()), event("hello")]
    );
    assert_eq!(parser.stats().bytes_received, body.len() as u64);
    assert_eq!(parser.stats().comments_emitted, 1);
    assert_eq!(parser.stats().events_emitted, 1);

    parser.push_chunk(b"data: \xe2")?;
    assert_eq!(parser.flush_eof()?, [event("\u{fffd}")]);
    parser.push_chunk(b"data: end\r")?;
    assert_eq!(parser.flush_eof()?, [event("end")]);
    Ok(())
}

#[test]
fn eof_replacement_respects_limits_and_clears_failure() -> Result<(), SseError> {
    let mut parser = SseParser::with_config(SseConfig {
        max_line_bytes: 8,
        emit_unterminated_on_eof: true,
        ..SseConfig::default()
    });
    parser.push_chunk(b"id: a\ndata: \xf0\x9f")?;
    assert_eq!(parser.flush_eof(), Err(SseError::EventTooLarge));
    assert_eq!(parser.last_event_id(), Some("a"));
    assert_eq!(parser.stats().events_emitted, 0);
    assert_eq!(
        parser.push_chunk(b": ok\n")?,
        [SseItem::Comment("ok".into())]
    );
    Ok(())
}

#[test]
fn defaults_allow_large_json_frames_and_multiline_events() -> Result<(), SseError> {
    let payload = format!(r#"{{"blob":"{}"}}"#, "a".repeat(192 * 1024));
    let line = format!("data: {payload}\n");
    let mut parser = SseParser::new();
    parser.push_chunk(line.as_bytes())?;
    assert_eq!(parser.push_chunk(b"\n")?, [event(&payload)]);
    parser.push_chunk(line.repeat(3).as_bytes())?;
    assert_eq!(
        parser.push_chunk(b"\n")?,
        [event(&[payload.as_str(); 3].join("\n"))]
    );
    Ok(())
}

#[test]
fn recovery_discards_oversized_block_and_preserves_metadata() -> Result<(), SseError> {
    let mut parser = SseParser::with_limits(24, 16);
    parser.push_chunk(b"id: 8\nretry: 20\n\nevent: old\ndata: one\n")?;
    assert_eq!(
        parser.push_chunk(b"data: two\n\n"),
        Err(SseError::EventTooLarge)
    );
    parser.skip_oversized_event();
    assert_eq!(parser.last_event_id(), Some("8"));
    assert_eq!(parser.retry_ms(), Some(20));
    assert_eq!(
        parser.push_chunk(b"data: ok\n\n")?,
        [SseItem::Event(SseEvent {
            id: Some("8".into()),
            retry_ms: Some(20),
            data: "ok".into(),
            ..SseEvent::default()
        })]
    );
    assert!(parser.flush_eof()?.is_empty());
    assert!(!parser.stats().had_unterminated_tail);
    Ok(())
}

#[test]
fn stats_count_only_delivered_items_on_error() {
    let body = b": beat\ndata: ok\n\ndata: too long\n\n";
    let mut parser = SseParser::with_limits(100, 8);
    assert_eq!(parser.push_chunk(body), Err(SseError::EventTooLarge));
    assert_eq!(parser.stats().events_emitted, 0);
    assert_eq!(parser.stats().comments_emitted, 0);
    parser.skip_oversized_event();
    let mut seen = Vec::new();
    assert_eq!(
        parser.push_chunk_with(body, |item| seen.push(item)),
        Err(SseError::EventTooLarge)
    );
    assert_eq!(seen, [SseItem::Comment("beat".into()), event("ok")]);
    assert_eq!(
        parser.stats().bytes_received,
        (body.len() as u64).saturating_mul(2)
    );
    assert_eq!(parser.stats().events_emitted, 1);
    assert_eq!(parser.stats().comments_emitted, 1);
}

#[test]
fn batch_round_trips_mixed_items_in_order() -> Result<(), SseError> {
    let items = [
        SseItem::Comment(" keepalive".into()),
        event("a\nb\n"),
        SseItem::Comment(String::new()),
        SseItem::Event(SseEvent {
            id: Some("42".into()),
            event_type: Some("update".into()),
            retry_ms: Some(10),
            data: "🌍".into(),
        }),
        SseItem::Comment("end".into()),
    ];
    let mut parser = inspector();
    assert_eq!(parser.push_chunk(&items_to_wire_bytes(&items))?, items);
    assert!(parser.flush_eof()?.is_empty());
    assert!(!parser.stats().had_unterminated_tail);
    assert_eq!(parser.stats().comments_emitted, 3);
    assert_eq!(parser.stats().events_emitted, 2);
    Ok(())
}

#[test]
fn wire_helpers_sanitize_comments_and_omit_invalid_event_types() {
    for kind in ["", "bad\0type", "a\rdata: bad", "a\ndata: bad"] {
        let edited = SseEvent {
            event_type: Some(kind.into()),
            data: "ok".into(),
            ..SseEvent::default()
        };
        assert_eq!(edited.to_wire_bytes(), b"data: ok\n\n");
        let items = [
            SseItem::Comment("hi\0\r\ndata: bad".into()),
            SseItem::Event(edited),
        ];
        assert_eq!(items_to_wire_bytes(&items), b": hidata: bad\ndata: ok\n\n");
    }
}
