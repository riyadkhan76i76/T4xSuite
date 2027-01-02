import type { Exchange, HeaderPair } from './types';

export function methodColorHex(method: string): string {
  switch (method.toUpperCase()) {
    case 'GET':
      return '#76C182';
    case 'POST':
      return '#E0B170';
    case 'PUT':
      return '#5D83D4';
    case 'PATCH':
      return '#CE75A6';
    case 'DELETE':
      return '#CC5652';
    case 'HEAD':
      return '#C353D7';
    case 'OPTIONS':
      return '#C1B4E9';
    case 'CONNECT':
      return '#DBDBDB';
    case 'TRACE':
      return '#D9D9D9';
    default:
      return '#DADADA';
  }
}

export function statusColorHex(status: number): string {
  if (status >= 200 && status < 300) return '#76C182';
  if (status >= 300 && status < 400) return '#78B9E8';
  if (status >= 400 && status < 600) return '#CC5652';
  return '#C5D0DC';
}

export interface ParsedRawHttp {
  method: string;
  target: string;
  version: string;
  scheme: 'http' | 'https';
  host: string;
  url: string;
  headers: HeaderPair[];
  body: string;
}

function tokenizeShellArgs(input: string): string[] {
  const tokens: string[] = [];
  let cur = '';
  let inSingle = false;
  let inDouble = false;
  let escaping = false;

  const cleaned = input.replace(/\\\r?\n/g, ' ');
  for (let i = 0; i < cleaned.length; i++) {
    const ch = cleaned[i];
    if (escaping) {
      cur += ch;
      escaping = false;
      continue;
    }
    if (ch === '\\' && !inSingle) {
      escaping = true;
      continue;
    }
    if (ch === "'" && !inDouble) {
      inSingle = !inSingle;
      continue;
    }
    if (ch === '"' && !inSingle) {
      inDouble = !inDouble;
      continue;
    }
    if (/\s/.test(ch) && !inSingle && !inDouble) {
      if (cur.length > 0) {
        tokens.push(cur);
        cur = '';
      }
      continue;
    }
    cur += ch;
  }
  if (cur.length > 0) tokens.push(cur);
  return tokens;
}

export function convertCurlToRawHttp(input: string): { raw: string; scheme: 'http' | 'https' } | null {
  const trimmed = input.trim();
  if (!/^curl\s+/i.test(trimmed)) return null;
  const tokens = tokenizeShellArgs(trimmed).slice(1);
  let method = '';
  let url = '';
  const headers: string[] = [];
  let data = '';

  for (let i = 0; i < tokens.length; i++) {
    const t = tokens[i];
    if (t === '-X' || t === '--request') {
      method = (tokens[++i] ?? 'GET').toUpperCase();
    } else if (t === '-H' || t === '--header') {
      const h = tokens[++i];
      if (h) headers.push(h);
    } else if (t === '-d' || t === '--data' || t === '--data-raw' || t === '--data-binary') {
      data = tokens[++i] ?? '';
      if (!method) method = 'POST';
    } else if (t === '-I' || t === '--head') {
      method = 'HEAD';
    } else if (/^https?:\/\//i.test(t) && !url) {
      url = t;
    }
  }
  if (!url) return null;
  let parsedUrl: URL;
  try {
    parsedUrl = new URL(url);
  } catch {
    return null;
  }
  const scheme: 'http' | 'https' = parsedUrl.protocol === 'http:' ? 'http' : 'https';
  const hasHost = headers.some((h) => /^host\s*:/i.test(h));
  const lines = [
    `${method || 'GET'} ${parsedUrl.pathname || '/'}${parsedUrl.search || ''} HTTP/1.1`,
    ...(hasHost ? [] : [`Host: ${parsedUrl.host}`]),
    ...headers,
  ];
  if (data && !headers.some((h) => /^content-length\s*:/i.test(h))) {
    lines.push(`Content-Length: ${new TextEncoder().encode(data).length}`);
  }
  return { raw: `${lines.join('\n')}\n\n${data}`, scheme };
}

