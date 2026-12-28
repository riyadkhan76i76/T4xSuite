use super::*;
use crate::{
    Http1Head, Indexing, h2_headers_to_http1, http1_to_h2_headers, http1_to_h2_headers_raw,
};

fn request() -> Headers {
    vec![
        Header::new(":method", "GET"),
        Header::new(":scheme", "https"),
        Header::new(":authority", "example.org"),
        Header::new(":path", "/"),
    ]
}

fn pair(client: Config, server: Config) -> Result<(Connection, Connection), H2Error> {
    let mut c = Connection::new(Role::Client, client)?;
    let mut s = Connection::new(Role::Server, server)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    c.recv_bytes(&s.take_outbound_bytes())?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    Ok((c, s))
}

fn next_frame<'a>(wire: &mut &'a [u8]) -> Result<Frame<'a>, H2Error> {
    let (frame, used) = Frame::parse(wire, MAX_FRAME)?.ok_or(FrameSizeError)?;
    *wire = wire.get(used..).ok_or(FrameSizeError)?;
    Ok(frame)
}

fn check_credit(wire: &mut &[u8], expected: u32) -> Result<(), H2Error> {
    let frame = next_frame(wire)?;
    assert_eq!(
        (frame.stream_id, frame.body()?),
        (0, Body::WindowUpdate(expected))
    );
    Ok(())
}

#[test]
fn reset_and_late_padded_data_return_credit_once() -> Result<(), H2Error> {
    let (mut c, mut s) = pair(Config::default(), Config::default())?;
    let initial = s.recv;
    c.send_headers(1, &request(), false)?;
    c.send_data(1, b"abcdef", false)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    s.consume_window(1, 2)?;
    s.take_outbound_bytes();
    assert_eq!(s.recv, initial.saturating_sub(4));
    s.send_rst_stream(1, 8)?;
    assert_eq!(s.recv, initial);
    assert!(s.debt.is_empty());
    let output = s.take_outbound_bytes();
    let mut wire = output.as_slice();
    check_credit(&mut wire, 4)?;
    assert_eq!(next_frame(&mut wire)?.body()?, Body::Reset(8));
    assert!(wire.is_empty());

    let mut late = Vec::new();
    write(&mut late, DATA, PADDED, 1, b"\x02late\0\0");
    write(&mut late, DATA, END_STREAM, 1, &[]);
    s.recv_bytes(&late)?;
    assert_eq!(s.recv, initial);
    assert!(s.debt.is_empty());
    assert_eq!(
        s.events.back(),
        Some(&H2Event::DiscardedData {
            stream_id: 1,
            flow_len: 7
        })
    );
    let output = s.take_outbound_bytes();
    let mut wire = output.as_slice();
    check_credit(&mut wire, 7)?;
    assert!(wire.is_empty());
    s.consume_window(1, 4)?;
    assert!(s.take_outbound_bytes().is_empty());
    assert_eq!(s.recv, initial);
    Ok(())
}

#[test]
fn invalid_data_refunds_current_frame_and_earlier_debt() -> Result<(), H2Error> {
    let (mut c, mut s) = pair(Config::default(), Config::default())?;
    let initial = s.recv;
    let mut fields = request();
    fields.push(Header::new("content-length", "3"));
    c.send_headers(1, &fields, false)?;
    c.send_data(1, b"a", false)?;
    let mut input = c.take_outbound_bytes();
    write(&mut input, DATA, END_STREAM, 1, b"bcd");
    s.recv_bytes(&input)?;
    assert_eq!(s.recv, initial);
    assert!(s.debt.is_empty());
    let output = s.take_outbound_bytes();
    let mut wire = output.as_slice();
    check_credit(&mut wire, 3)?;
    check_credit(&mut wire, 1)?;
    assert_eq!(
        next_frame(&mut wire)?.body()?,
        Body::Reset(ProtocolError.code())
    );
    assert!(wire.is_empty());
    Ok(())
}

