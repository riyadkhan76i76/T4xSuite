//! Structured HTTP/1.1 heads. Each field-value octet maps to the Unicode
//! scalar with the same number, so even opaque obs-text round trips.
use crate::{
    H2Error::{self, ProtocolError},
    Header, Headers, Indexing,
};
use std::collections::HashSet;

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Http1Head {
    pub method: Option<String>,
    pub target: Option<String>,
    /// Transport metadata, absent for classic CONNECT and responses.
    pub scheme: Option<String>,
    /// RFC 8441 extended CONNECT protocol, for example `websocket`.
    pub protocol: Option<String>,
    pub status: Option<u16>,
    pub headers: Vec<(String, String)>,
    /// Preserve never-indexed instructions across translation and edits.
    pub never_index: HashSet<String>,
}

fn token(s: &[u8]) -> bool {
    !s.is_empty()
        && s.iter()
            .all(|b| b.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(b))
}
fn hop(name: &str) -> bool {
    matches!(
        name,
        "connection" | "proxy-connection" | "keep-alive" | "transfer-encoding" | "upgrade"
    )
}
fn text(b: &[u8]) -> Result<&str, H2Error> {
    std::str::from_utf8(b).map_err(|_| ProtocolError)
}
fn value_string(b: &[u8]) -> String {
    b.iter().copied().map(char::from).collect()
}
fn octets(s: &str) -> Result<Vec<u8>, H2Error> {
    s.chars()
        .map(|c| u8::try_from(c).map_err(|_| ProtocolError))
        .collect()
}

#[derive(Default)]
pub(crate) struct Meta<'a> {
    pub method: Option<&'a str>,
    protocol: Option<&'a str>,
    scheme: Option<&'a str>,
    path: Option<&'a str>,
    authority: Option<&'a str>,
    host: Option<&'a str>,
    pub status: Option<u16>,
    pub content_length: Option<u64>,
}

fn singleton<'a>(slot: &mut Option<&'a str>, value: &'a str) -> Result<(), H2Error> {
    if slot.replace(value).is_some() {
        return Err(ProtocolError);
    }
    Ok(())
}

fn valid_host(value: &str) -> bool {
    !value.is_empty()
        && value
            .bytes()
            .all(|b| b.is_ascii_graphic() && !b"/?#@,\\".contains(&b))
}