export function parseRawHttpRequest(raw: string, fallbackScheme: 'http' | 'https' = 'https'): ParsedRawHttp {
  const curlConverted = convertCurlToRawHttp(raw);
  const text = curlConverted ? curlConverted.raw : raw;
  const scheme = curlConverted ? curlConverted.scheme : fallbackScheme;

  const normalized = text.replace(/\r\n/g, '\n');
  const splitIdx = normalized.indexOf('\n\n');
  const head = splitIdx >= 0 ? normalized.slice(0, splitIdx) : normalized;
  const body = splitIdx >= 0 ? normalized.slice(splitIdx + 2) : '';
  const lines = head.split('\n').filter((l, i) => i === 0 || l.trim().length > 0);
  if (lines.length === 0 || !lines[0].trim()) {
    throw new Error('Request line is empty. Expected: METHOD /path HTTP/1.1');
  }
  const parts = lines[0].trim().split(/\s+/);
  if (parts.length < 2) {
    throw new Error('Invalid request line. Expected: METHOD /path HTTP/1.1');
  }
  const method = parts[0].toUpperCase();
  const target = parts[1];
  const version = parts[2] || 'HTTP/1.1';

  const headers: HeaderPair[] = [];
  let hostHeader = '';
  for (let i = 1; i < lines.length; i++) {
    const colon = lines[i].indexOf(':');
    if (colon <= 0) continue;
    const name = lines[i].slice(0, colon).trim();
    const value = lines[i].slice(colon + 1).trim();
    headers.push({ name, value });
    if (name.toLowerCase() === 'host') hostHeader = value;
  }

  let fullUrl = '';
  let finalScheme = scheme;
  let host = hostHeader;
  if (/^https?:\/\//i.test(target)) {
    const u = new URL(target);
    fullUrl = u.href;
    finalScheme = u.protocol === 'http:' ? 'http' : 'https';
    host = u.host;
  } else {
    if (!hostHeader) {
      throw new Error('Missing Host header. Add "Host: example.com" to your request.');
    }
    const cleanTarget = target.startsWith('/') ? target : `/${target}`;
    fullUrl = `${scheme}://${hostHeader}${cleanTarget}`;
    const u = new URL(fullUrl);
    fullUrl = u.href;
    host = u.host;
  }

  return { method, target, version, scheme: finalScheme, host, url: fullUrl, headers, body };
}

export function exchangeToRawRequest(ex: Exchange): string {
  const lines = [`${ex.method} ${ex.path} HTTP/1.1`];
  const hasHost = ex.requestHeaders.some((h) => h.name.toLowerCase() === 'host');
  if (!hasHost) lines.push(`Host: ${ex.host}`);
  for (const h of ex.requestHeaders) {
    if (h.name.startsWith(':')) continue;
    lines.push(`${h.name}: ${h.value}`);
  }
  return `${lines.join('\n')}\n\n${ex.requestBody || ''}`;
}

export function formatRawResponse(
  status: number,
  statusText: string,
  headers: HeaderPair[],
  body: string
): string {
  const head = [`HTTP/1.1 ${status}${statusText ? ' ' + statusText : ''}`, ...headers.map((h) => `${h.name}: ${h.value}`)].join('\n');
  return `${head}\n\n${body}`;
}

