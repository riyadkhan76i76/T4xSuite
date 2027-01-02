import React, { useMemo, useState } from 'react';
import { Copy, Play, Plus, Send, X } from 'lucide-react';
import type { Exchange, MatchReplaceRule, PausedExchange, RepeaterTab as RepeaterTabModel } from '../core/types';
import {
  convertCurlToRawHttp,
  copyAsCurl,
  copyAsPython,
  formatBytes,
  formatRawResponse,
  parseRawHttpRequest,
  parseRawHttpResponse,
  prettyPrintBody,
  statusColorHex,
  toHexDump,
} from '../core/httpEditor';
import { applyMatchReplaceToRawRequest, applyMatchReplaceToResponse } from '../core/matchReplace';
import { detectProtocol, extractMime, reviewExchange, summarizeHeader } from '../core/har';
import { diffLines, expandIntruderPayloads, runCodec, type CodecOp } from '../core/toolkit';

interface RepeaterTabProps {
  tabs: RepeaterTabModel[];
  activeTabId: string;
  onSelectTab: (id: string) => void;
  onAddTab: () => void;
  onCloseTab: (id: string) => void;
  onUpdateTab: (id: string, patch: Partial<RepeaterTabModel>) => void;
  comparerA: string;
  comparerB: string;
  onChangeComparer: (slot: 'a' | 'b', text: string) => void;
  intruderRequest: string;
  onChangeIntruderRequest: (text: string) => void;
  proxyEnabled: boolean;
  interceptRequests: boolean;
  interceptResponses: boolean;
  rules: MatchReplaceRule[];
  onQueuePause: (item: PausedExchange) => void;
  onRecordExchange: (ex: Exchange) => void;
  onNotify: (msg: string) => void;
}

type ToolMode = 'repeater' | 'decoder' | 'comparer' | 'intruder';