#[test]
fn zero_update_on_closed_stream_is_a_connection_error() -> Result<(), H2Error> {
    let (mut c, _) = pair(Config::default(), Config::default())?;
    c.send_headers(1, &request(), true)?;
    c.send_rst_stream(1, 8)?;
    c.take_outbound_bytes();
    let mut input = Vec::new();
    write(&mut input, WINDOW_UPDATE, 0, 1, &0u32.to_be_bytes());
    assert_eq!(c.recv_bytes(&input), Err(ProtocolError));
    assert_eq!(
        next_frame(&mut c.take_outbound_bytes().as_slice())?.kind,
        GOAWAY
    );
    Ok(())
}

#[test]
fn websocket_connect_round_trips_and_keeps_the_tunnel_open() -> Result<(), H2Error> {
    let fields = vec![
        Header::new(":method", "CONNECT"),
        Header::new(":protocol", "websocket"),
        Header::new(":scheme", "https"),
        Header::new(":authority", "example.org"),
        Header::new(":path", "/chat"),
    ];
    let head = h2_headers_to_http1(&fields)?;
    assert_eq!(head.protocol.as_deref(), Some("websocket"));
    assert_eq!(head.target.as_deref(), Some("/chat"));
    let converted = http1_to_h2_headers(&head)?;
    assert_eq!(converted, fields);
    let (mut c, mut s) = pair(Config::default(), Config::default())?;
    assert!(c.peer_enable_connect_protocol());
    c.send_headers(1, &converted, false)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    assert_eq!(
        s.poll_event(),
        Some(H2Event::RequestHeaders {
            stream_id: 1,
            headers: fields.clone()
        })
    );
    s.send_headers(1, &[Header::new(":status", "200")], false)?;
    s.send_data(1, b"hello", false)?;
    c.recv_bytes(&s.take_outbound_bytes())?;
    assert_eq!(c.stream_state(1), StreamState::Open);
    for missing in [":scheme", ":authority", ":path", ":protocol"] {
        let mut invalid = fields.clone();
        invalid.retain(|h| h.name != missing.as_bytes());
        assert_eq!(h2_headers_to_http1(&invalid), Err(ProtocolError));
    }
    let mut invalid = head;
    invalid.protocol = Some("bad token".into());
    assert_eq!(http1_to_h2_headers(&invalid), Err(ProtocolError));
    invalid.protocol = Some("websocket".into());
    invalid.method = Some("GET".into());
    assert_eq!(http1_to_h2_headers(&invalid), Err(ProtocolError));
    Ok(())
}

#[test]
fn extended_connect_requires_a_valid_monotonic_peer_setting() -> Result<(), H2Error> {
    let mut c = Connection::new(Role::Client, Config::default())?;
    assert!(!c.peer_enable_connect_protocol());
    let mut settings = Vec::new();
    write(&mut settings, SETTINGS, 0, 0, &[0, 8, 0, 0, 0, 2]);
    assert_eq!(c.recv_bytes(&settings), Err(ProtocolError));

    let (mut c, _) = pair(Config::default(), Config::default())?;
    settings.clear();
    write(&mut settings, SETTINGS, 0, 0, &[0, 8, 0, 0, 0, 0]);
    assert_eq!(c.recv_bytes(&settings), Err(ProtocolError));
    Ok(())
}

#[test]
fn peer_frame_limit_applies_to_direct_and_queued_data() -> Result<(), H2Error> {
    let server = Config {
        max_frame_size: 32_768,
        initial_window_size: 32_768,
        ..Config::default()
    };
    let (mut c, mut s) = pair(Config::default(), server)?;
    c.send_headers(1, &request(), false)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    c.send_data(1, &vec![42; 65_536], true)?;
    assert_eq!(c.pending_bytes(), 32_768);
    let first = c.take_outbound_bytes();
    let mut wire = first.as_slice();
    let direct = next_frame(&mut wire)?;
    assert_eq!(
        (direct.kind, direct.flags, direct.payload.len()),
        (DATA, 0, 32_768)
    );
    assert!(wire.is_empty());
    for chunk in first.chunks(101) {
        s.recv_bytes(chunk)?;
    }
    s.consume_window(1, 32_768)?;
    c.recv_bytes(&s.take_outbound_bytes())?;
    let second = c.take_outbound_bytes();
    let mut wire = second.as_slice();
    let queued = next_frame(&mut wire)?;
    assert_eq!(
        (queued.kind, queued.flags, queued.payload.len()),
        (DATA, END_STREAM, 32_768)
    );
    assert!(wire.is_empty());
    s.recv_bytes(&second)?;
    assert_eq!(s.stream_state(1), StreamState::HalfClosedRemote);
    Ok(())
}

