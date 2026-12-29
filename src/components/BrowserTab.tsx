import React, { useState } from 'react';
import { Flame, Globe, LayoutGrid, RotateCw, Search, Send } from 'lucide-react';
import type { Exchange, HeaderPair, MatchReplaceRule } from '../core/types';
import { detectProtocol, extractMime, reviewExchange, summarizeHeader } from '../core/har';
import { applyMatchReplaceToResponse } from '../core/matchReplace';
import { formatBytes, prettyPrintBody, statusColorHex } from '../core/httpEditor';

interface BrowserTabProps {
  proxyEnabled: boolean;
  rules: MatchReplaceRule[];
  onRecordExchange: (ex: Exchange) => void;
  onSendToRepeater: (raw: string, scheme: 'http' | 'https') => void;
  onNotify: (msg: string) => void;
}

const ENGINES = [
  { id: 'google', label: 'Google', badge: 'G', color: '#78B9E8', url: 'https://www.google.com/search?q=' },
  { id: 'duckduckgo', label: 'DuckDuckGo', badge: 'D', color: '#E6925C', url: 'https://duckduckgo.com/?q=' },
  { id: 'brave', label: 'Brave', badge: 'B', color: '#F07142', url: 'https://search.brave.com/search?q=' },
] as const;

export const BrowserTab: React.FC<BrowserTabProps> = ({
  proxyEnabled,
  rules,
  onRecordExchange,
  onSendToRepeater,
  onNotify,
}) => {
  const [address, setAddress] = useState('');
  const [engineIdx, setEngineIdx] = useState(0);
  const [desktopMode, setDesktopMode] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [showSource, setShowSource] = useState(false);
  const [loaded, setLoaded] = useState<{
    url: string;
    status: number;
    statusText: string;
    contentType: string;
    elapsedMs: number;
    sizeBytes: number;
    headers: HeaderPair[];
    body: string;
  } | null>(null);

  const activeEngine = ENGINES[engineIdx];

  const navigate = async (rawInput?: string) => {
    const input = (rawInput ?? address).trim();
    if (!input) return;
    let targetUrl = input;
    if (!/^https?:\/\//i.test(input)) {
      if (input.includes('.') && !input.includes(' ')) {
        targetUrl = `https://${input}`;
      } else {
        targetUrl = `${activeEngine.url}${encodeURIComponent(input)}`;
      }
    }
    setAddress(targetUrl);
    setLoading(true);
    setError(null);
    setShowSource(false);

    const ua = desktopMode
      ? 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36'
      : 'Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36';

    try {
      const resp = await fetch('/api/http/send', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          method: 'GET',
          url: targetUrl,
          headers: { 'User-Agent': ua, Accept: 'text/html,application/xhtml+xml,application/json,*/*;q=0.8' },
        }),
      });
      const data = await resp.json();
      if (!resp.ok || !data.ok) throw new Error(data.error || `HTTP ${resp.status}`);

      const rawRespHeaders: HeaderPair[] = Array.isArray(data.headers) ? data.headers : [];
      const rewritten = proxyEnabled
        ? applyMatchReplaceToResponse(rawRespHeaders, String(data.body ?? ''), rules)
        : { headers: rawRespHeaders, body: String(data.body ?? '') };

      const enrichedHeaders: HeaderPair[] = rewritten.headers.map((h) => ({
        name: h.name,
        value: h.value,
        summary: summarizeHeader(h.name, h.value),
      }));

      setLoaded({
        url: data.url,
        status: data.status,
        statusText: data.statusText || '',
        contentType: data.contentType || '',
        elapsedMs: data.elapsedMs || 0,
        sizeBytes: data.sizeBytes || rewritten.body.length,
        headers: enrichedHeaders,
        body: rewritten.body,
      });

      if (proxyEnabled) {
        const u = new URL(data.url);
        const scheme: 'http' | 'https' = u.protocol === 'http:' ? 'http' : 'https';
        const mime = extractMime(data.contentType || '');
        onRecordExchange({
          id: `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
          timestamp: Date.now(),
          protocol: detectProtocol(data.url, enrichedHeaders),
          method: 'GET',
          scheme,
          host: u.host,
          path: `${u.pathname || '/'}${u.search || ''}`,
          url: u.href,
          status: data.status,
          elapsedMs: data.elapsedMs ?? null,
          mime,
          sizeBytes: data.sizeBytes ?? rewritten.body.length,
          requestHeaders: [
            { name: 'Host', value: u.host },
            { name: 'User-Agent', value: ua },
          ],
          responseHeaders: enrichedHeaders,
          requestBody: '',
          responseBody: rewritten.body,
          rules: reviewExchange(scheme, 'GET', data.status, mime, enrichedHeaders),
          source: 'browser',
        });
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to load URL.');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 10, flex: 1 }}>
      {/* Top URL bar matching video */}
      <form
        className="browser-bar-row"
        onSubmit={(e) => {
          e.preventDefault();
          void navigate();
        }}
      >
        <div className="browser-url-pill">
          <Search size={16} color="var(--gold)" />
          <input
            placeholder="Search or enter URL"
            value={address}
            onChange={(e) => setAddress(e.target.value)}
          />
        </div>
        <button type="submit" className="browser-go-pill" disabled={loading}>
          {loading ? '…' : 'Go'}
        </button>
      </form>

      {/* Secondary toolbar row matching video */}
      <div className="browser-tools-row">
        <div className="row" style={{ gap: 6, flexWrap: 'nowrap' }}>
          <button
            className="browser-tool-chip"
            title="Switch search engine"
            onClick={() => {
              const next = (engineIdx + 1) % ENGINES.length;
              setEngineIdx(next);
              onNotify(`Search engine: ${ENGINES[next].label}`);
            }}
          >
            <span
              style={{
                width: 6,
                height: 6,
                borderRadius: '50%',
                background: 'var(--gold)',
              }}
            />
            <span style={{ color: activeEngine.color, fontWeight: 800 }}>{activeEngine.badge}</span>
          </button>
          <button
            className="browser-tool-chip"
            title="Quick sample target"
            onClick={() => void navigate('https://example.com')}
          >
            <LayoutGrid size={14} />
          </button>
          <button
            className="browser-tool-chip"
            title="Reload"
            onClick={() => void navigate()}
            disabled={!address || loading}
          >
            <RotateCw size={14} />
          </button>
        </div>

        <div className="row" style={{ gap: 6, flexWrap: 'nowrap' }}>
          <button
            className={`browser-tool-chip ${showSource ? 'active' : ''}`}
            style={{ background: 'transparent', borderColor: 'transparent', padding: '6px 4px' }}
            onClick={() => {
              if (!loaded) {
                onNotify('Load a page first to inspect DOM source.');
                return;
              }
              setShowSource((v) => !v);
            }}
          >
            Source
          </button>
          <button
            className="browser-tool-chip active"
            onClick={() => {
              setDesktopMode((v) => !v);
              onNotify(!desktopMode ? 'Desktop viewport' : 'Mobile viewport');
            }}
          >
            {desktopMode ? 'Desktop' : 'Mobile'}
          </button>
          <button
            className="browser-tool-chip clear-gold"
            onClick={() => {
              setLoaded(null);
              setError(null);
              setAddress('');
              setShowSource(false);
              onNotify('Cleared browser session.');
            }}
          >
            Clear <Flame size={13} color="var(--gold)" />
          </button>
        </div>
      </div>

      {error && (
        <div className="glass-card" style={{ borderColor: 'rgba(230,111,120,0.45)', color: 'var(--error)', fontSize: 12.5 }}>
          {error}
        </div>
      )}

      {!loaded ? (
        <div className="browser-hero">
          <div className="browser-globe-box">
            <Globe size={38} color="var(--gold)" strokeWidth={1.6} />
          </div>
          <div>
            <h1 className="browser-hero-title">T4X BROWSER</h1>
            <p className="browser-hero-sub">Private · Intercept-Ready · Non-Root</p>
          </div>
          <form
            className="browser-center-search"
            onSubmit={(e) => {
              e.preventDefault();
              void navigate();
            }}
          >
            <Search size={16} color="var(--muted)" />
            <input
              placeholder="Tap anywhere to search or enter URL......"
              value={address}
              onChange={(e) => setAddress(e.target.value)}
            />
          </form>
          <div className="hero-badge-row">
            <span className="hero-mini-pill">
              <span className="hero-dot" />
              JS Engine Ready
            </span>
            <span className="hero-mini-pill">
              <span className="hero-dot green" />
              Authorized Testing Only
            </span>
          </div>
        </div>
      ) : (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div className="row-between">
            <span style={{ fontFamily: 'var(--mono)', fontSize: 12, color: statusColorHex(loaded.status), fontWeight: 700 }}>
              HTTP {loaded.status} · {loaded.elapsedMs}ms · {formatBytes(loaded.sizeBytes)}
            </span>
            <button
              className="btn-glass"
              style={{ padding: '5px 10px', fontSize: 11.5 }}
              onClick={() => {
                const u = new URL(loaded.url);
                onSendToRepeater(
                  `GET ${u.pathname || '/'}${u.search || ''} HTTP/1.1\nHost: ${u.host}\n\n`,
                  u.protocol === 'http:' ? 'http' : 'https'
                );
              }}
            >
              <Send size={12} /> Repeater
            </button>
          </div>
          {showSource ? (
            <pre className="code-box" style={{ maxHeight: 440 }}>
              {prettyPrintBody(loaded.body, loaded.contentType)}
            </pre>
          ) : (
            <iframe
              className="browser-frame"
              sandbox=""
              title="Page preview"
              srcDoc={loaded.body}
            />
          )}
        </div>
      )}
    </div>
  );
};
