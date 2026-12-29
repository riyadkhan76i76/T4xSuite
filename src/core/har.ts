import type { Exchange, Finding, HeaderPair, RuleDefinition, RuleId } from './types';

export const RULES: Record<RuleId, RuleDefinition> = {
  HSTS: {
    id: 'HSTS',
    title: 'HSTS not observed',
    severity: 'Low',
    action:
      'For HTTPS-only hosts, verify a positive max-age on Strict-Transport-Security. Review subdomain readiness before adding includeSubDomains.',
  },
  CSP: {
    id: 'CSP',
    title: 'Enforced CSP not observed',
    severity: 'Low',
    action:
      "Review the HTML document's Content-Security-Policy. A report-only header does not enforce a policy.",
  },
  FRAME: {
    id: 'FRAME',
    title: 'Framing policy not observed',
    severity: 'Low',
    action:
      'Confirm which sites should be allowed to frame this page. Consider CSP frame-ancestors, or a suitable X-Frame-Options policy for legacy clients.',
  },
  COOKIE_SECURE: {
    id: 'COOKIE_SECURE',
    title: 'Cookie without Secure',
    severity: 'Low',
    action: 'For cookies intended only for HTTPS, set the Secure attribute.',
  },
  COOKIE_HTTP_ONLY: {
    id: 'COOKIE_HTTP_ONLY',
    title: 'Cookie without HttpOnly',
    severity: 'Info',
    action: 'For cookies that do not need script access, set HttpOnly.',
  },
  COOKIE_SAME_SITE: {
    id: 'COOKIE_SAME_SITE',
    title: 'Cookie without recognized SameSite',
    severity: 'Info',
    action:
      'Choose an explicit SameSite mode that fits the application. Modern browser defaults and exceptions vary.',
  },
};

const RULE_ORDER: RuleId[] = [
  'HSTS',
  'CSP',
  'FRAME',
  'COOKIE_SECURE',
  'COOKIE_HTTP_ONLY',
  'COOKIE_SAME_SITE',
];

