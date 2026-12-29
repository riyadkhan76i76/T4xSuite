import type { TrafficExchange } from '../types';
import { prettyPrintBody } from '../core/httpEditor';

export function exchangeToRawRequest(ex: TrafficExchange): string {
  const lines = [`${ex.method} ${ex.path || '/'} HTTP/1.1`];
  const hasHost = ex.requestHeaders.some((h) => h.name.toLowerCase() === 'host');
  if (!hasHost && ex.host) {
    lines.push(`Host: ${ex.host}`);
  }
  for (const h of ex.requestHeaders) {
    if (h.name.startsWith(':')) continue;
    lines.push(`${h.name}: ${h.value}`);
  }
  return `${lines.join('\n')}\n\n${ex.requestBody || ''}`;
}

export function tryPrettyFormat(body: string, mimeType: string): string {
  if (!body) return '';
  return prettyPrintBody(body, mimeType || '');
}
