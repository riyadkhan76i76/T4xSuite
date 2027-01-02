import React, { useEffect, useRef, useState } from 'react';
import { FolderTree, Plus, Shield, Wrench, X } from 'lucide-react';
import type { Exchange, MatchReplaceRule, MatchReplaceType, PausedExchange } from '../core/types';
import { MATCH_REPLACE_LABELS, validateMatchReplaceRule } from '../core/matchReplace';
import { RULES } from '../core/har';
import { trafficWorker, type SitemapGroupData } from '../lib/trafficWorkerClient';

interface ProxyTabProps {
  proxyEnabled: boolean;
  onToggleProxy: () => void;
  interceptRequests: boolean;
  onToggleIntercept: () => void;
  interceptResponses: boolean;
  onToggleInterceptResponses: () => void;
  rules: MatchReplaceRule[];
  onChangeRules: (next: MatchReplaceRule[]) => void;
  paused: PausedExchange[];
  exchanges: Exchange[];
  onSendToRepeater: (raw: string, scheme: 'http' | 'https') => void;
  onNotify: (msg: string) => void;
}

export const ProxyTab: React.FC<ProxyTabProps> = ({
  proxyEnabled,
  onToggleProxy,
  interceptRequests,
  onToggleIntercept,
  interceptResponses,
  onToggleInterceptResponses,
  rules,
  onChangeRules,
  paused,
  exchanges,
  onSendToRepeater,
  onNotify,
}) => {
  const [section, setSection] = useState<'config' | 'request' | 'sitemap'>('config');
  const [mode, setMode] = useState<'inapp' | 'vpn'>('inapp');
  const [showAddForm, setShowAddForm] = useState(false);
  const [newRule, setNewRule] = useState<{
    type: MatchReplaceType;
    match: string;
    replace: string;
    comment: string;
    isRegex: boolean;
  }>({
    type: 'REQUEST_HEADER',
    match: '',
    replace: '',
    comment: '',
    isRegex: false,
  });
  const [ruleError, setRuleError] = useState<string | null>(null);
  const [editedDrafts, setEditedDrafts] = useState<Record<string, string>>({});

  const activeCount = rules.filter((r) => r.enabled).length;
  const sitemapSeqRef = useRef(0);
  const [sitemapGroups, setSitemapGroups] = useState<SitemapGroupData[]>([]);

  useEffect(() => {
    if (section !== 'sitemap') return;
    const seq = ++sitemapSeqRef.current;
    void trafficWorker.buildSitemap(exchanges).then((groups) => {
      if (seq !== sitemapSeqRef.current) return;
      setSitemapGroups(groups);
    });
  }, [section, exchanges]);

  const addRule = () => {
    const candidate: MatchReplaceRule = {
      id: `rule-${Date.now()}`,
      enabled: true,
      ...newRule,
    };
    const err = validateMatchReplaceRule(candidate);
    if (err) {
      setRuleError(err);
      return;
    }
    setRuleError(null);
    onChangeRules([candidate, ...rules]);
    setNewRule({ type: 'REQUEST_HEADER', match: '', replace: '', comment: '', isRegex: false });
    setShowAddForm(false);
    onNotify('Added Match & Replace rule.');
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      <div>
        <h1 className="screen-title">Proxy</h1>
        <p className="screen-sub">Traffic control / local workspace</p>
      </div>

      {/* Exact 3-pill segmented bar matching video */}
      <div className="seg-bar">
        <button
          className={`seg-btn ${section === 'config' ? 'active-gold' : ''}`}
          onClick={() => setSection('config')}
        >
          <Wrench size={14} /> Config
        </button>
        <button
          className={`seg-btn ${section === 'request' ? 'active-gold' : ''}`}
          onClick={() => setSection('request')}
        >
          <Shield size={14} /> Intercept ({paused.length})
        </button>
        <button
          className={`seg-btn ${section === 'sitemap' ? 'active-gold' : ''}`}
          onClick={() => setSection('sitemap')}
        >
          <FolderTree size={14} /> Sitemap
        </button>
      </div>

      {section === 'config' && (
        <>
          {/* Mode Switcher */}
          <div className="seg-bar">
            <button
              className={`seg-btn ${mode === 'inapp' ? 'active-blue' : ''}`}
              onClick={() => setMode('inapp')}
            >
              In-App Browser
            </button>
            <button
              className={`seg-btn ${mode === 'vpn' ? 'active-blue' : ''}`}
              onClick={() => {
                setMode('vpn');
                onNotify('External per-app VPN requires the Android APK build.');
              }}
            >
              External Apps (VPN)
            </button>
          </div>

          {/* Proxy Status Card matching video */}
          <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <div>
              <div className="row" style={{ gap: 8 }}>
                <span
                  style={{
                    width: 8,
                    height: 8,
                    borderRadius: '50%',
                    background: proxyEnabled ? 'var(--success)' : 'var(--text)',
                  }}
                />
                <strong style={{ fontSize: 16 }}>
                  {proxyEnabled ? 'Proxy running' : 'Proxy stopped'}
                </strong>
              </div>
              <div className="muted" style={{ marginTop: 4 }}>
                {mode === 'inapp'
                  ? 'Loopback browser proxy · selected-app VPN is separate'
                  : 'Per-app VPN routing is available in the native Android APK'}
              </div>
            </div>

            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                flexWrap: 'wrap',
                gap: 10,
                padding: '10px 14px',
                borderRadius: 12,
                background: 'rgba(8, 11, 16, 0.72)',
                border: '1px solid rgba(255, 255, 255, 0.08)',
              }}
            >
              <strong style={{ fontSize: 14, color: 'var(--text)', fontFamily: 'var(--mono)' }}>
                {paused.length}
              </strong>
              <span className="muted" style={{ fontSize: 11.5, letterSpacing: '0.08em' }}>
                PAUSED
              </span>
              <span style={{ flex: 1 }} />
              <label className="row" style={{ gap: 6, fontSize: 11.5, color: 'var(--secondary)', cursor: 'pointer' }}>
                <input
                  type="checkbox"
                  checked={interceptRequests}
                  onChange={onToggleIntercept}
                />
                Req Intercept
              </label>
              <label className="row" style={{ gap: 6, fontSize: 11.5, color: 'var(--secondary)', cursor: 'pointer' }}>
                <input
                  type="checkbox"
                  checked={interceptResponses}
                  onChange={onToggleInterceptResponses}
                />
                Resp Intercept
              </label>
            </div>

            <button
              className={`btn-glass ${proxyEnabled ? 'btn-danger-soft' : ''}`}
              style={{ width: '100%', padding: '12px 14px', fontSize: 14, fontWeight: 700 }}
              onClick={onToggleProxy}
            >
              {proxyEnabled ? 'Stop proxy' : 'Start proxy'}
            </button>
          </div>

          {/* Match & Replace Card matching video */}
          <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div className="row-between">
              <div className="row" style={{ gap: 8 }}>
                <strong style={{ fontSize: 15.5 }}>Match &amp; Replace</strong>
                <span
                  style={{
                    fontSize: 11,
                    padding: '2px 8px',
                    borderRadius: 999,
                    background: 'rgba(255, 255, 255, 0.06)',
                    border: '1px solid rgba(255, 255, 255, 0.08)',
                    color: 'var(--secondary)',
                  }}
                >
                  {activeCount} active
                </span>
              </div>
              <button
                className="btn-glass btn-gold-outline"
                style={{ padding: '7px 12px', fontSize: 12 }}
                onClick={() => setShowAddForm((v) => !v)}
              >
                <Plus size={13} /> Add Rule
              </button>
            </div>

            <p className="muted" style={{ margin: 0, lineHeight: 1.45 }}>
              Auto-modify HTTP and inspected HTTPS requests/responses on the fly.
            </p>

            {showAddForm && (
              <div
                style={{
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 8,
                  padding: 12,
                  borderRadius: 14,
                  background: 'rgba(8, 11, 16, 0.9)',
                  border: '1px solid var(--border-gold)',
                }}
              >
                <select
                  className="select"
                  value={newRule.type}
                  onChange={(e) => setNewRule({ ...newRule, type: e.target.value as MatchReplaceType })}
                >
                  {Object.entries(MATCH_REPLACE_LABELS).map(([k, label]) => (
                    <option key={k} value={k}>
                      {label}
                    </option>
                  ))}
                </select>
                <input
                  className="input"
                  placeholder="Match (blank to add header)"
                  value={newRule.match}
                  onChange={(e) => setNewRule({ ...newRule, match: e.target.value })}
                />
                <input
                  className="input"
                  placeholder="Replace (e.g. X-Forwarded-For: 127.0.0.1)"
                  value={newRule.replace}
                  onChange={(e) => setNewRule({ ...newRule, replace: e.target.value })}
                />
                <div className="row-between">
                  <input
                    className="input"
                    style={{ flex: 1 }}
                    placeholder="Comment"
                    value={newRule.comment}
                    onChange={(e) => setNewRule({ ...newRule, comment: e.target.value })}
                  />
                  <label className="row" style={{ fontSize: 12, color: 'var(--secondary)' }}>
                    <input
                      type="checkbox"
                      checked={newRule.isRegex}
                      onChange={(e) => setNewRule({ ...newRule, isRegex: e.target.checked })}
                    />
                    Regex
                  </label>
                </div>
                {ruleError && <div style={{ color: 'var(--error)', fontSize: 11.5 }}>{ruleError}</div>}
                <div className="row" style={{ justifyContent: 'flex-end' }}>
                  <button className="btn-glass" onClick={() => setShowAddForm(false)}>
                    Cancel
                  </button>
                  <button className="btn-glass btn-gold-solid" onClick={addRule}>
                    Save rule
                  </button>
                </div>
              </div>
            )}

            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {rules.map((r) => (
                <div key={r.id} className="rule-card">
                  <button
                    className={`rule-on-btn ${r.enabled ? 'on' : ''}`}
                    onClick={() =>
                      onChangeRules(rules.map((item) => (item.id === r.id ? { ...item, enabled: !item.enabled } : item)))
                    }
                  >
                    <span
                      style={{
                        width: 6,
                        height: 6,
                        borderRadius: '50%',
                        background: 'currentColor',
                      }}
                    />
                    {r.enabled ? 'On' : 'Off'}
                  </button>
                  <div className="rule-meta">
                    <div className="row" style={{ gap: 5, flexWrap: 'nowrap', overflow: 'hidden' }}>
                      <span className="rule-type-pill">{MATCH_REPLACE_LABELS[r.type]}</span>
                      {r.isRegex && <span className="rule-regex-pill">Regex</span>}
                      <span className="rule-title">{r.comment || 'Rule'}</span>
                    </div>
                    <div className="rule-preview">
                      {r.match ? `${r.match} → ${r.replace || '(strip)'}` : `+ Add: ${r.replace}`}
                    </div>
                  </div>
                  <button
                    className="icon-circle-btn"
                    style={{ width: 28, height: 28 }}
                    aria-label="Delete rule"
                    onClick={() => onChangeRules(rules.filter((item) => item.id !== r.id))}
                  >
                    <X size={13} />
                  </button>
                </div>
              ))}
            </div>
          </div>
        </>
      )}

      {section === 'request' && (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="row-between" style={{ flexWrap: 'wrap', gap: 8 }}>
            <div className="row" style={{ gap: 12 }}>
              <label className="row" style={{ gap: 6, fontSize: 12, color: 'var(--secondary)', cursor: 'pointer' }}>
                <input type="checkbox" checked={interceptRequests} onChange={onToggleIntercept} />
                Requests
              </label>
              <label className="row" style={{ gap: 6, fontSize: 12, color: 'var(--secondary)', cursor: 'pointer' }}>
                <input type="checkbox" checked={interceptResponses} onChange={onToggleInterceptResponses} />
                Responses
              </label>
            </div>
            {paused.length > 0 && (
              <div className="row" style={{ gap: 6 }}>
                <button
                  className="btn-glass btn-danger-soft"
                  style={{ padding: '6px 10px', fontSize: 11.5 }}
                  onClick={() => {
                    paused.forEach((p) => p.resolve('drop'));
                    setEditedDrafts({});
                    onNotify(`Dropped ${paused.length} item(s).`);
                  }}
                >
                  Drop All
                </button>
                <button
                  className="btn-glass btn-gold-solid"
                  style={{ padding: '6px 10px', fontSize: 11.5 }}
                  onClick={() => {
                    paused.forEach((p) => {
                      const original = p.kind === 'response' ? (p.rawResponse ?? '') : p.rawRequest;
                      p.resolve('forward', editedDrafts[p.id] ?? original);
                    });
                    setEditedDrafts({});
                    onNotify(`Forwarded ${paused.length} item(s).`);
                  }}
                >
                  Forward All
                </button>
              </div>
            )}
          </div>

          {paused.length === 0 ? (
            <div style={{ textAlign: 'center', padding: '42px 12px' }}>
              <Shield size={28} color="var(--gold)" />
              <div style={{ fontWeight: 700, marginTop: 10 }}>No paused requests or responses</div>
              <p className="muted" style={{ margin: '4px 0 0' }}>
                Turn on Requests or Responses intercept above, then browse a URL or send from Repeater to edit and Forward/Drop inline.
              </p>
            </div>
          ) : (
            paused.map((item) => {
              const isResp = item.kind === 'response';
              const initial = isResp ? (item.rawResponse ?? '') : item.rawRequest;
              const draft = editedDrafts[item.id] ?? initial;
              return (
                <div
                  key={item.id}
                  style={{
                    border: `1px solid ${isResp ? 'rgba(120, 185, 232, 0.55)' : 'var(--border-gold)'}`,
                    borderRadius: 16,
                    padding: 12,
                    background: 'rgba(10, 14, 20, 0.92)',
                    display: 'flex',
                    flexDirection: 'column',
                    gap: 10,
                  }}
                >
                  <div className="row-between">
                    <span
                      className="sev-badge"
                      style={{
                        background: isResp ? 'rgba(120,185,232,0.18)' : 'rgba(214,181,109,0.2)',
                        color: isResp ? '#78B9E8' : 'var(--gold)',
                        borderColor: isResp ? 'rgba(120,185,232,0.4)' : 'var(--border-gold)',
                      }}
                    >
                      {isResp ? `RESPONSE ${item.status ?? ''}` : `REQUEST ${item.method}`}
                    </span>
                    <div className="row">
                      <button
                        className="btn-glass btn-danger-soft"
                        onClick={() => item.resolve('drop')}
                      >
                        Drop
                      </button>
                      <button
                        className="btn-glass btn-gold-solid"
                        onClick={() => item.resolve('forward', draft)}
                      >
                        Forward
                      </button>
                    </div>
                  </div>
                  <div style={{ fontFamily: 'var(--mono)', fontSize: 11.5, color: isResp ? '#78B9E8' : 'var(--gold)', wordBreak: 'break-all' }}>
                    {item.url}
                  </div>
                  <textarea
                    className="textarea"
                    rows={8}
                    value={draft}
                    onChange={(e) => setEditedDrafts({ ...editedDrafts, [item.id]: e.target.value })}
                  />
                </div>
              );
            })
          )}
        </div>
      )}

      {section === 'sitemap' && (
        <div className="glass-card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {sitemapGroups.length === 0 ? (
            <div style={{ textAlign: 'center', padding: '42px 12px' }}>
              <FolderTree size={28} color="var(--gold)" />
              <div style={{ fontWeight: 700, marginTop: 10 }}>Sitemap is empty</div>
              <p className="muted" style={{ margin: '4px 0 0' }}>
                Start the proxy and browse a URL or load a HAR capture in History.
              </p>
            </div>
          ) : (
            sitemapGroups.map((group) => (
              <div
                key={group.host}
                style={{
                  border: '1px solid rgba(255,255,255,0.08)',
                  borderRadius: 14,
                  padding: 10,
                  background: 'rgba(10, 14, 20, 0.85)',
                }}
              >
                <div className="row-between" style={{ marginBottom: 6 }}>
                  <strong style={{ color: 'var(--gold)', fontFamily: 'var(--mono)', fontSize: 12.5 }}>
                    {group.host}
                  </strong>
                  <span className="muted">{group.entries.length} paths</span>
                </div>
                <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                  {group.entries.map((ex) => (
                    <div key={`${ex.method}-${ex.path}`} className="row-between">
                      <div className="row" style={{ gap: 6, minWidth: 0 }}>
                        <span style={{ fontFamily: 'var(--mono)', fontSize: 11, fontWeight: 700 }}>
                          {ex.method}
                        </span>
                        <span style={{ fontFamily: 'var(--mono)', fontSize: 11.5, color: 'var(--secondary)', wordBreak: 'break-all' }}>
                          {ex.path}
                        </span>
                        {ex.rules.map((r) => (
                          <span key={r} className={`sev-badge sev-${RULES[r].severity}`}>
                            {RULES[r].severity}
                          </span>
                        ))}
                      </div>
                      <button
                        className="btn-glass"
                        style={{ padding: '4px 8px', fontSize: 11 }}
                        onClick={() =>
                          onSendToRepeater(
                            `${ex.method} ${ex.path} HTTP/1.1\nHost: ${ex.host}\n\n${ex.requestBody || ''}`,
                            ex.scheme
                          )
                        }
                      >
                        Send
                      </button>
                    </div>
                  ))}
                </div>
              </div>
            ))
          )}
        </div>
      )}
    </div>
  );
};
