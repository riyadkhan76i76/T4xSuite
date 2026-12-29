import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Download,
  Filter,
  Search,
  Send,
  Sparkles,
  Trash2,
  Upload,
  X,
} from 'lucide-react';
import type { Exchange, Finding, ProtocolFilter } from '../core/types';
import { RULES, buildMarkdownReport } from '../core/har';
import { exchangeToRawRequest, formatBytes, methodColorHex, prettyPrintBody, statusColorHex } from '../core/httpEditor';
import { trafficWorker } from '../lib/trafficWorkerClient';

interface HistoryTabProps {
  exchanges: Exchange[];
  onLoadExchanges: (next: Exchange[], replace: boolean, message: string) => void;
  onDeleteExchange: (id: string) => void;
  onClearExchanges: () => void;
  onSendToRepeater: (raw: string, scheme: 'http' | 'https') => void;
  onSendToComparer: (slot: 'a' | 'b', text: string) => void;
  onNotify: (msg: string) => void;
}

const PAGE_SIZE = 120;

export const HistoryTab: React.FC<HistoryTabProps> = ({
  exchanges,
  onLoadExchanges,
  onDeleteExchange,
  onClearExchanges,
  onSendToRepeater,
  onSendToComparer,
  onNotify,
}) => {
  const fileRef = useRef<HTMLInputElement>(null);
  const filterSeqRef = useRef(0);
  const [protocol, setProtocol] = useState<ProtocolFilter>('all');
  const [search, setSearch] = useState('');
  const [showFilters, setShowFilters] = useState(false);
  const [showFindings, setShowFindings] = useState(false);
  const [hideStatic, setHideStatic] = useState(false);
  const [flaggedOnly, setFlaggedOnly] = useState(false);
  const [selected, setSelected] = useState<Exchange | null>(null);
  const [detailSide, setDetailSide] = useState<'request' | 'response'>('response');
  const [visibleCount, setVisibleCount] = useState(PAGE_SIZE);

  const [filteredIds, setFilteredIds] = useState<string[]>([]);
  const [findings, setFindings] = useState<Finding[]>([]);
  const [usedBytes, setUsedBytes] = useState(0);

  const exchangeMap = useMemo(() => {
    const map = new Map<string, Exchange>();
    for (let i = 0; i < exchanges.length; i++) map.set(exchanges[i].id, exchanges[i]);
    return map;
  }, [exchanges]);

  useEffect(() => {
    const seq = ++filterSeqRef.current;
    const delay = search.trim() ? 60 : 0;
    const timer = setTimeout(() => {
      void trafficWorker
        .filterHistory({ protocol, hideStatic, flaggedOnly, search }, exchanges)
        .then((res) => {
          if (seq !== filterSeqRef.current) return;
          setFilteredIds(res.ids);
          setFindings(res.findings);
          setUsedBytes(res.usedBytes);
        });
    }, delay);
    return () => clearTimeout(timer);
  }, [exchanges, protocol, hideStatic, flaggedOnly, search]);

  useEffect(() => {
    setVisibleCount(PAGE_SIZE);
  }, [protocol, hideStatic, flaggedOnly, search]);

  const filtered = useMemo(() => {
    const out: Exchange[] = [];
    for (let i = 0; i < filteredIds.length; i++) {
      const ex = exchangeMap.get(filteredIds[i]);
      if (ex) out.push(ex);
    }
    return out;
  }, [filteredIds, exchangeMap]);

  const visibleRows = useMemo(() => filtered.slice(0, visibleCount), [filtered, visibleCount]);

  const handleLoadDemo = async () => {
    try {
      const resp = await fetch('/api/demo-har');
      if (!resp.ok) throw new Error('Unable to load demo.har');
      const text = await resp.text();
      const parsed = await trafficWorker.parseImportText(text, 'demo');
      onLoadExchanges(parsed, true, `Loaded ${parsed.length} demo exchanges.`);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Demo load failed.');
    }
  };

  const handleSaveSession = () => {
    if (exchanges.length === 0) {
      onNotify('No traffic to save yet.');
      return;
    }
    const blob = new Blob([JSON.stringify(exchanges, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = 't4xsuite-session.json';
    a.click();
    URL.revokeObjectURL(url);
    onNotify('Saved session JSON.');
  };

  const handleImportFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    try {
      const text = await file.text();
      const parsed = await trafficWorker.parseImportText(text, 'har');
      onLoadExchanges(parsed, true, `Loaded ${parsed.length} exchanges.`);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Invalid session/HAR file.');
    }
  };

  const handleExportReport = () => {
    const md = buildMarkdownReport(exchanges);
    const blob = new Blob([md], { type: 'text/markdown' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = 't4xsuite-passive-review.md';
    a.click();
    URL.revokeObjectURL(url);
    onNotify('Exported passive review Markdown report.');
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 11 }}>
      {/* Header matching video 00:08 */}
      <div className="row-between">
        <h1 className="screen-title">History</h1>
        <div className="row" style={{ gap: 8 }}>
          <button
            className="icon-circle-btn gold"
            title="Passive security review findings"
            onClick={() => {
              setShowFindings((v) => !v);
              setShowFilters(false);
            }}
          >
            <Sparkles size={16} />
          </button>
          <button
            className="icon-circle-btn red"
            title="Filters"
            onClick={() => {
              setShowFilters((v) => !v);
              setShowFindings(false);
            }}
          >
            <Filter size={15} />
          </button>
        </div>
      </div>

      {/* Search pill matching video */}
      <div className="glass-pill-input">
        <Search size={15} color="var(--muted)" />
        <input
          placeholder="Search URL, headers and request/response"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
        />
      </div>

      {/* Retention counter */}
      <div className="muted" style={{ fontFamily: 'var(--mono)', fontSize: 11.5 }}>
        {exchanges.length} / 10,000 retained · {(usedBytes / 1048576).toFixed(1)} / 48 MiB
      </div>

      {/* 3-button action bar matching video */}
      <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', gap: 8 }}>
        <button className="btn-glass" style={{ padding: '9px 6px', fontSize: 12 }} onClick={handleSaveSession}>
          <Download size={13} /> Save session
        </button>
        <button
          className="btn-glass"
          style={{ padding: '9px 6px', fontSize: 12 }}
          onClick={() => fileRef.current?.click()}
        >
          <Upload size={13} /> Load session
        </button>
        <button
          className="btn-glass btn-danger-soft"
          style={{ padding: '9px 6px', fontSize: 12 }}
          onClick={onClearExchanges}
        >
          <Trash2 size={13} /> Clear history
        </button>
        <input
          ref={fileRef}
          type="file"
          accept=".har,.json,application/json"
          hidden
          onChange={(e) => void handleImportFile(e)}
        />
      </div>

      {/* Protocol 5-pill bar matching video */}
      <div className="seg-bar">
        {(
          [
            ['all', 'All'],
            ['http', 'HTTP'],
            ['ws', 'WebSocket'],
            ['sse', 'SSE'],
            ['grpc', 'gRPC'],
          ] as Array<[ProtocolFilter, string]>
        ).map(([id, label]) => (
          <button
            key={id}
            className={`seg-btn ${protocol === id ? 'active-gold' : ''}`}
            style={{ padding: '8px 4px', fontSize: 11.5 }}
            onClick={() => setProtocol(id)}
          >
            {label}
          </button>
        ))}
      </div>

      {showFilters && (
        <div className="glass-card row" style={{ gap: 8 }}>
          <button
            className={`btn-glass ${hideStatic ? 'btn-gold-outline' : ''}`}
            onClick={() => setHideStatic((v) => !v)}
          >
            Hide static assets
          </button>
          <button
            className={`btn-glass ${flaggedOnly ? 'btn-gold-outline' : ''}`}
            onClick={() => setFlaggedOnly((v) => !v)}
          >
            Flagged only
          </button>
          <button className="btn-glass" onClick={() => void handleLoadDemo()}>
            Load demo.har
          </button>
        </div>
      )}

      {showFindings && (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div className="row-between">
            <strong style={{ fontSize: 14, color: 'var(--gold)' }}>
              Passive Security Checks ({findings.length})
            </strong>
            <button
              className="btn-glass"
              style={{ padding: '4px 9px', fontSize: 11 }}
              onClick={handleExportReport}
              disabled={exchanges.length === 0}
            >
              Export .md
            </button>
          </div>
          {findings.length === 0 ? (
            <p className="muted" style={{ margin: 0 }}>
              No review candidates flagged yet. Load traffic or browse a target.
            </p>
          ) : (
            findings.map((f) => (
              <div
                key={f.rule.id}
                style={{
                  border: '1px solid rgba(255,255,255,0.08)',
                  borderRadius: 12,
                  padding: 10,
                  background: 'rgba(10,14,20,0.85)',
                }}
              >
                <div className="row-between">
                  <div className="row" style={{ gap: 6 }}>
                    <span className={`sev-badge sev-${f.rule.severity}`}>{f.rule.severity}</span>
                    <strong style={{ fontSize: 12.5 }}>{f.rule.title}</strong>
                  </div>
                  <span className="muted">{f.count}×</span>
                </div>
                <p className="muted" style={{ margin: '5px 0 0', fontSize: 11.5 }}>
                  {f.rule.action}
                </p>
              </div>
            ))
          )}
        </div>
      )}

      {/* Empty state text matching video */}
      {filtered.length === 0 ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10, marginTop: 4 }}>
          <div className="muted" style={{ fontSize: 12.5 }}>
            No traffic yet · Start proxy to capture traffic
          </div>
          <div
            style={{
              display: 'grid',
              gridTemplateColumns: '64px 56px 1fr',
              fontSize: 10.5,
              fontFamily: 'var(--mono)',
              letterSpacing: '0.06em',
              color: 'var(--muted)',
              padding: '6px 4px',
              borderBottom: '1px solid rgba(255,255,255,0.08)',
            }}
          >
            <span>METHOD</span>
            <span>STATUS</span>
            <span>HOST / PATH</span>
          </div>
          <button
            className="btn-glass btn-gold-outline"
            style={{ alignSelf: 'flex-start', marginTop: 8, fontSize: 12 }}
            onClick={() => void handleLoadDemo()}
          >
            Load bundled demo.har
          </button>
        </div>
      ) : selected ? (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div className="row-between">
            <div className="row" style={{ gap: 6 }}>
              <button
                className={`btn-glass ${detailSide === 'request' ? 'btn-gold-outline' : ''}`}
                style={{ padding: '5px 11px', fontSize: 11.5 }}
                onClick={() => setDetailSide('request')}
              >
                Request
              </button>
              <button
                className={`btn-glass ${detailSide === 'response' ? 'btn-gold-outline' : ''}`}
                style={{ padding: '5px 11px', fontSize: 11.5 }}
                onClick={() => setDetailSide('response')}
              >
                Response
              </button>
            </div>
            <div className="row" style={{ gap: 6 }}>
              <button
                className="btn-glass btn-gold-solid"
                style={{ padding: '5px 10px', fontSize: 11.5 }}
                onClick={() => onSendToRepeater(exchangeToRawRequest(selected), selected.scheme)}
              >
                <Send size={11} /> Repeater
              </button>
              <button
                className="icon-circle-btn"
                style={{ width: 30, height: 30 }}
                onClick={() => setSelected(null)}
              >
                <X size={14} />
              </button>
            </div>
          </div>

          <div
            style={{
              fontFamily: 'var(--mono)',
              fontSize: 11.5,
              wordBreak: 'break-all',
              color: 'var(--secondary)',
            }}
          >
            <strong style={{ color: methodColorHex(selected.method) }}>{selected.method}</strong> {selected.url}
          </div>

          <div className="row" style={{ gap: 6 }}>
            <button
              className="btn-glass"
              style={{ padding: '4px 9px', fontSize: 11 }}
              onClick={() =>
                onSendToComparer(
                  'a',
                  detailSide === 'request' ? exchangeToRawRequest(selected) : selected.responseBody
                )
              }
            >
              Comparer A
            </button>
            <button
              className="btn-glass"
              style={{ padding: '4px 9px', fontSize: 11 }}
              onClick={() =>
                onSendToComparer(
                  'b',
                  detailSide === 'request' ? exchangeToRawRequest(selected) : selected.responseBody
                )
              }
            >
              Comparer B
            </button>
            {selected.rules.map((r) => (
              <span key={r} className={`sev-badge sev-${RULES[r].severity}`}>
                {RULES[r].title}
              </span>
            ))}
          </div>

          <div style={{ maxHeight: 190, overflowY: 'auto', borderRadius: 10, border: '1px solid var(--stroke)', background: 'var(--editor)' }}>
            <table className="kv-table">
              <tbody>
                {(detailSide === 'request' ? selected.requestHeaders : selected.responseHeaders).map((h, i) => (
                  <tr key={`${h.name}-${i}`}>
                    <td>{h.name}</td>
                    <td>{h.value}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          <pre className="code-box" style={{ maxHeight: 220 }}>
            {detailSide === 'request'
              ? selected.requestBody || '(empty request body)'
              : selected.responseBody
                ? prettyPrintBody(selected.responseBody, selected.mime)
                : '(no body captured)'}
          </pre>
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
          <div
            style={{
              display: 'grid',
              gridTemplateColumns: '64px 52px 1fr 22px',
              fontSize: 10.5,
              fontFamily: 'var(--mono)',
              letterSpacing: '0.06em',
              color: 'var(--muted)',
              padding: '4px 6px',
              borderBottom: '1px solid rgba(255,255,255,0.08)',
            }}
          >
            <span>METHOD</span>
            <span>STAT</span>
            <span>HOST / PATH</span>
            <span />
          </div>
          {visibleRows.map((ex) => (
            <button
              key={ex.id}
              className="glass-card"
              style={{
                padding: '9px 8px',
                borderRadius: 12,
                display: 'grid',
                gridTemplateColumns: '64px 52px 1fr 22px',
                alignItems: 'center',
                gap: 4,
                textAlign: 'left',
                cursor: 'pointer',
              }}
              onClick={() => setSelected(ex)}
            >
              <span
                style={{
                  fontFamily: 'var(--mono)',
                  fontSize: 11,
                  fontWeight: 800,
                  color: methodColorHex(ex.method),
                }}
              >
                {ex.method}
              </span>
              <span
                style={{
                  fontFamily: 'var(--mono)',
                  fontSize: 11.5,
                  fontWeight: 700,
                  color: statusColorHex(ex.status),
                }}
              >
                {ex.status || 'ERR'}
              </span>
              <span
                style={{
                  fontFamily: 'var(--mono)',
                  fontSize: 11.5,
                  color: 'var(--text)',
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
              >
                {ex.host}
                <span style={{ color: 'var(--muted)' }}>{ex.path}</span>
                <span style={{ display: 'block', fontSize: 10, color: 'var(--muted)' }}>
                  {formatBytes(ex.sizeBytes)} · {ex.elapsedMs ?? 0}ms
                  {ex.rules.length > 0 ? ` · ${ex.rules.length} check(s)` : ''}
                </span>
              </span>
              <span
                role="button"
                tabIndex={0}
                style={{ color: 'var(--muted)', textAlign: 'center', fontSize: 16 }}
                onClick={(ev) => {
                  ev.stopPropagation();
                  onDeleteExchange(ex.id);
                }}
                onKeyDown={(ev) => {
                  if (ev.key === 'Enter') {
                    ev.stopPropagation();
                    onDeleteExchange(ex.id);
                  }
                }}
              >
                ×
              </span>
            </button>
          ))}
          {filtered.length > visibleCount && (
            <button
              className="btn-glass"
              style={{ alignSelf: 'center', marginTop: 4, fontSize: 12 }}
              onClick={() => setVisibleCount((c) => c + PAGE_SIZE)}
            >
              Show {Math.min(PAGE_SIZE, filtered.length - visibleCount)} more ({filtered.length - visibleCount} remaining)
            </button>
          )}
        </div>
      )}
    </div>
  );
};