#[test]
fn push_prefix_counts_toward_peer_frame_limit() -> Result<(), H2Error> {
    let client = Config {
        max_frame_size: 32_768,
        enable_push: true,
        ..Config::default()
    };
    let (mut c, mut s) = pair(client, Config::default())?;
    c.send_headers(1, &request(), true)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    let mut fields = request();
    fields.push(Header::new("x-large", vec![b'Z'; 40_000]));
    s.send_push_promise(1, 2, &fields)?;
    let output = s.take_outbound_bytes();
    let mut wire = output.as_slice();
    let first = next_frame(&mut wire)?;
    assert_eq!(
        (first.kind, first.flags, first.payload.len()),
        (PUSH_PROMISE, 0, 32_768)
    );
    let last = next_frame(&mut wire)?;
    assert_eq!((last.kind, last.flags), (CONTINUATION, END_HEADERS));
    assert!(wire.is_empty());
    c.recv_bytes(&output)?;
    assert_eq!(
        c.poll_event(),
        Some(H2Event::PushPromise {
            stream_id: 1,
            promised_id: 2,
            headers: fields
        })
    );
    Ok(())
}

#[test]
fn proxy_settings_and_raw_response_preserve_wire_values() -> Result<(), H2Error> {
    let config = Config {
        strict_validation: false,
        initial_window_size: 1_048_576,
        max_frame_size: 32_768,
        ..Config::default()
    };
    let mut c = Connection::new(Role::Client, config)?;
    let mut s = Connection::new(Role::Server, config)?;
    let output = c.take_outbound_bytes();
    let mut wire = output.strip_prefix(PREFACE).ok_or(ProtocolError)?;
    let settings = next_frame(&mut wire)?;
    assert_eq!(settings.kind, SETTINGS);
    let entries = settings.payload.as_chunks::<6>().0;
    assert!(entries.contains(&[0, 4, 0, 16, 0, 0]));
    assert!(entries.contains(&[0, 5, 0, 0, 128, 0]));
    check_credit(&mut wire, 983_041)?;
    assert!(wire.is_empty());
    s.recv_bytes(&output)?;
    c.recv_bytes(&s.take_outbound_bytes())?;
    c.send_headers(1, &request(), true)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    assert_eq!(s.recv, 1_048_576);
    assert_eq!(s.streams.get(&1).map(|stream| stream.recv), Some(1_048_576));
    let head = Http1Head {
        status: Some(200),
        headers: vec![
            ("X-Debug".into(), "\tfirst  ".into()),
            ("Connection".into(), "keep-alive, x-debug".into()),
            ("Keep-Alive".into(), "timeout=5".into()),
            ("Cookie".into(), "a=1; b=2".into()),
            ("X-Debug".into(), "second\t".into()),
            ("Content-Length".into(), " 0\t".into()),
        ],
        never_index: ["x-debug".into()].into(),
        ..Default::default()
    };
    let fields = http1_to_h2_headers_raw(&head)?;
    assert_eq!(
        fields,
        vec![
            Header::new(":status", "200"),
            Header::new("x-debug", "\tfirst  ").with_indexing(Indexing::Never),
            Header::new("connection", "keep-alive, x-debug"),
            Header::new("keep-alive", "timeout=5"),
            Header::new("cookie", "a=1; b=2"),
            Header::new("x-debug", "second\t").with_indexing(Indexing::Never),
            Header::new("content-length", " 0\t"),
        ]
    );
    assert!(matches!(
        validate(&fields, Some(false), false, true),
        Err(ProtocolError)
    ));
    s.send_headers(1, &fields, true)?;
    c.recv_bytes(&s.take_outbound_bytes())?;
    assert_eq!(
        c.poll_event(),
        Some(H2Event::ResponseHeaders {
            stream_id: 1,
            headers: fields
        })
    );
    assert_eq!(c.poll_event(), Some(H2Event::ResponseEnd { stream_id: 1 }));
    Ok(())
}