export const RepeaterTab: React.FC<RepeaterTabProps> = ({
  tabs,
  activeTabId,
  onSelectTab,
  onAddTab,
  onCloseTab,
  onUpdateTab,
  comparerA,
  comparerB,
  onChangeComparer,
  intruderRequest,
  onChangeIntruderRequest,
  proxyEnabled,
  interceptRequests,
  interceptResponses,
  rules,
  onQueuePause,
  onRecordExchange,
  onNotify,
}) => {
  const [toolMode, setToolMode] = useState<ToolMode>('repeater');
  const [side, setSide] = useState<'request' | 'response'>('request');
  const [respMode, setRespMode] = useState<'pretty' | 'raw' | 'hex' | 'render'>('pretty');

  const [decInput, setDecInput] = useState('');
  const [decOp, setDecOp] = useState<CodecOp>('b64_enc');
  const [decOutput, setDecOutput] = useState('');

  const [intScheme, setIntScheme] = useState<'http' | 'https'>('https');
  const [intMode, setIntMode] = useState<'numbers' | 'wordlist'>('numbers');
  const [intStart, setIntStart] = useState(1);
  const [intEnd, setIntEnd] = useState(5);
  const [intStep, setIntStep] = useState(1);
  const [intWordlist, setIntWordlist] = useState('admin\ntest\napi\nhealth\nstatus');
  const [intRunning, setIntRunning] = useState(false);
  const [intResults, setIntResults] = useState<
    Array<{ payload: string; status: number; length: number; ms: number; error?: string }>
  >([]);

  const active = useMemo(() => tabs.find((t) => t.id === activeTabId) ?? tabs[0], [tabs, activeTabId]);
  const diff = useMemo(() => diffLines(comparerA, comparerB), [comparerA, comparerB]);

  const executeRawSend = async (rawInput: string, scheme: 'http' | 'https', source: Exchange['source']) => {
    const withRules = proxyEnabled ? applyMatchReplaceToRawRequest(rawInput, rules) : rawInput;
    const parsed = parseRawHttpRequest(withRules, scheme);
    const headerObj: Record<string, string> = {};
    parsed.headers.forEach((h) => {
      headerObj[h.name] = h.value;
    });
    const resp = await fetch('/api/http/send', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        method: parsed.method,
        url: parsed.url,
        headers: headerObj,
        body: parsed.body,
      }),
    });
    const data = await resp.json();
    if (!resp.ok || !data.ok) throw new Error(data.error || `Request failed (${resp.status})`);
    const respHeaders = Array.isArray(data.headers) ? data.headers : [];
    const rewritten = proxyEnabled
      ? applyMatchReplaceToResponse(respHeaders, String(data.body ?? ''), rules)
      : { headers: respHeaders, body: String(data.body ?? '') };
    const enriched = rewritten.headers.map((h: { name: string; value: string }) => ({
      name: h.name,
      value: h.value,
      summary: summarizeHeader(h.name, h.value),
    }));

    if (proxyEnabled) {
      const u = new URL(data.url);
      const mime = extractMime(data.contentType || '');
      onRecordExchange({
        id: `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
        timestamp: Date.now(),
        protocol: detectProtocol(data.url, enriched),
        method: parsed.method,
        scheme: parsed.scheme,
        host: u.host,
        path: `${u.pathname || '/'}${u.search || ''}`,
        url: u.href,
        status: data.status,
        elapsedMs: data.elapsedMs ?? null,
        mime,
        sizeBytes: data.sizeBytes ?? rewritten.body.length,
        requestHeaders: parsed.headers,
        responseHeaders: enriched,
        requestBody: parsed.body,
        responseBody: rewritten.body,
        rules: reviewExchange(parsed.scheme, parsed.method, data.status, mime, enriched),
        source,
      });
    }

    return {
      ok: true,
      status: data.status,
      statusText: data.statusText || '',
      url: data.url,
      elapsedMs: data.elapsedMs || 0,
      sizeBytes: data.sizeBytes ?? rewritten.body.length,
      truncated: Boolean(data.truncated),
      headers: enriched,
      contentType: data.contentType || '',
      body: rewritten.body,
    };
  };

  const handleSend = async () => {
    if (!active || active.loading) return;
    let rawToSend = active.rawRequest;

    const curlCheck = convertCurlToRawHttp(rawToSend);
    if (curlCheck) {
      rawToSend = curlCheck.raw;
      onUpdateTab(active.id, { rawRequest: curlCheck.raw, scheme: curlCheck.scheme });
      onNotify('Converted cURL command to raw HTTP/1.1.');
    }

    let parsedUrl = '';
    try {
      parsedUrl = parseRawHttpRequest(rawToSend, active.scheme).url;
    } catch (err) {
      onUpdateTab(active.id, { error: err instanceof Error ? err.message : 'Invalid request.' });
      return;
    }

    if (interceptRequests) {
      onNotify('Paused in Proxy → Request queue.');
      const decision = await new Promise<{ action: 'forward' | 'drop'; editedRaw?: string }>((resolve) => {
        onQueuePause({
          id: `pause-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
          kind: 'request',
          timestamp: Date.now(),
          method: rawToSend.split(' ')[0] || 'GET',
          url: parsedUrl,
          rawRequest: rawToSend,
          resolve: (action, editedRaw) => resolve({ action, editedRaw }),
        });
      });
      if (decision.action === 'drop') {
        onUpdateTab(active.id, { error: 'Dropped in Proxy queue.' });
        return;
      }
      if (decision.editedRaw) rawToSend = decision.editedRaw;
    }

    onUpdateTab(active.id, { loading: true, error: null });
    try {
      let result = await executeRawSend(rawToSend, active.scheme, 'repeater');
      if (proxyEnabled && interceptResponses) {
        onNotify('Response paused in Proxy → Intercept.');
        const rawResp = formatRawResponse(result.status, result.statusText, result.headers, result.body);
        const decision = await new Promise<{ action: 'forward' | 'drop'; editedRaw?: string }>((resolve) => {
          onQueuePause({
            id: `rres-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
            kind: 'response',
            timestamp: Date.now(),
            method: rawToSend.split(' ')[0] || 'GET',
            url: result.url || parsedUrl,
            status: result.status,
            rawRequest: rawToSend,
            rawResponse: rawResp,
            resolve: (action, editedRaw) => resolve({ action, editedRaw }),
          });
        });
        if (decision.action === 'drop') {
          onUpdateTab(active.id, { loading: false, error: 'Response dropped in Proxy queue.' });
          return;
        }
        if (decision.editedRaw) {
          const parsedResp = parseRawHttpResponse(decision.editedRaw, result.status, result.statusText);
          result = {
            ...result,
            status: parsedResp.status,
            statusText: parsedResp.statusText,
            headers: parsedResp.headers,
            body: parsedResp.body,
            sizeBytes: parsedResp.body.length,
            contentType: parsedResp.contentType || result.contentType,
          };
        }
      }
      onUpdateTab(active.id, { response: result, loading: false, error: null });
      setSide('response');
    } catch (err) {
      onUpdateTab(active.id, { loading: false, error: err instanceof Error ? err.message : 'Send failed.' });
    }
  };

  const runIntruder = async () => {
    if (intRunning) return;
    if (!intruderRequest.includes('§')) {
      onNotify('Add §marker§ around an injection position.');
      return;
    }
    const payloads = expandIntruderPayloads(intMode, intStart, intEnd, intStep, intWordlist);
    if (payloads.length === 0) return;
    setIntRunning(true);
    setIntResults([]);
    for (const payload of payloads) {
      const raw = intruderRequest.replace(/§[^§]*§/g, payload);
      try {
        const res = await executeRawSend(raw, intScheme, 'intruder');
        setIntResults((prev) => [...prev, { payload, status: res.status, length: res.sizeBytes, ms: res.elapsedMs }]);
      } catch (err) {
        setIntResults((prev) => [
          ...prev,
          { payload, status: 0, length: 0, ms: 0, error: err instanceof Error ? err.message : 'Error' },
        ]);
      }
    }
    setIntRunning(false);
    onNotify(`Finished ${payloads.length} requests.`);
  };

  const responseText = useMemo(() => {
    const r = active?.response;
    if (!r) return '';
    if (respMode === 'raw') return formatRawResponse(r.status, r.statusText, r.headers, r.body);
    if (respMode === 'hex') return toHexDump(r.body);
    return formatRawResponse(r.status, r.statusText, r.headers, prettyPrintBody(r.body, r.contentType));
  }, [active?.response, respMode]);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 11 }}>
      <div>
        <h1 className="screen-title">Repeater</h1>
        <p className="screen-sub">Multi-tab HTTP/1.1 workbench &amp; toolkit</p>
      </div>

      {/* Tool mode segmented bar */}
      <div className="seg-bar">
        {(
          [
            ['repeater', 'Repeater'],
            ['decoder', 'Decoder'],
            ['comparer', 'Comparer'],
            ['intruder', 'Intruder'],
          ] as Array<[ToolMode, string]>
        ).map(([id, label]) => (
          <button
            key={id}
            className={`seg-btn ${toolMode === id ? 'active-outline' : ''}`}
            style={{ fontSize: 12, padding: '8px 4px' }}
            onClick={() => setToolMode(id)}
          >
            {label}
          </button>
        ))}
      </div>

      {toolMode === 'repeater' && active && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {/* Multi-session tab row */}
          <div className="row" style={{ gap: 6 }}>
            {tabs.map((t) => (
              <button
                key={t.id}
                className={`btn-glass ${t.id === active.id ? 'btn-gold-outline' : ''}`}
                style={{ padding: '6px 12px', fontSize: 12 }}
                onClick={() => onSelectTab(t.id)}
              >
                {t.label}
                {tabs.length > 1 && (
                  <X
                    size={12}
                    style={{ marginLeft: 4, opacity: 0.7 }}
                    onClick={(ev) => {
                      ev.stopPropagation();
                      onCloseTab(t.id);
                    }}
                  />
                )}
              </button>
            ))}
            {tabs.length < 8 && (
              <button className="icon-circle-btn" style={{ width: 32, height: 32 }} onClick={onAddTab}>
                <Plus size={14} />
              </button>
            )}
          </div>

          {/* Portrait Request | Response toggle matching mobile T4xSuite */}
          <div className="seg-bar">
            <button
              className={`seg-btn ${side === 'request' ? 'active-gold' : ''}`}
              onClick={() => setSide('request')}
            >
              Request
            </button>
            <button
              className={`seg-btn ${side === 'response' ? 'active-gold' : ''}`}
              onClick={() => setSide('response')}
            >
              Response {active.response ? `(${active.response.status})` : ''}
            </button>
          </div>

          {side === 'request' ? (
            <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div className="row-between">
                <div className="row" style={{ gap: 6 }}>
                  <button
                    className={`btn-glass ${active.scheme === 'https' ? 'btn-gold-outline' : ''}`}
                    style={{ padding: '5px 10px', fontSize: 11.5 }}
                    onClick={() => onUpdateTab(active.id, { scheme: 'https' })}
                  >
                    HTTPS
                  </button>
                  <button
                    className={`btn-glass ${active.scheme === 'http' ? 'btn-gold-outline' : ''}`}
                    style={{ padding: '5px 10px', fontSize: 11.5 }}
                    onClick={() => onUpdateTab(active.id, { scheme: 'http' })}
                  >
                    HTTP
                  </button>
                </div>
                <div className="row" style={{ gap: 6 }}>
                  <button
                    className="btn-glass"
                    style={{ padding: '5px 9px', fontSize: 11 }}
                    onClick={() => {
                      try {
                        void navigator.clipboard.writeText(copyAsCurl(active.rawRequest, active.scheme));
                        onNotify('Copied cURL.');
                      } catch (e) {
                        onNotify(e instanceof Error ? e.message : 'Invalid request.');
                      }
                    }}
                  >
                    <Copy size={11} /> cURL
                  </button>
                  <button
                    className="btn-glass"
                    style={{ padding: '5px 9px', fontSize: 11 }}
                    onClick={() => {
                      try {
                        void navigator.clipboard.writeText(copyAsPython(active.rawRequest, active.scheme));
                        onNotify('Copied Python.');
                      } catch (e) {
                        onNotify(e instanceof Error ? e.message : 'Invalid request.');
                      }
                    }}
                  >
                    Py
                  </button>
                </div>
              </div>
              <textarea
                className="textarea"
                rows={13}
                spellCheck={false}
                placeholder="Paste raw HTTP/1.1 request or curl command..."
                value={active.rawRequest}
                onChange={(e) => onUpdateTab(active.id, { rawRequest: e.target.value })}
              />
              {active.error && (
                <div style={{ color: 'var(--error)', fontSize: 11.5, fontFamily: 'var(--mono)' }}>
                  {active.error}
                </div>
              )}
              <button
                className="btn-glass btn-gold-solid"
                style={{ width: '100%', padding: '12px', fontSize: 14 }}
                onClick={() => void handleSend()}
                disabled={active.loading}
              >
                <Send size={14} /> {active.loading ? 'Sending…' : 'Send Request'}
              </button>
            </div>
          ) : (
            <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div className="seg-bar">
                {(['pretty', 'raw', 'hex', 'render'] as const).map((m) => (
                  <button
                    key={m}
                    className={`seg-btn ${respMode === m ? 'active-outline' : ''}`}
                    style={{ fontSize: 11, padding: '6px 4px' }}
                    onClick={() => setRespMode(m)}
                  >
                    {m.toUpperCase()}
                  </button>
                ))}
              </div>
              {!active.response ? (
                <div style={{ textAlign: 'center', padding: '44px 12px' }} className="muted">
                  Send a request to inspect the live response.
                </div>
              ) : (
                <>
                  <div className="row-between" style={{ fontFamily: 'var(--mono)', fontSize: 11.5 }}>
                    <span style={{ color: statusColorHex(active.response.status), fontWeight: 700 }}>
                      HTTP {active.response.status} {active.response.statusText}
                    </span>
                    <span className="muted">
                      {active.response.elapsedMs}ms · {formatBytes(active.response.sizeBytes)}
                    </span>
                  </div>
                  {respMode === 'render' ? (
                    <iframe className="browser-frame" sandbox="" title="Response preview" srcDoc={active.response.body} />
                  ) : (
                    <pre className="code-box" style={{ maxHeight: 390 }}>
                      {responseText}
                    </pre>
                  )}
                </>
              )}
            </div>
          )}
        </div>
      )}

      {toolMode === 'decoder' && (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <textarea
            className="textarea"
            rows={6}
            placeholder="Paste text, Base64, URL, Hex, Unicode, or JWT..."
            value={decInput}
            onChange={(e) => setDecInput(e.target.value)}
          />
          <div className="row" style={{ flexWrap: 'nowrap' }}>
            <select
              className="select"
              value={decOp}
              onChange={(e) => setDecOp(e.target.value as CodecOp)}
            >
              <option value="b64_enc">Base64 Encode</option>
              <option value="b64_dec">Base64 Decode</option>
              <option value="url_enc">URL Encode</option>
              <option value="url_dec">URL Decode</option>
              <option value="html_enc">HTML Encode</option>
              <option value="html_dec">HTML Decode</option>
              <option value="hex_enc">Hex Encode</option>
              <option value="hex_dec">Hex Decode</option>
              <option value="unicode_enc">Unicode Escape</option>
              <option value="unicode_dec">Unicode Unescape</option>
              <option value="jwt_decode">JWT Decode &amp; Inspect</option>
            </select>
            <button
              className="btn-glass btn-gold-solid"
              onClick={() => setDecOutput(runCodec(decOp, decInput))}
            >
              Run
            </button>
          </div>
          <pre className="code-box" style={{ minHeight: 140 }}>
            {decOutput || '(output)'}
          </pre>
        </div>
      )}

      {toolMode === 'comparer' && (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <textarea
            className="textarea"
            rows={4}
            placeholder="Slot A"
            value={comparerA}
            onChange={(e) => onChangeComparer('a', e.target.value)}
          />
          <textarea
            className="textarea"
            rows={4}
            placeholder="Slot B"
            value={comparerB}
            onChange={(e) => onChangeComparer('b', e.target.value)}
          />
          <div style={{ maxHeight: 240, overflowY: 'auto', borderRadius: 10, border: '1px solid var(--stroke)', background: 'var(--editor)', padding: '4px 0' }}>
            {diff.map((line, i) => (
              <div
                key={i}
                className={`diff-line ${line.type === 'added' ? 'diff-added' : line.type === 'removed' ? 'diff-removed' : ''}`}
              >
                <span style={{ color: 'var(--muted)' }}>{line.lineNumA ?? ''}</span>
                <span style={{ color: 'var(--muted)' }}>{line.lineNumB ?? ''}</span>
                <span>{line.type === 'added' ? '+ ' : line.type === 'removed' ? '- ' : '  '}{line.text}</span>
              </div>
            ))}
          </div>
        </div>
      )}

      {toolMode === 'intruder' && (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div className="row" style={{ gap: 6 }}>
            <button
              className={`btn-glass ${intScheme === 'https' ? 'btn-gold-outline' : ''}`}
              onClick={() => setIntScheme('https')}
            >
              HTTPS
            </button>
            <button
              className={`btn-glass ${intScheme === 'http' ? 'btn-gold-outline' : ''}`}
              onClick={() => setIntScheme('http')}
            >
              HTTP
            </button>
            <button
              className={`btn-glass ${intMode === 'numbers' ? 'btn-gold-outline' : ''}`}
              onClick={() => setIntMode('numbers')}
            >
              Numbers
            </button>
            <button
              className={`btn-glass ${intMode === 'wordlist' ? 'btn-gold-outline' : ''}`}
              onClick={() => setIntMode('wordlist')}
            >
              Wordlist
            </button>
          </div>
          <textarea
            className="textarea"
            rows={6}
            value={intruderRequest}
            onChange={(e) => onChangeIntruderRequest(e.target.value)}
          />
          {intMode === 'numbers' ? (
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', gap: 8 }}>
              <input className="input" type="number" value={intStart} onChange={(e) => setIntStart(Number(e.target.value))} />
              <input className="input" type="number" value={intEnd} onChange={(e) => setIntEnd(Number(e.target.value))} />
              <input className="input" type="number" value={intStep} onChange={(e) => setIntStep(Number(e.target.value))} />
            </div>
          ) : (
            <textarea
              className="textarea"
              rows={4}
              value={intWordlist}
              onChange={(e) => setIntWordlist(e.target.value)}
            />
          )}
          <button
            className="btn-glass btn-gold-solid"
            onClick={() => void runIntruder()}
            disabled={intRunning}
          >
            <Play size={13} /> {intRunning ? 'Running…' : 'Start Intruder Lite'}
          </button>
          <div style={{ maxHeight: 220, overflowY: 'auto', borderRadius: 10, border: '1px solid var(--stroke)', background: 'var(--editor)' }}>
            <table className="kv-table">
              <thead>
                <tr>
                  <th>Payload</th>
                  <th>Status</th>
                  <th>Len</th>
                  <th>ms</th>
                </tr>
              </thead>
              <tbody>
                {intResults.map((r, i) => (
                  <tr key={i}>
                    <td>{r.payload}</td>
                    <td style={{ color: r.error ? 'var(--error)' : statusColorHex(r.status) }}>
                      {r.error ? 'ERR' : r.status}
                    </td>
                    <td>{r.length}</td>
                    <td>{r.ms}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}
    </div>
  );
};