const HSTS_AGE_RE = /^max-age\s*=\s*(\d+)$/i;
const MIME_RE = /^[a-z0-9!#$&^_.+-]{1,40}\/[a-z0-9!#$&^_.+-]{1,60}$/;

export function hasPositiveAge(value: string): boolean {
  return value.split(';').some((directive) => {
    const trimmed = directive.trim();
    if (trimmed.length > 64) return false;
    const match = HSTS_AGE_RE.exec(trimmed);
    return Boolean(match && /[1-9]/.test(match[1]));
  });
}

export function frameValue(value: string): string | null {
  const upper = value.trim().toUpperCase();
  return upper === 'DENY' || upper === 'SAMEORIGIN' ? upper : null;
}

export function extractMime(value: string): string {
  const raw = value.split(';')[0]?.trim().toLowerCase() ?? '';
  return MIME_RE.test(raw) ? raw : '';
}

export function summarizeHeader(name: string, value: string): string | null {
  const lower = name.toLowerCase();
  switch (lower) {
    case 'content-type':
      return extractMime(value) || value;
    case 'content-length':
      return /^\d{1,16}$/.test(value.trim()) ? value.trim() : null;
    case 'strict-transport-security':
      return hasPositiveAge(value) ? 'Positive max-age observed' : 'No positive max-age observed';
    case 'content-security-policy':
    case 'content-security-policy-report-only':
      return value.trim() ? 'Present' : 'Empty';
    case 'x-frame-options':
      return frameValue(value);
    case 'x-content-type-options':
      return value.trim().toLowerCase() === 'nosniff' ? 'nosniff' : null;
    default:
      return null;
  }
}

export function reviewExchange(
  scheme: 'http' | 'https',
  method: string,
  status: number,
  mime: string,
  responseHeaders: HeaderPair[]
): RuleId[] {
  if (status === 0) return [];
  const found = new Set<RuleId>();
  const lowerHeaders = responseHeaders.map((h) => ({ name: h.name.toLowerCase(), value: h.value }));
  const isHtml = mime === 'text/html' || mime === 'application/xhtml+xml';

  if (isHtml && status >= 200 && status <= 299 && status !== 204 && status !== 205 && method !== 'HEAD') {
    const cspValues = lowerHeaders.filter((h) => h.name === 'content-security-policy').map((h) => h.value);
    if (!cspValues.some((v) => v.trim().length > 0)) {
      found.add('CSP');
    }
    const hasFrameAncestors = cspValues.some((policy) =>
      policy.split(';').some((dir) => /^frame-ancestors(\s|$)/i.test(dir.trim()))
    );
    const hasXfo = lowerHeaders.some((h) => h.name === 'x-frame-options' && frameValue(h.value) !== null);
    if (!hasFrameAncestors && !hasXfo) {
      found.add('FRAME');
    }
    if (
      scheme === 'https' &&
      !lowerHeaders.some((h) => h.name === 'strict-transport-security' && hasPositiveAge(h.value))
    ) {
      found.add('HSTS');
    }
  }

  for (const h of lowerHeaders) {
    if (h.name !== 'set-cookie') continue;
    const parts = h.value.split(';');
    const first = parts[0] ?? '';
    const eqIdx = first.indexOf('=');
    const cookieName = eqIdx >= 0 ? first.slice(0, eqIdx).trim() : '';
    if (!cookieName) continue;
    let secure = false;
    let httpOnly = false;
    let sameSite = false;
    for (let i = 1; i < parts.length; i++) {
      const attr = parts[i].trim();
      const [rawKey, rawVal = ''] = attr.split('=');
      const key = rawKey.trim().toLowerCase();
      if (key === 'secure') secure = true;
      else if (key === 'httponly') httpOnly = true;
      else if (key === 'samesite') {
        const mode = rawVal.trim().toLowerCase();
        if (mode === 'strict' || mode === 'lax' || mode === 'none') sameSite = true;
      }
    }
    if (scheme === 'https' && !secure) found.add('COOKIE_SECURE');
    if (!httpOnly) found.add('COOKIE_HTTP_ONLY');
    if (!sameSite) found.add('COOKIE_SAME_SITE');
  }

  return RULE_ORDER.filter((id) => found.has(id));
}

export function computeFindings(exchanges: Exchange[]): Finding[] {
  return RULE_ORDER.map((id) => {
    const count = exchanges.filter((ex) => ex.rules.includes(id)).length;
    return count > 0 ? { rule: RULES[id], count } : null;
  }).filter((item): item is Finding => item !== null);
}

export function detectProtocol(url: string, headers: HeaderPair[]): Exchange['protocol'] {
  const lowerUrl = url.toLowerCase();
  if (lowerUrl.startsWith('ws://') || lowerUrl.startsWith('wss://')) return 'ws';
  const ct = headers.find((h) => h.name.toLowerCase() === 'content-type')?.value.toLowerCase() ?? '';
  if (ct.includes('text/event-stream')) return 'sse';
  if (ct.includes('application/grpc')) return 'grpc';
  const upgrade = headers.find((h) => h.name.toLowerCase() === 'upgrade')?.value.toLowerCase() ?? '';
  if (upgrade.includes('websocket')) return 'ws';
  return 'http';
}

export function parseHarJson(
  rawText: string,
  source: Exchange['source'] = 'har'
): Exchange[] {
  const parsed = JSON.parse(rawText) as {
    log?: {
      entries?: Array<{
        startedDateTime?: string;
        time?: number;
        request?: {
          method?: string;
          url?: string;
          headers?: Array<{ name?: string; value?: string }>;
          postData?: { text?: string };
        };
        response?: {
          status?: number;
          headers?: Array<{ name?: string; value?: string }>;
          content?: { mimeType?: string; text?: string; size?: number };
        };
      }>;
    };
  };

  if (!parsed?.log || !Array.isArray(parsed.log.entries)) {
    throw new Error("This isn't a supported HTTP HAR capture (missing log.entries).");
  }

  const out: Exchange[] = [];
  parsed.log.entries.slice(0, 2500).forEach((entry, idx) => {
    const req = entry.request;
    const res = entry.response;
    if (!req?.url || !req.method || !res) return;
    let urlObj: URL;
    try {
      urlObj = new URL(req.url);
    } catch {
      return;
    }
    const scheme = urlObj.protocol === 'http:' ? 'http' : urlObj.protocol === 'https:' ? 'https' : null;
    if (!scheme) return;
    const method = req.method.toUpperCase().trim();
    const status = typeof res.status === 'number' ? res.status : 0;
    const reqHeaders: HeaderPair[] = (req.headers ?? []).map((h) => {
      const name = String(h.name ?? '');
      const value = String(h.value ?? '');
      return { name, value, summary: summarizeHeader(name, value) };
    });
    const resHeaders: HeaderPair[] = (res.headers ?? []).map((h) => {
      const name = String(h.name ?? '');
      const value = String(h.value ?? '');
      return { name, value, summary: summarizeHeader(name, value) };
    });
    const ctHeader = resHeaders.find((h) => h.name.toLowerCase() === 'content-type')?.value ?? '';
    const mime = extractMime(ctHeader) || extractMime(res.content?.mimeType ?? '');
    const resBody = typeof res.content?.text === 'string' ? res.content.text : '';
    const reqBody = typeof req.postData?.text === 'string' ? req.postData.text : '';
    const ts = entry.startedDateTime ? Date.parse(entry.startedDateTime) : Date.now() - idx * 1000;
    const rules = reviewExchange(scheme, method, status, mime, resHeaders);
    const protocol = detectProtocol(req.url, [...reqHeaders, ...resHeaders]);

    out.push({
      id: `${Date.now()}-${idx}-${Math.random().toString(36).slice(2, 7)}`,
      timestamp: Number.isNaN(ts) ? Date.now() : ts,
      protocol,
      method,
      scheme,
      host: urlObj.host,
      path: `${urlObj.pathname || '/'}${urlObj.search || ''}`,
      url: urlObj.href,
      status,
      elapsedMs: typeof entry.time === 'number' && entry.time >= 0 ? Math.round(entry.time) : null,
      mime,
      sizeBytes: typeof res.content?.size === 'number' ? res.content.size : resBody.length,
      requestHeaders: reqHeaders,
      responseHeaders: resHeaders,
      requestBody: reqBody,
      responseBody: resBody,
      rules,
      source,
    });
  });

  if (out.length === 0) {
    throw new Error('No valid HTTP/HTTPS exchanges found in HAR file.');
  }
  return out;
}

export function buildMarkdownReport(exchanges: Exchange[]): string {
  const findings = computeFindings(exchanges);
  const lines: string[] = [
    '# T4X-SUITE · Passive HTTP review',
    '',
    `Exchanges reviewed: ${exchanges.length}. Finding types: ${findings.length}.`,
    '',
    'These observations are based only on the imported or captured traffic. They are not confirmed vulnerabilities, and a clean report does not establish security.',
    '',
  ];
  if (findings.length === 0) {
    lines.push('No review candidates matched the built-in rules.');
  } else {
    for (const f of findings) {
      lines.push(`## ${f.rule.title}`);
      lines.push('');
      lines.push(`Advisory severity: ${f.rule.severity}. Observed on ${f.count} exchange(s). ${f.rule.action}`);
      lines.push('');
    }
  }
  lines.push(
    'Report includes counts and fixed remediation text only. Endpoints, headers, bodies and credentials are not included.'
  );
  return lines.join('\n');
}