#[test]
fn proxy_normalizes_only_the_zero_length_on_inbound_204() -> Result<(), H2Error> {
    let config = Config {
        strict_validation: false,
        ..Config::default()
    };
    let (mut c, mut s) = pair(config, config)?;
    let mut fields = vec![
        Header::new(":status", "204"),
        Header::new("content-length", "0"),
        Header::new("cross-origin-resource-policy", "cross-origin"),
        Header::new("date", "Fri, 25 Dec 2026 20:43:21 GMT"),
        Header::new(
            "alt-svc",
            r#"h3=":443"; ma=2592000,h3-29=":443"; ma=2592000"#,
        ),
    ];
    c.send_headers(1, &request(), true)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    assert_eq!(s.send_headers(1, &fields, true), Err(ProtocolError));
    assert_eq!(h2_headers_to_http1(&fields), Err(ProtocolError));
    // Encode the origin's wire block directly, bypassing outgoing validation.
    let mut wire = Vec::new();
    let block = s.encoder.encode(&fields);
    write(&mut wire, HEADERS, END_HEADERS | END_STREAM, 1, &block);
    c.recv_bytes(&wire)?;
    let Some(H2Event::ResponseHeaders {
        stream_id: 1,
        headers,
    }) = c.poll_event()
    else {
        return Err(ProtocolError);
    };
    fields.remove(1);
    assert_eq!(headers, fields);
    assert_eq!(h2_headers_to_http1(&headers)?.status, Some(204));
    assert_eq!(c.poll_event(), Some(H2Event::ResponseEnd { stream_id: 1 }));
    assert_eq!(c.poll_event(), None);
    assert!(c.take_outbound_bytes().is_empty());

    // Reuse the connection and the HPACK table for the next response.
    c.send_headers(3, &request(), true)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    s.send_headers(3, &fields, true)?;
    c.recv_bytes(&s.take_outbound_bytes())?;
    assert_eq!(
        c.poll_event(),
        Some(H2Event::ResponseHeaders {
            stream_id: 3,
            headers: fields
        })
    );
    assert_eq!(c.poll_event(), Some(H2Event::ResponseEnd { stream_id: 3 }));
    Ok(())
}

#[test]
fn invalid_bodyless_lengths_still_reset_the_stream() -> Result<(), H2Error> {
    fn check_reset(
        config: Config,
        fields: Headers,
        trailers: bool,
        end: bool,
    ) -> Result<(), H2Error> {
        let (mut c, mut s) = pair(config, Config::default())?;
        c.send_headers(1, &request(), true)?;
        s.recv_bytes(&c.take_outbound_bytes())?;
        if trailers {
            s.send_headers(1, &[Header::new(":status", "200")], false)?;
            c.recv_bytes(&s.take_outbound_bytes())?;
            assert!(matches!(
                c.poll_event(),
                Some(H2Event::ResponseHeaders { .. })
            ));
        }
        s.emit_headers(1, &fields, end, None);
        c.recv_bytes(&s.take_outbound_bytes())?;
        assert_eq!(
            c.poll_event(),
            Some(H2Event::StreamReset {
                stream_id: 1,
                error_code: ProtocolError.code()
            }),
            "{fields:?}"
        );
        assert_eq!(c.poll_event(), None);
        assert_eq!(
            next_frame(&mut c.take_outbound_bytes().as_slice())?.body()?,
            Body::Reset(ProtocolError.code())
        );
        Ok(())
    }

    let proxy = Config {
        strict_validation: false,
        ..Config::default()
    };
    let status = || Header::new(":status", "204");
    let length = |value: &str| Header::new("content-length", value);
    for fields in [
        vec![status(), length("7")],
        vec![status(), length("00")],
        vec![status(), length("abc")],
        vec![status(), length(" 0")],
        vec![status(), length("0"), length("0")],
        vec![status(), length("0"), length("7")],
        vec![status(), status(), length("0")],
        vec![length("0"), status()],
        vec![status(), Header::new("Content-Length", "0")],
    ] {
        check_reset(proxy, fields, false, true)?;
    }
    let interim = vec![Header::new(":status", "103"), length("0")];
    check_reset(proxy, interim, false, false)?;
    check_reset(proxy, vec![length("0")], true, true)?;
    check_reset(Config::default(), vec![status(), length("0")], false, true)
}