/// `request == None` infers the direction for standalone translation.
pub(crate) fn validate(
    fields: &[Header],
    request: Option<bool>,
    trailers: bool,
    strict: bool,
) -> Result<Meta<'_>, H2Error> {
    let mut m = Meta::default();
    let mut regular = false;
    let mut te = false;
    for h in fields {
        let name = text(&h.name)?;
        let v = h.value.as_slice();
        if v.iter().any(|&b| (b < 32 && b != 9) || b == 127) {
            return Err(ProtocolError);
        }
        if name.starts_with(':') {
            if trailers || regular {
                return Err(ProtocolError);
            }
            let val = text(v)?;
            match name {
                ":method" if token(v) => singleton(&mut m.method, val)?,
                ":protocol" if token(v) => singleton(&mut m.protocol, val)?,
                ":path"
                    if !v.is_empty()
                        && v.iter().all(u8::is_ascii_graphic)
                        && !val.contains('#') =>
                {
                    singleton(&mut m.path, val)?
                }
                ":authority" if valid_host(val) => singleton(&mut m.authority, val)?,
                ":scheme"
                    if v.first().is_some_and(u8::is_ascii_alphabetic)
                        && v.iter()
                            .all(|b| b.is_ascii_alphanumeric() || b"+-.".contains(b)) =>
                {
                    singleton(&mut m.scheme, val)?
                }
                ":status"
                    if m.status.is_none() && v.len() == 3 && v.iter().all(u8::is_ascii_digit) =>
                {
                    let code = val.parse().map_err(|_| ProtocolError)?;
                    if !(100..=599).contains(&code) || code == 101 {
                        return Err(ProtocolError);
                    }
                    m.status = Some(code);
                }
                _ => return Err(ProtocolError),
            }
            continue;
        }
        regular = true;
        if !token(&h.name)
            || h.name.iter().any(u8::is_ascii_uppercase)
            || (strict && request.is_some() && hop(name))
        {
            return Err(ProtocolError);
        }
        // Parse regular fields without surrounding OWS but keep the wire bytes for events.
        let trimmed = v.trim_ascii();
        if strict && trimmed.len() != v.len() {
            return Err(ProtocolError);
        }
        let v = trimmed;
        match name {
            "host" => {
                let host = text(v)?;
                if trailers || !valid_host(host) {
                    return Err(ProtocolError);
                }
                singleton(&mut m.host, host)?;
            }
            "content-length" => {
                if trailers
                    || m.content_length.is_some()
                    || v.is_empty()
                    || !v.iter().all(u8::is_ascii_digit)
                {
                    return Err(ProtocolError);
                }
                m.content_length = Some(text(v)?.parse().map_err(|_| ProtocolError)?);
            }
            "te" => {
                if trailers || !v.eq_ignore_ascii_case(b"trailers") {
                    return Err(ProtocolError);
                }
                te = true;
            }
            _ => (),
        }
    }
    if trailers {
        return Ok(m);
    }
    if m.status.is_some() {
        if request == Some(true)
            || m.method.is_some()
            || m.protocol.is_some()
            || m.scheme.is_some()
            || m.path.is_some()
            || m.authority.is_some()
            || te
        {
            return Err(ProtocolError);
        }
        if m.status.is_some_and(|s| s < 200 || s == 204) && m.content_length.is_some() {
            return Err(ProtocolError);
        }
    } else {
        let method = m.method.ok_or(ProtocolError)?;
        if request == Some(false)
            || m.host
                .zip(m.authority)
                .is_some_and(|(a, b)| !a.eq_ignore_ascii_case(b))
        {
            return Err(ProtocolError);
        }
        if method == "CONNECT" && m.protocol.is_none() {
            if m.authority.is_none() || m.scheme.is_some() || m.path.is_some() {
                return Err(ProtocolError);
            }
        } else {
            let path = m.path.ok_or(ProtocolError)?;
            if m.scheme.is_none()
                || m.authority.or(m.host).is_none()
                || (m.protocol.is_some() && (method != "CONNECT" || m.authority.is_none()))
                || !(path.starts_with('/') || (method == "OPTIONS" && path == "*"))
            {
                return Err(ProtocolError);
            }
        }
    }
    Ok(m)
}

fn connection_options<'a>(
    values: impl Iterator<Item = &'a str>,
) -> Result<HashSet<String>, H2Error> {
    let mut names = HashSet::new();
    for value in values {
        for name in value.split(',').map(str::trim) {
            if name.is_empty() {
                continue;
            }
            if !token(name.as_bytes())
                || name.eq_ignore_ascii_case("host")
                || name.eq_ignore_ascii_case("content-length")
            {
                return Err(ProtocolError);
            }
            names.insert(name.to_ascii_lowercase());
        }
    }
    Ok(names)
}

