export type CodecOp =
  | 'b64_enc'
  | 'b64_dec'
  | 'url_enc'
  | 'url_dec'
  | 'html_enc'
  | 'html_dec'
  | 'hex_enc'
  | 'hex_dec'
  | 'unicode_enc'
  | 'unicode_dec'
  | 'jwt_decode';

export function runCodec(op: CodecOp, input: string): string {
  try {
    switch (op) {
      case 'b64_enc': {
        const bytes = new TextEncoder().encode(input);
        let bin = '';
        bytes.forEach((b) => (bin += String.fromCharCode(b)));
        return btoa(bin);
      }
      case 'b64_dec': {
        const cleaned = input.trim().replace(/-/g, '+').replace(/_/g, '/');
        const padded = cleaned + '='.repeat((4 - (cleaned.length % 4)) % 4);
        const bin = atob(padded);
        const bytes = Uint8Array.from(bin, (c) => c.charCodeAt(0));
        return new TextDecoder().decode(bytes);
      }
      case 'url_enc':
        return encodeURIComponent(input);
      case 'url_dec':
        return decodeURIComponent(input.replace(/\+/g, ' '));
      case 'html_enc':
        return input
          .replace(/&/g, '&amp;')
          .replace(/</g, '&lt;')
          .replace(/>/g, '&gt;')
          .replace(/"/g, '&quot;')
          .replace(/'/g, '&#39;');
      case 'html_dec': {
        const doc = new DOMParser().parseFromString(input, 'text/html');
        return doc.documentElement.textContent ?? '';
      }
      case 'hex_enc':
        return Array.from(new TextEncoder().encode(input))
          .map((b) => b.toString(16).padStart(2, '0'))
          .join('');
      case 'hex_dec': {
        const clean = input.replace(/\s+|0x/gi, '');
        if (clean.length % 2 !== 0) return 'Error: Hex string length must be even.';
        const bytes = new Uint8Array(clean.length / 2);
        for (let i = 0; i < clean.length; i += 2) {
          const val = parseInt(clean.slice(i, i + 2), 16);
          if (Number.isNaN(val)) return 'Error: Invalid hexadecimal character.';
          bytes[i / 2] = val;
        }
        return new TextDecoder().decode(bytes);
      }
      case 'unicode_enc':
        return Array.from(input)
          .map((ch) => `\\u${ch.charCodeAt(0).toString(16).padStart(4, '0')}`)
          .join('');
      case 'unicode_dec':
        return input.replace(/\\u([0-9a-fA-F]{4})/g, (_, h) => String.fromCharCode(parseInt(h, 16)));
      case 'jwt_decode': {
        const parts = input.trim().split('.');
        if (parts.length < 2) return 'Error: Expected a JWT with at least header.payload segments.';
        const dec = (seg: string) => {
          const normalized = seg.replace(/-/g, '+').replace(/_/g, '/');
          const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
          return JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(padded), (c) => c.charCodeAt(0))));
        };
        const header = dec(parts[0]);
        const payload = dec(parts[1]);
        const warnings: string[] = [];
        if (String(header.alg || '').toLowerCase() === 'none') {
          warnings.push('WARNING: alg is "none" (unsigned token).');
        }
        if (typeof payload.exp === 'number') {
          const expired = payload.exp * 1000 < Date.now();
          warnings.push(
            `exp: ${new Date(payload.exp * 1000).toISOString()} (${expired ? 'EXPIRED' : 'ACTIVE'})`
          );
        }
        return JSON.stringify({ header, payload, signaturePresent: Boolean(parts[2]), notes: warnings }, null, 2);
      }
    }
  } catch (err) {
    return `Error: ${err instanceof Error ? err.message : 'Transform failed.'}`;
  }
}

export interface DiffLine {
  lineNumA: number | null;
  lineNumB: number | null;
  type: 'same' | 'removed' | 'added';
  text: string;
}

export function diffLines(textA: string, textB: string): DiffLine[] {
  const a = textA.split('\n');
  const b = textB.split('\n');
  const max = Math.max(a.length, b.length);
  const out: DiffLine[] = [];
  for (let i = 0; i < max; i++) {
    const la = a[i];
    const lb = b[i];
    if (la === lb && la !== undefined) {
      out.push({ lineNumA: i + 1, lineNumB: i + 1, type: 'same', text: la });
    } else {
      if (la !== undefined) out.push({ lineNumA: i + 1, lineNumB: null, type: 'removed', text: la });
      if (lb !== undefined) out.push({ lineNumA: null, lineNumB: i + 1, type: 'added', text: lb });
    }
  }
  return out;
}

export function expandIntruderPayloads(
  mode: 'numbers' | 'wordlist',
  start: number,
  end: number,
  step: number,
  wordlistText: string
): string[] {
  if (mode === 'numbers') {
    const s = Math.max(1, Math.abs(step || 1));
    const list: string[] = [];
    for (let n = start; n <= end && list.length < 50; n += s) {
      list.push(String(n));
    }
    return list;
  }
  return wordlistText
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l.length > 0)
    .slice(0, 50);
}

export interface JsFinding {
  category: string;
  title: string;
  severity: 'CRITICAL' | 'HIGH' | 'MEDIUM' | 'LOW';
  line: number;
  evidence: string;
  impact: string;
}