#[test]
fn disabled_decoder_table_stays_empty_before_ack() -> Result<(), H2Error> {
    let mut s = Connection::new(
        Role::Server,
        Config {
            header_table_size: 0,
            ..Config::default()
        },
    )?;
    let mut c = Connection::new(Role::Client, Config::default())?;
    c.send_headers(1, &request(), true)?;
    s.recv_bytes(&c.take_outbound_bytes())?;
    assert!(matches!(
        s.poll_event(),
        Some(H2Event::RequestHeaders { .. })
    ));
    assert!(!s.acknowledged);
    assert_eq!(s.decoder.table_bytes(), 0);
    Ok(())
}

#[test]
fn peer_max_concurrent_streams_tracks_omitted_positive_zero_and_max() -> Result<(), H2Error> {
    let mut c = Connection::new(Role::Client, Config::default())?;
    assert_eq!(c.peer_max_concurrent_streams(), None);
    assert!(c.can_open(true));

    let mut settings = Vec::new();
    write(&mut settings, SETTINGS, 0, 0, &[0, 3, 0, 0, 0, 7]);
    c.recv_bytes(&settings)?;
    assert_eq!(c.peer_max_concurrent_streams(), Some(7));
    assert!(c.can_open(true));

    settings.clear();
    write(&mut settings, SETTINGS, 0, 0, &[0, 3, 0, 0, 0, 0]);
    c.recv_bytes(&settings)?;
    assert_eq!(c.peer_max_concurrent_streams(), Some(0));
    assert!(!c.can_open(true));
    assert_eq!(c.send_headers(1, &request(), true), Err(RefusedStream));

    settings.clear();
    write(&mut settings, SETTINGS, 0, 0, &[0, 3, 0xff, 0xff, 0xff, 0xff]);
    c.recv_bytes(&settings)?;
    assert_eq!(c.peer_max_concurrent_streams(), Some(u32::MAX));
    assert!(c.can_open(true));
    assert!(c.send_headers(1, &request(), true).is_ok());
    Ok(())
}

#[test]
fn receive_limit_bounds_and_rfc_defaults() -> Result<(), H2Error> {
    for (initial_window_size, max_frame_size) in [
        (0, 16_383),
        (0, 16_777_216),
        (0x8000_0000, DEFAULT_MAX_FRAME),
    ] {
        let config = Config {
            initial_window_size,
            max_frame_size,
            ..Config::default()
        };
        assert!(matches!(
            Connection::new(Role::Server, config),
            Err(InvalidConfig)
        ));
    }
    let config = Config {
        initial_window_size: 65_535,
        ..Config::default()
    };
    let output = Connection::new(Role::Server, config)?.take_outbound_bytes();
    let mut wire = output.as_slice();
    let settings = next_frame(&mut wire)?;
    assert!(
        settings
            .payload
            .as_chunks::<6>()
            .0
            .iter()
            .all(|[_, key, ..]| !matches!(key, 4 | 5))
    );
    assert!(wire.is_empty());
    Ok(())
}
