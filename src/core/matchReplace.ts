import type { MatchReplaceRule, MatchReplaceType } from './types';

export const MATCH_REPLACE_LABELS: Record<MatchReplaceType, string> = {
  REQUEST_HEADER: 'Request header',
  REQUEST_BODY: 'Request body',
  RESPONSE_HEADER: 'Response header',
  RESPONSE_BODY: 'Response body',
  REQUEST_PARAM_NAME: 'Request param name',
  REQUEST_PARAM_VALUE: 'Request param value',
  REQUEST_FIRST_LINE: 'Request first line',
};

export function defaultStarterRules(): MatchReplaceRule[] {
  return [
    {
      id: 'starter-xff',
      enabled: false,
      type: 'REQUEST_HEADER',
      match: '',
      replace: 'X-Forwarded-For: 127.0.0.1',
      comment: 'Bypass IP restriction header',
      isRegex: false,
    },
    {
      id: 'starter-ua',
      enabled: false,
      type: 'REQUEST_HEADER',
      match: '^User-Agent:.*$',
      replace: 'User-Agent: Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)',
      comment: 'Emulate iPhone User-Agent',
      isRegex: true,
    },
    {
      id: 'starter-hsts',
      enabled: false,
      type: 'RESPONSE_HEADER',
      match: '^Strict-Transport-Security:.*$',
      replace: '',
      comment: 'Strip HSTS response header',
      isRegex: true,
    },
  ];
}

export function validateMatchReplaceRule(rule: MatchReplaceRule): string | null {
  if (rule.match.length > 512) return 'Match must be at most 512 characters.';
  if (rule.replace.length > 2048) return 'Replace must be at most 2,048 characters.';
  if (rule.comment.length > 120) return 'Comment must be at most 120 characters.';
  const isHeader = rule.type === 'REQUEST_HEADER' || rule.type === 'RESPONSE_HEADER';
  if (!rule.match && !isHeader) return 'Match cannot be blank for this rule type.';
  if (isHeader && rule.match === '' && !/^[!#$%&'*+.^_`|~0-9A-Za-z-]+:\s*.+$/.test(rule.replace)) {
    return 'Enter one valid Name: Value header without CR/LF.';
  }
  if (rule.isRegex && rule.match) {
    try {
      new RegExp(rule.match, 'g');
    } catch {
      return 'Invalid regular expression syntax.';
    }
  }
  return null;
}

function applyPattern(text: string, rule: MatchReplaceRule): string {
  if (!rule.match) return text;
  if (!rule.isRegex) {
    return text.split(rule.match).join(rule.replace);
  }
  try {
    return text.replace(new RegExp(rule.match, 'g'), rule.replace);
  } catch {
    return text;
  }
}

export function applyMatchReplaceToRawRequest(raw: string, rules: MatchReplaceRule[]): string {
  let current = raw.replace(/\r\n/g, '\n');
  for (const rule of rules) {
    if (!rule.enabled || validateMatchReplaceRule(rule)) continue;
    const splitIdx = current.indexOf('\n\n');
    const head = splitIdx >= 0 ? current.slice(0, splitIdx) : current;
    let body = splitIdx >= 0 ? current.slice(splitIdx + 2) : '';
    const lines = head.split('\n');
    let firstLine = lines[0] ?? '';
    let headerLines = lines.slice(1);

    if (rule.type === 'REQUEST_FIRST_LINE') {
      firstLine = applyPattern(firstLine, rule);
    } else if (rule.type === 'REQUEST_HEADER') {
      if (rule.match === '') {
        headerLines = [...headerLines, rule.replace];
      } else {
        headerLines = headerLines
          .map((line) => applyPattern(line, rule))
          .filter((line) => line.trim().length > 0);
      }
    } else if (rule.type === 'REQUEST_BODY') {
      body = applyPattern(body, rule);
    } else if (rule.type === 'REQUEST_PARAM_NAME' || rule.type === 'REQUEST_PARAM_VALUE') {
      const parts = firstLine.split(' ');
      if (parts.length >= 2 && parts[1].includes('?')) {
        const [pathOnly, query] = parts[1].split('?', 2);
        const rewritten = query
          .split('&')
          .map((pair) => {
            const eq = pair.indexOf('=');
            const k = eq >= 0 ? pair.slice(0, eq) : pair;
            const v = eq >= 0 ? pair.slice(eq + 1) : '';
            if (rule.type === 'REQUEST_PARAM_NAME') {
              return eq >= 0 ? `${applyPattern(k, rule)}=${v}` : applyPattern(k, rule);
            }
            return eq >= 0 ? `${k}=${applyPattern(v, rule)}` : pair;
          })
          .join('&');
        parts[1] = `${pathOnly}?${rewritten}`;
        firstLine = parts.join(' ');
      }
    }

    current = [firstLine, ...headerLines].join('\n') + '\n\n' + body;
  }
  return current;
}

export function applyMatchReplaceToResponse(
  headers: Array<{ name: string; value: string }>,
  body: string,
  rules: MatchReplaceRule[]
): { headers: Array<{ name: string; value: string }>; body: string } {
  let outHeaders = headers.map((h) => ({ ...h }));
  let outBody = body;
  for (const rule of rules) {
    if (!rule.enabled || validateMatchReplaceRule(rule)) continue;
    if (rule.type === 'RESPONSE_HEADER') {
      if (rule.match === '') {
        const idx = rule.replace.indexOf(':');
        if (idx > 0) {
          outHeaders.push({
            name: rule.replace.slice(0, idx).trim(),
            value: rule.replace.slice(idx + 1).trim(),
          });
        }
      } else {
        outHeaders = outHeaders
          .map((h) => {
            const rewritten = applyPattern(`${h.name}: ${h.value}`, rule);
            if (!rewritten.trim()) return null;
            const idx = rewritten.indexOf(':');
            if (idx <= 0) return h;
            return { name: rewritten.slice(0, idx).trim(), value: rewritten.slice(idx + 1).trim() };
          })
          .filter((h): h is { name: string; value: string } => h !== null);
      }
    } else if (rule.type === 'RESPONSE_BODY') {
      outBody = applyPattern(outBody, rule);
    }
  }
  return { headers: outHeaders, body: outBody };
}