export interface JsAnalysisResult {
  findings: JsFinding[];
  endpoints: string[];
  domains: string[];
  score: number;
}

function maskToken(s: string): string {
  const t = s.trim();
  return t.length <= 12 ? `${t.slice(0, 4)}...` : `${t.slice(0, 8)}...${t.slice(-4)}`;
}

export function analyzeJavaScript(code: string): JsAnalysisResult {
  const findings: JsFinding[] = [];
  const seen = new Set<string>();
  const endpoints = new Set<string>();
  const domains = new Set<string>();
  const lineAt = (idx: number) => code.slice(0, idx).split('\n').length;
  const add = (
    category: string,
    title: string,
    severity: JsFinding['severity'],
    idx: number,
    evidence: string,
    impact: string
  ) => {
    const line = lineAt(idx);
    const key = `${category}|${title}|${line}`;
    if (seen.has(key)) return;
    seen.add(key);
    findings.push({ category, title, severity, line, evidence: evidence.slice(0, 180), impact });
  };

  const secretPatterns: Array<[string, RegExp, JsFinding['severity']]> = [
    ['AWS Access Key ID', /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/g, 'CRITICAL'],
    ['Google API Key', /\bAIza[0-9A-Za-z_-]{35}\b/g, 'CRITICAL'],
    ['GitHub Token', /\b(?:gh[pousr]_[A-Za-z0-9]{36,255}|github_pat_[A-Za-z0-9_]{60,})\b/g, 'CRITICAL'],
    ['Slack Token', /\bxox[baprs]-[0-9A-Za-z-]{10,}\b/g, 'CRITICAL'],
    ['Stripe Live Key', /\b[sr]k_live_[0-9a-zA-Z]{20,}\b/g, 'CRITICAL'],
    ['Firebase URL', /https:\/\/[a-z0-9.-]{1,180}\.(?:firebaseio\.com|firebasedatabase\.app)\b/g, 'HIGH'],
    ['DB Connection URI', /\b(?:mongodb(?:\+srv)?|mysql|postgres(?:ql)?|redis|amqp):\/\/[^\s"'`@]+:[^\s"'`@]+@[^\s"'`]+/g, 'CRITICAL'],
    ['Bearer Token', /\bBearer[ \t]+[A-Za-z0-9_.\-=+/]{20,}\b/g, 'MEDIUM'],
  ];

  for (const [label, rx, sev] of secretPatterns) {
    rx.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = rx.exec(code)) !== null) {
      add('secret', `Hardcoded ${label}`, sev, m.index, maskToken(m[0]), 'Client-side credential exposed in JS bundle.');
    }
  }

  const jwtRx = /\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]*\b/g;
  let jm: RegExpExecArray | null;
  while ((jm = jwtRx.exec(code)) !== null) {
    add('secret', 'JWT Token Exposed', 'HIGH', jm.index, maskToken(jm[0]), 'Inspect claims & signature verification in Decoder.');
  }

  const sinkChecks: Array<[string, RegExp, JsFinding['severity'], string]> = [
    ['innerHTML assignment', /\.innerHTML\s*=\s*([^;\n}]{1,140})/g, 'HIGH', 'DOM-XSS sink; verify sanitization.'],
    ['eval() / Function()', /\b(?:eval|Function)\s*\(([^)]{1,140})\)/g, 'HIGH', 'Dynamic JS execution sink.'],
    ['postMessage wildcard', /postMessage\s*\([^)]{1,140}["']\*["']\s*\)/g, 'MEDIUM', 'Broadcasts messages to any embedding origin.'],
    ['Source Map reference', /sourceMappingURL=([^\s"'*]+)/g, 'MEDIUM', 'Exposes original unminified source code.'],
  ];
  for (const [title, rx, sev, impact] of sinkChecks) {
    rx.lastIndex = 0;
    let m: RegExpExecArray | null;
    let count = 0;
    while ((m = rx.exec(code)) !== null && count < 8) {
      add('sink', title, sev, m.index, m[0], impact);
      count++;
    }
  }

  const urlRx = /(?:https?|wss?):\/\/[A-Za-z0-9._~:/?#@!$&()*+,;=%-]{4,200}/g;
  let um: RegExpExecArray | null;
  while ((um = urlRx.exec(code)) !== null) {
    const clean = um[0].replace(/[).,;]+$/, '');
    endpoints.add(clean);
    try {
      domains.add(new URL(clean).hostname);
    } catch {
      // ignore invalid URL
    }
  }
  const pathRx = /["'](\/[A-Za-z0-9_.-]+(?:\/[A-Za-z0-9_.-]+)+)["']/g;
  let pm: RegExpExecArray | null;
  while ((pm = pathRx.exec(code)) !== null) {
    endpoints.add(pm[1]);
  }

  const weight = { CRITICAL: 25, HIGH: 12, MEDIUM: 5, LOW: 2 };
  const score = Math.min(100, findings.reduce((acc, f) => acc + weight[f.severity], 0));
  return {
    findings: findings.sort((a, b) => weight[b.severity] - weight[a.severity]),
    endpoints: Array.from(endpoints).sort(),
    domains: Array.from(domains).sort(),
    score,
  };
}
