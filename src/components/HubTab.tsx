import React, { useEffect, useState } from 'react';
import {
  BookOpen,
  ChevronRight,
  Code2,
  Copy,
  Download,
  GitFork,
  KeyRound,
  Search,
  Send,
  Store,
  Terminal,
  Upload,
  Wrench,
} from 'lucide-react';
import type { Exchange, StoreEntry, T4xModule } from '../core/types';
import { analyzeJavaScript, type JsAnalysisResult } from '../core/toolkit';

interface HubTabProps {
  exchanges: Exchange[];
  onSendToRepeater: (raw: string, scheme: 'http' | 'https') => void;
  onSendPayloadsToIntruder: (payloads: string[]) => void;
  onNotify: (msg: string) => void;
}

function renderSimpleMarkdown(md: string): React.ReactNode[] {
  const blocks = md.split(/```/);
  const nodes: React.ReactNode[] = [];
  blocks.forEach((block, bi) => {
    if (bi % 2 === 1) {
      const nl = block.indexOf('\n');
      const code = nl >= 0 ? block.slice(nl + 1) : block;
      nodes.push(
        <pre key={`code-${bi}`}>
          <code>{code.trimEnd()}</code>
        </pre>
      );
      return;
    }
    block.split('\n').forEach((line, li) => {
      const key = `${bi}-${li}`;
      if (line.startsWith('### ')) nodes.push(<h3 key={key}>{line.slice(4)}</h3>);
      else if (line.startsWith('## ')) nodes.push(<h2 key={key}>{line.slice(3)}</h2>);
      else if (line.startsWith('# ')) nodes.push(<h1 key={key}>{line.slice(2)}</h1>);
      else if (line.startsWith('- ')) nodes.push(<li key={key}>{line.slice(2)}</li>);
      else if (line.trim()) nodes.push(<p key={key}>{line}</p>);
    });
  });
  return nodes;
}

function getModuleIcon(mod: T4xModule | StoreEntry) {
  if (mod.id === 'js-analyzer') return <Code2 size={24} strokeWidth={1.7} />;
  if (mod.id === 'subdomain-finder') return <GitFork size={24} strokeWidth={1.7} />;
  if (mod.id === 'ffuf-fuzzer') return <Terminal size={24} strokeWidth={1.7} />;
  if (mod.type === 'payload') return <KeyRound size={24} strokeWidth={1.7} />;
  if (mod.type === 'wiki') return <BookOpen size={24} strokeWidth={1.7} />;
  return <Wrench size={24} strokeWidth={1.7} />;
}

export const HubTab: React.FC<HubTabProps> = ({
  exchanges,
  onSendToRepeater,
  onSendPayloadsToIntruder,
  onNotify,
}) => {
  const [modules, setModules] = useState<T4xModule[]>([]);
  const [store, setStore] = useState<StoreEntry[]>([]);
  const [section, setSection] = useState<'tool' | 'payload' | 'wiki'>('tool');
  const [showStore, setShowStore] = useState(false);
  const [search, setSearch] = useState('');
  const [activeModule, setActiveModule] = useState<T4xModule | null>(null);

  // JS Analyzer state
  const [jsInput, setJsInput] = useState('');
  const [jsResult, setJsResult] = useState<JsAnalysisResult | null>(null);

  // Subdomain Finder state
  const [subDomain, setSubDomain] = useState('');
  const [subLoading, setSubLoading] = useState(false);
  const [subFilter, setSubFilter] = useState('');
  const [subResults, setSubResults] = useState<string[]>([]);
  const [subError, setSubError] = useState<string | null>(null);

  useEffect(() => {
    void (async () => {
      try {
        const [bRes, sRes] = await Promise.all([fetch('/api/hub/builtin'), fetch('/api/hub/store')]);
        const loaded: T4xModule[] = [];
        if (bRes.ok) {
          const bData = (await bRes.json()) as { modules: T4xModule[] };
          loaded.push(...(bData.modules || []));
        }
        if (sRes.ok) {
          const sData = (await sRes.json()) as { modules: StoreEntry[] };
          const entries = sData.modules || [];
          setStore(entries);
          // Pre-show FFUF Web Fuzzer inside Tools grid just like video 00:09
          const ffuf = entries.find((e) => e.id === 'ffuf-fuzzer');
          if (ffuf && !loaded.some((m) => m.id === ffuf.id)) {
            const fRes = await fetch(`/api/hub/store/module?path=${encodeURIComponent(ffuf.path)}`);
            if (fRes.ok) {
              loaded.push((await fRes.json()) as T4xModule);
            }
          }
        }
        setModules(loaded);
      } catch {
        onNotify('Unable to load Hub modules.');
      }
    })();
  }, []);

  const visibleModules = modules.filter((m) => {
    if (m.type !== section) return false;
    if (!search.trim()) return true;
    const q = search.toLowerCase();
    return m.name.toLowerCase().includes(q) || m.description.toLowerCase().includes(q);
  });

  const jsHistory = exchanges.filter(
    (ex) => ex.mime.includes('javascript') || /\.m?js(\?|$)/i.test(ex.path)
  );

  const importLocalT4x = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    try {
      const text = await file.text();
      const parsed = JSON.parse(text) as T4xModule;
      if (parsed.schema !== 't4x-module-v1' || !parsed.id || !parsed.name || !parsed.type) {
        throw new Error('Invalid .t4x module schema.');
      }
      setModules((prev) => [parsed, ...prev.filter((m) => m.id !== parsed.id)]);
      onNotify(`Imported "${parsed.name}" v${parsed.version}.`);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Failed to import .t4x.');
    }
  };

  const installStoreModule = async (entry: StoreEntry) => {
    try {
      const resp = await fetch(`/api/hub/store/module?path=${encodeURIComponent(entry.path)}`);
      if (!resp.ok) throw new Error('Module file unavailable.');
      const mod = (await resp.json()) as T4xModule;
      setModules((prev) => [mod, ...prev.filter((m) => m.id !== mod.id)]);
      setShowStore(false);
      setActiveModule(mod);
      onNotify(`Installed "${mod.name}" v${mod.version}.`);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Install failed.');
    }
  };

  const runSubdomainLookup = async () => {
    const target = subDomain.trim().toLowerCase();
    if (!target) return;
    setSubLoading(true);
    setSubError(null);
    try {
      const resp = await fetch(`/api/crt?domain=${encodeURIComponent(target)}`);
      const data = await resp.json();
      if (!resp.ok || !data.ok) throw new Error(data.error || 'Certificate lookup failed.');
      setSubResults(Array.isArray(data.subdomains) ? data.subdomains : []);
      onNotify(`Found ${data.count} names for ${target}.`);
    } catch (err) {
      setSubError(err instanceof Error ? err.message : 'Lookup failed.');
    } finally {
      setSubLoading(false);
    }
  };

  const filteredSubs = subFilter.trim()
    ? subResults.filter((n) => n.includes(subFilter.trim().toLowerCase()))
    : subResults;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      {/* Header matching video 00:09 */}
      <div className="row-between">
        <h1 className="screen-title" style={{ letterSpacing: '0.02em' }}>
          HUB
        </h1>
        <div className="row" style={{ gap: 8, flexWrap: 'nowrap' }}>
          <label
            className="btn-glass"
            style={{ padding: '7px 12px', fontSize: 12, cursor: 'pointer' }}
          >
            <Upload size={13} /> Import .t4x
            <input type="file" accept=".t4x,.json" hidden onChange={(e) => void importLocalT4x(e)} />
          </label>
          <button
            className="btn-glass btn-gold-outline"
            style={{ padding: '7px 12px', fontSize: 12 }}
            onClick={() => {
              setShowStore((v) => !v);
              setActiveModule(null);
            }}
          >
            Store <Store size={13} />
          </button>
        </div>
      </div>

      {/* 3-pill segmented bar matching video 00:09 */}
      <div className="seg-bar">
        <button
          className={`seg-btn ${section === 'tool' && !showStore ? 'active-outline' : ''}`}
          onClick={() => {
            setSection('tool');
            setShowStore(false);
            setActiveModule(null);
          }}
        >
          <Wrench size={14} /> Tools
        </button>
        <button
          className={`seg-btn ${section === 'payload' && !showStore ? 'active-outline' : ''}`}
          onClick={() => {
            setSection('payload');
            setShowStore(false);
            setActiveModule(null);
          }}
        >
          <KeyRound size={14} /> Payloads
        </button>
        <button
          className={`seg-btn ${section === 'wiki' && !showStore ? 'active-outline' : ''}`}
          onClick={() => {
            setSection('wiki');
            setShowStore(false);
            setActiveModule(null);
          }}
        >
          <BookOpen size={14} /> Wiki
        </button>
      </div>

      {activeModule ? (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="row-between">
            <div>
              <div style={{ fontSize: 11, color: 'var(--gold)', fontFamily: 'var(--mono)' }}>
                {activeModule.type.toUpperCase()} · v{activeModule.version}
              </div>
              <h2 style={{ margin: '2px 0 0', fontSize: 18 }}>{activeModule.name}</h2>
            </div>
            <button
              className="btn-glass"
              style={{ padding: '6px 12px', fontSize: 12 }}
              onClick={() => setActiveModule(null)}
            >
              Back
            </button>
          </div>
          <p className="muted" style={{ margin: 0 }}>
            {activeModule.description}
          </p>

          {activeModule.id === 'js-analyzer' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {jsHistory.length > 0 && (
                <button
                  className="btn-glass"
                  onClick={() => {
                    setJsInput(jsHistory.map((h) => `// ${h.url}\n${h.responseBody}`).join('\n\n'));
                    onNotify(`Loaded ${jsHistory.length} JS file(s) from History.`);
                  }}
                >
                  Load {jsHistory.length} JS file(s) from History
                </button>
              )}
              <textarea
                className="textarea"
                rows={7}
                placeholder="Paste JavaScript source code here..."
                value={jsInput}
                onChange={(e) => setJsInput(e.target.value)}
              />
              <button
                className="btn-glass btn-gold-solid"
                onClick={() => {
                  if (!jsInput.trim()) {
                    onNotify('Paste JavaScript source code first.');
                    return;
                  }
                  setJsResult(analyzeJavaScript(jsInput));
                }}
              >
                Run JSSENTRY Scan
              </button>
              {jsResult && (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <div className="muted" style={{ fontFamily: 'var(--mono)' }}>
                    {jsResult.findings.length} findings · {jsResult.endpoints.length} endpoints · Risk {jsResult.score}/100
                  </div>
                  {jsResult.findings.map((f, idx) => (
                    <div
                      key={idx}
                      style={{
                        border: '1px solid var(--stroke)',
                        borderRadius: 10,
                        padding: 9,
                        background: 'var(--editor)',
                      }}
                    >
                      <div className="row">
                        <span className={`sev-badge sev-${f.severity}`}>{f.severity}</span>
                        <strong style={{ fontSize: 12 }}>{f.title}</strong>
                      </div>
                      <div style={{ fontFamily: 'var(--mono)', fontSize: 11, color: 'var(--gold)', marginTop: 3 }}>
                        line {f.line}: {f.evidence}
                      </div>
                    </div>
                  ))}
                  {jsResult.endpoints.slice(0, 20).map((ep) => (
                    <div
                      key={ep}
                      className="row-between"
                      style={{
                        padding: '6px 8px',
                        borderRadius: 8,
                        background: 'var(--editor)',
                        border: '1px solid var(--stroke)',
                      }}
                    >
                      <span style={{ fontFamily: 'var(--mono)', fontSize: 11, wordBreak: 'break-all' }}>{ep}</span>
                      <button
                        className="btn-glass"
                        style={{ padding: '4px 8px', fontSize: 10.5 }}
                        onClick={() => onSendToRepeater(`GET ${ep} HTTP/1.1\nHost: target.example\n\n`, 'https')}
                      >
                        <Send size={10} />
                      </button>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}

          {activeModule.id === 'subdomain-finder' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div className="row" style={{ flexWrap: 'nowrap' }}>
                <input
                  className="input"
                  placeholder="example.com"
                  value={subDomain}
                  onChange={(e) => setSubDomain(e.target.value)}
                />
                <button
                  className="btn-glass btn-gold-solid"
                  onClick={() => void runSubdomainLookup()}
                  disabled={subLoading}
                >
                  {subLoading ? '…' : 'Find'}
                </button>
              </div>
              {subError && <div style={{ color: 'var(--error)', fontSize: 12 }}>{subError}</div>}
              {subResults.length > 0 && (
                <>
                  <div className="row-between">
                    <input
                      className="input"
                      style={{ flex: 1 }}
                      placeholder="Filter hostnames..."
                      value={subFilter}
                      onChange={(e) => setSubFilter(e.target.value)}
                    />
                    <button
                      className="btn-glass"
                      onClick={() => {
                        const blob = new Blob([filteredSubs.join('\n') + '\n'], { type: 'text/plain' });
                        const url = URL.createObjectURL(blob);
                        const a = document.createElement('a');
                        a.href = url;
                        a.download = `crt-${subDomain}.txt`;
                        a.click();
                        URL.revokeObjectURL(url);
                      }}
                    >
                      <Download size={13} />
                    </button>
                  </div>
                  <pre className="code-box" style={{ maxHeight: 300 }}>
                    {filteredSubs.slice(0, 200).join('\n')}
                  </pre>
                </>
              )}
            </div>
          )}

          {activeModule.type === 'payload' && activeModule.payloads && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <button
                className="btn-glass btn-gold-solid"
                onClick={() => onSendPayloadsToIntruder(activeModule.payloads ?? [])}
              >
                Copy all for Intruder Lite ({activeModule.payloads.length})
              </button>
              {activeModule.payloads.map((p, i) => (
                <div
                  key={i}
                  className="row-between"
                  style={{
                    padding: '7px 9px',
                    borderRadius: 9,
                    border: '1px solid var(--stroke)',
                    background: 'var(--editor)',
                  }}
                >
                  <code style={{ fontFamily: 'var(--mono)', fontSize: 11.5, color: '#f0d99f' }}>{p}</code>
                  <button
                    className="btn-glass"
                    style={{ padding: '4px 7px' }}
                    onClick={() => {
                      void navigator.clipboard.writeText(p);
                      onNotify('Copied payload.');
                    }}
                  >
                    <Copy size={11} />
                  </button>
                </div>
              ))}
            </div>
          )}

          {activeModule.type === 'wiki' && activeModule.content_md && (
            <div className="md-body">{renderSimpleMarkdown(activeModule.content_md)}</div>
          )}

          {activeModule.type === 'tool' &&
            activeModule.id !== 'js-analyzer' &&
            activeModule.id !== 'subdomain-finder' && (
              <pre className="code-box" style={{ maxHeight: 340 }}>
                {JSON.stringify(activeModule, null, 2)}
              </pre>
            )}
        </div>
      ) : showStore ? (
        <div className="hub-grid">
          {store.map((entry) => (
            <button
              key={entry.id}
              className="hub-card"
              onClick={() => void installStoreModule(entry)}
            >
              <div className="hub-card-top">
                <div className="hub-icon-box">{getModuleIcon(entry)}</div>
                <span className="hub-chevron">
                  <ChevronRight size={15} />
                </span>
              </div>
              <div className="hub-card-title">{entry.name}</div>
              <div className="hub-card-desc">{entry.description}</div>
              <div className="hub-card-author">by {entry.author} · v{entry.version}</div>
            </button>
          ))}
        </div>
      ) : (
        <>
          <div className="glass-pill-input">
            <Search size={15} color="var(--muted)" />
            <input
              placeholder={`Search ${section}s...`}
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>

          <div className="hub-grid">
            {visibleModules.map((mod) => (
              <button
                key={mod.id}
                className="hub-card"
                onClick={() => setActiveModule(mod)}
              >
                <div className="hub-card-top">
                  <div className="hub-icon-box">{getModuleIcon(mod)}</div>
                  <span className="hub-chevron">
                    <ChevronRight size={15} />
                  </span>
                </div>
                <div className="hub-card-title">{mod.name}</div>
                <div className="hub-card-desc">{mod.description}</div>
                <div className="hub-card-author">
                  by {mod.author || 'Tausif Zaman'}
                </div>
              </button>
            ))}
          </div>

          <div style={{ textAlign: 'center', marginTop: 12 }}>
            <label
              style={{
                color: 'var(--gold)',
                fontSize: 12.5,
                fontWeight: 600,
                textDecoration: 'underline',
                cursor: 'pointer',
              }}
            >
              Upload your own .t4x tool here
              <input type="file" accept=".t4x,.json" hidden onChange={(e) => void importLocalT4x(e)} />
            </label>
          </div>
        </>
      )}
    </div>
  );
};