export function parseRawHttpResponse(
  raw: string,
  fallbackStatus = 200,
  fallbackStatusText = ''
): { status: number; statusText: string; headers: HeaderPair[]; body: string; contentType: string } {
  const normalized = raw.replace(/\r\n/g, '\n');
  const sepIdx = normalized.indexOf('\n\n');
  const headPart = sepIdx >= 0 ? normalized.slice(0, sepIdx) : normalized;
  const body = sepIdx >= 0 ? normalized.slice(sepIdx + 2) : '';
  const lines = headPart.split('\n');
  let status = fallbackStatus;
  let statusText = fallbackStatusText;
  let startLine = 0;

  if (lines.length > 0 && /^HTTP\/[\d.]+\s+(\d{3})/i.test(lines[0].trim())) {
    const m = lines[0].trim().match(/^HTTP\/[\d.]+\s+(\d{3})(?:\s+(.*))?$/i);
    if (m) {
      status = Number(m[1]) || fallbackStatus;
      statusText = (m[2] ?? '').trim();
    }
    startLine = 1;
  }

  const headers: HeaderPair[] = [];
  let contentType = '';
  for (let i = startLine; i < lines.length; i++) {
    const line = lines[i];
    const colon = line.indexOf(':');
    if (colon <= 0) continue;
    const name = line.slice(0, colon).trim();
    const value = line.slice(colon + 1).trim();
    if (!name) continue;
    headers.push({ name, value });
    if (name.toLowerCase() === 'content-type') contentType = value;
  }

  return { status, statusText, headers, body, contentType };
}

export function copyAsCurl(raw: string, scheme: 'http' | 'https'): string {
  const p = parseRawHttpRequest(raw, scheme);
  const q = (s: string) => `'${s.replace(/'/g, `'\"'\"'`)}'`;
  const parts = [`curl -X ${q(p.method)} ${q(p.url)}`, '  --globoff --path-as-is'];
  for (const h of p.headers) {
    const lower = h.name.toLowerCase();
    if (lower === 'host' || lower === 'content-length') continue;
    parts.push(`  -H ${q(`${h.name}: ${h.value}`)}`);
  }
  if (p.body) {
    parts.push(`  --data-raw ${q(p.body)}`);
  }
  return parts.join(' \\\n');
}

export function copyAsPython(raw: string, scheme: 'http' | 'https'): string {
  const p = parseRawHttpRequest(raw, scheme);
  const headerEntries = p.headers
    .filter((h) => !['content-length'].includes(h.name.toLowerCase()))
    .map((h) => `    ${JSON.stringify(h.name)}: ${JSON.stringify(h.value)},`)
    .join('\n');
  return `import requests\n\nresponse = requests.request(\n    ${JSON.stringify(p.method)},\n    ${JSON.stringify(p.url)},\n    headers={\n${headerEntries}\n    },\n    data=${JSON.stringify(p.body)},\n    timeout=30,\n    allow_redirects=False,\n)\nprint(response.status_code)\nprint(response.text)\n`;
}

export function prettyPrintBody(body: string, contentType: string): string {
  const ct = contentType.toLowerCase();
  const trimmed = body.trim();
  if (ct.includes('json') || trimmed.startsWith('{') || trimmed.startsWith('[')) {
    try {
      return JSON.stringify(JSON.parse(body), null, 2);
    } catch {
      return body;
    }
  }
  if (ct.includes('xml') || ct.includes('html') || trimmed.startsWith('<')) {
    return trimmed.replace(/></g, '>\n<');
  }
  return body;
}

export function toHexDump(text: string, maxBytes = 2048): string {
  const encoder = new TextEncoder();
  const bytes = encoder.encode(text).slice(0, maxBytes);
  const lines: string[] = [];
  for (let i = 0; i < bytes.length; i += 16) {
    const slice = bytes.slice(i, i + 16);
    const offset = i.toString(16).padStart(8, '0');
    const hexParts: string[] = [];
    let ascii = '';
    for (let j = 0; j < 16; j++) {
      if (j < slice.length) {
        hexParts.push(slice[j].toString(16).padStart(2, '0'));
        ascii += slice[j] >= 32 && slice[j] <= 126 ? String.fromCharCode(slice[j]) : '.';
      } else {
        hexParts.push('  ');
        ascii += ' ';
      }
    }
    lines.push(`${offset}  ${hexParts.slice(0, 8).join(' ')}  ${hexParts.slice(8).join(' ')}  |${ascii}|`);
  }
  if (encoder.encode(text).length > maxBytes) {
    lines.push(`... (truncated to first ${maxBytes} bytes)`);
  }
  return lines.join('\n');
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1048576) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1048576).toFixed(2)} MB`;
}