pub fn h2_headers_to_http1(fields: &[Header]) -> Result<Http1Head, H2Error> {
    let m = validate(fields, None, false, true)?;
    let options = connection_options(
        fields
            .iter()
            .filter(|h| h.name == b"connection")
            .map(|h| text(&h.value))
            .collect::<Result<Vec<_>, _>>()?
            .into_iter(),
    )?;
    let mut head = Http1Head {
        method: m.method.map(str::to_owned),
        protocol: m.protocol.map(str::to_owned),
        scheme: m.scheme.map(str::to_owned),
        target: m.path.or(m.authority).map(str::to_owned),
        status: m.status,
        ..Default::default()
    };
    if let Some(authority) = m.authority {
        head.headers.push(("Host".into(), authority.into()));
    }
    let mut cookie: Option<usize> = None;
    for field in fields {
        let name = text(&field.name)?;
        if field.indexing == Indexing::Never {
            head.never_index.insert(name.into());
        }
        if name.starts_with(':')
            || hop(name)
            || options.contains(name)
            || (name == "host" && m.authority.is_some())
        {
            continue;
        }
        let value = value_string(&field.value);
        if name == "cookie" {
            if let Some(i) = cookie {
                let combined = &mut head.headers[i].1;
                combined.push_str("; ");
                combined.push_str(&value);
                continue;
            }
            cookie = Some(head.headers.len());
        }
        head.headers
            .push((if name == "host" { "Host" } else { name }.into(), value));
    }
    Ok(head)
}

pub fn http1_to_h2_headers(head: &Http1Head) -> Result<Headers, H2Error> {
    convert(head, false)
}

/// Preserve regular field order, duplicates, cookies and connection-specific fields
/// for inspection. Request Host becomes :authority and field names are lowercased.
pub fn http1_to_h2_headers_raw(head: &Http1Head) -> Result<Headers, H2Error> {
    convert(head, true)
}

fn convert(head: &Http1Head, raw: bool) -> Result<Headers, H2Error> {
    let mut fields = Vec::new();
    let options = if raw {
        HashSet::new()
    } else {
        connection_options(
            head.headers
                .iter()
                .filter(|(n, _)| n.eq_ignore_ascii_case("connection"))
                .map(|(_, v)| v.as_str()),
        )?
    };
    let request = head.status.is_none();
    if let Some(status) = head.status {
        if head.method.is_some()
            || head.target.is_some()
            || head.scheme.is_some()
            || head.protocol.is_some()
        {
            return Err(ProtocolError);
        }
        fields.push(Header::new(":status", status.to_string()));
    } else {
        let method = head.method.as_deref().ok_or(ProtocolError)?;
        let target = head.target.as_deref().ok_or(ProtocolError)?;
        let mut hosts = head
            .headers
            .iter()
            .filter(|(n, _)| n.eq_ignore_ascii_case("host"));
        let host = &hosts.next().ok_or(ProtocolError)?.1;
        if hosts.next().is_some() {
            return Err(ProtocolError);
        }
        fields.push(Header::new(":method", method));
        if method == "CONNECT" && head.protocol.is_none() {
            if !target.eq_ignore_ascii_case(host) || head.scheme.is_some() {
                return Err(ProtocolError);
            }
            fields.push(Header::new(":authority", target));
        } else {
            if let Some(protocol) = &head.protocol {
                fields.push(Header::new(":protocol", protocol));
            }
            fields.push(Header::new(
                ":scheme",
                head.scheme.as_deref().ok_or(ProtocolError)?,
            ));
            fields.push(Header::new(":authority", host));
            fields.push(Header::new(":path", target));
        }
    }
    for (n, v) in &head.headers {
        if !raw && !token(n.as_bytes()) {
            return Err(ProtocolError);
        }
        let name = n.to_ascii_lowercase();
        if (request && name == "host")
            || (!raw
                && (hop(&name)
                    || options.contains(&name)
                    || (name == "te" && (!request || !v.eq_ignore_ascii_case("trailers")))))
        {
            continue;
        }
        if !raw && name == "cookie" {
            for crumb in v.split("; ") {
                fields.push(Header::new(&name, octets(crumb)?));
            }
        } else {
            fields.push(Header::new(name, octets(v)?));
        }
    }
    for field in &mut fields {
        let name = text(&field.name)?;
        if head.never_index.contains(name)
            || (name == ":authority" && head.never_index.contains("host"))
        {
            field.indexing = Indexing::Never;
        }
    }
    if !raw {
        validate(&fields, Some(request), false, true)?;
    }
    Ok(fields)
}
