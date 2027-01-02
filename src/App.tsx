import React, { useEffect, useMemo, useState } from 'react';
import {
  ArrowLeftRight,
  Crown,
  Flame,
  History as HistoryIcon,
  Info,
  Network,
} from 'lucide-react';
import type {
  Exchange,
  MatchReplaceRule,
  PausedExchange,
  RepeaterTab as RepeaterTabModel,
  RouteId,
} from './core/types';
import { defaultStarterRules } from './core/matchReplace';
import { BrowserTab } from './components/BrowserTab';
import { ProxyTab } from './components/ProxyTab';
import { HistoryTab } from './components/HistoryTab';
import { RepeaterTab } from './components/RepeaterTab';
import { HubTab } from './components/HubTab';
import { AboutTab } from './components/AboutTab';
import { TagOverlay } from './components/TagOverlay';
import { PWAInstallButton } from './components/PWAInstallButton';
import { OfflineIndicator } from './components/OfflineIndicator';
import { trafficWorker } from './lib/trafficWorkerClient';
import type { TrafficExchange } from './types';

const DEFAULT_REPEATER_REQ = `GET /get HTTP/1.1
Host: httpbin.org
User-Agent: T4xSuite-Web/1.6.0
Accept: application/json

`;

const DOCK_ITEMS: Array<{ id: RouteId; label: string; icon: React.ReactNode }> = [
  { id: 'browser', label: 'Browser', icon: <Flame /> },
  { id: 'proxy', label: 'Proxy', icon: <Network /> },
  { id: 'history', label: 'History', icon: <HistoryIcon /> },
  { id: 'repeater', label: 'Repeater', icon: <ArrowLeftRight /> },
  { id: 'hub', label: 'Hub', icon: <Crown /> },
  { id: 'about', label: 'About', icon: <Info /> },
];

export function App() {
  const [route, setRoute] = useState<RouteId>('browser');
  const [proxyEnabled, setProxyEnabled] = useState(true);
  const [interceptRequests, setInterceptRequests] = useState(false);
  const [interceptResponses, setInterceptResponses] = useState(false);
  const [rules, setRules] = useState<MatchReplaceRule[]>(() => defaultStarterRules());
  const [paused, setPaused] = useState<PausedExchange[]>([]);
  const [exchanges, setExchanges] = useState<Exchange[]>([]);
  const [comparerA, setComparerA] = useState('');
  const [comparerB, setComparerB] = useState('');
  const [intruderRequest, setIntruderRequest] = useState(
    'GET /status/§200§ HTTP/1.1\nHost: httpbin.org\nAccept: application/json\n\n'
  );
  const [tabs, setTabs] = useState<RepeaterTabModel[]>([
    {
      id: 'tab-1',
      label: '1',
      scheme: 'https',
      rawRequest: DEFAULT_REPEATER_REQ,
      response: null,
      loading: false,
      error: null,
    },
  ]);
  const [activeTabId, setActiveTabId] = useState('tab-1');
  const [toast, setToast] = useState<string | null>(null);

  const notify = (msg: string) => setToast(msg);

  useEffect(() => {
    if (!toast) return;
    const t = setTimeout(() => setToast(null), 2800);
    return () => clearTimeout(t);
  }, [toast]);

  const pendingRecordRef = React.useRef<Exchange[]>([]);
  const rafFlushRef = React.useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (rafFlushRef.current !== null) cancelAnimationFrame(rafFlushRef.current);
    };
  }, []);

  const recordExchange = (ex: Exchange) => {
    trafficWorker.dispatchInstantExchange(ex);
    pendingRecordRef.current.unshift(ex);
    if (rafFlushRef.current !== null) return;
    rafFlushRef.current = requestAnimationFrame(() => {
      rafFlushRef.current = null;
      const batch = pendingRecordRef.current;
      pendingRecordRef.current = [];
      if (batch.length === 0) return;
      setExchanges((prev) => [...batch, ...prev].slice(0, 10000));
    });
  };

  const handleLoadExchanges = (next: Exchange[], replace: boolean, message: string) => {
    if (replace) trafficWorker.syncExchanges(next);
    else trafficWorker.appendExchanges(next, true);
    setExchanges((prev) => (replace ? next : [...next, ...prev].slice(0, 10000)));
    notify(message);
  };

  const handleSendToRepeater = (raw: string, scheme: 'http' | 'https') => {
    setTabs((prev) => {
      const existing = prev.find((t) => t.id === activeTabId);
      if (existing && !existing.response && prev.length === 1) {
        return prev.map((t) => (t.id === existing.id ? { ...t, rawRequest: raw, scheme, error: null } : t));
      }
      if (prev.length < 8) {
        const id = `tab-${Date.now()}`;
        const label = String(prev.length + 1);
        setActiveTabId(id);
        return [...prev, { id, label, scheme, rawRequest: raw, response: null, loading: false, error: null }];
      }
      return prev.map((t) => (t.id === activeTabId ? { ...t, rawRequest: raw, scheme, error: null } : t));
    });
    setRoute('repeater');
    notify('Sent request to Repeater.');
  };

  const handleQueuePause = (item: PausedExchange) => {
    const wrapped: PausedExchange = {
      ...item,
      resolve: (action, editedRaw) => {
        setPaused((prev) => prev.filter((p) => p.id !== item.id));
        item.resolve(action, editedRaw);
      },
    };
    setPaused((prev) => [...prev, wrapped]);
  };

  const addTab = () => {
    if (tabs.length >= 8) return;
    const id = `tab-${Date.now()}`;
    setTabs((prev) => [
      ...prev,
      {
        id,
        label: String(prev.length + 1),
        scheme: 'https',
        rawRequest: DEFAULT_REPEATER_REQ,
        response: null,
        loading: false,
        error: null,
      },
    ]);
    setActiveTabId(id);
  };

  const closeTab = (id: string) => {
    setTabs((prev) => {
      if (prev.length <= 1) return prev;
      const next = prev.filter((t) => t.id !== id).map((t, i) => ({ ...t, label: String(i + 1) }));
      if (activeTabId === id) setActiveTabId(next[0].id);
      return next;
    });
  };

  const updateTab = (id: string, patch: Partial<RepeaterTabModel>) => {
    setTabs((prev) => prev.map((t) => (t.id === id ? { ...t, ...patch } : t)));
  };

  const overlayExchanges = useMemo<TrafficExchange[]>(
    () =>
      exchanges.map((ex) => ({
        id: ex.id,
        timestamp: ex.timestamp,
        method: ex.method,
        scheme: ex.scheme,
        host: ex.host,
        path: ex.path,
        url: ex.url,
        status: ex.status,
        mimeType: ex.mime,
        requestHeaders: ex.requestHeaders.map((h) => ({ name: h.name, value: h.value })),
        responseHeaders: ex.responseHeaders.map((h) => ({ name: h.name, value: h.value })),
        requestBody: ex.requestBody,
        responseBody: ex.responseBody,
      })),
    [exchanges]
  );

  return (
    <div className="viewport-stage">
      <div className="app-shell">
        <header className="t4x-header">
          <button
            className="header-logo-btn"
            aria-label="T4xSuite Home"
            onClick={() => setRoute('browser')}
          >
            <img src="/assets/ic_t4xsuite.svg" alt="T4xSuite" />
          </button>
          <div className="header-wordmark">
            <span className="wordmark-text">T4XSUITE</span>
          </div>
          <PWAInstallButton compact />
        </header>
        <OfflineIndicator />

        <main className="workspace">
          {route === 'browser' && (
            <BrowserTab
              proxyEnabled={proxyEnabled}
              interceptRequests={interceptRequests}
              interceptResponses={interceptResponses}
              rules={rules}
              onQueuePause={handleQueuePause}
              onRecordExchange={recordExchange}
              onSendToRepeater={handleSendToRepeater}
              onNotify={notify}
            />
          )}

          {route === 'proxy' && (
            <ProxyTab
              proxyEnabled={proxyEnabled}
              onToggleProxy={() => {
                setProxyEnabled((v) => !v);
                notify(!proxyEnabled ? 'Proxy started.' : 'Proxy stopped.');
              }}
              interceptRequests={interceptRequests}
              onToggleIntercept={() => {
                setInterceptRequests((v) => !v);
                notify(!interceptRequests ? 'Request interception enabled.' : 'Request interception disabled.');
              }}
              interceptResponses={interceptResponses}
              onToggleInterceptResponses={() => {
                setInterceptResponses((v) => !v);
                notify(!interceptResponses ? 'Response interception enabled.' : 'Response interception disabled.');
              }}
              rules={rules}
              onChangeRules={setRules}
              paused={paused}
              exchanges={exchanges}
              onSendToRepeater={handleSendToRepeater}
              onNotify={notify}
            />
          )}

          {route === 'history' && (
            <HistoryTab
              exchanges={exchanges}
              onLoadExchanges={handleLoadExchanges}
              onDeleteExchange={(id) => {
                trafficWorker.deleteExchange(id);
                setExchanges((prev) => prev.filter((ex) => ex.id !== id));
                notify('Deleted exchange.');
              }}
              onClearExchanges={() => {
                pendingRecordRef.current = [];
                trafficWorker.clearExchanges();
                setExchanges([]);
                notify('History cleared.');
              }}
              onSendToRepeater={handleSendToRepeater}
              onSendToComparer={(slot, text) => {
                if (slot === 'a') setComparerA(text);
                else setComparerB(text);
                notify(`Loaded into Comparer ${slot.toUpperCase()}.`);
              }}
              onNotify={notify}
            />
          )}

          {route === 'repeater' && (
            <RepeaterTab
              tabs={tabs}
              activeTabId={activeTabId}
              onSelectTab={setActiveTabId}
              onAddTab={addTab}
              onCloseTab={closeTab}
              onUpdateTab={updateTab}
              comparerA={comparerA}
              comparerB={comparerB}
              onChangeComparer={(slot, text) => {
                if (slot === 'a') setComparerA(text);
                else setComparerB(text);
              }}
              intruderRequest={intruderRequest}
              onChangeIntruderRequest={setIntruderRequest}
              proxyEnabled={proxyEnabled}
              interceptRequests={interceptRequests}
              interceptResponses={interceptResponses}
              rules={rules}
              onQueuePause={handleQueuePause}
              onRecordExchange={recordExchange}
              onNotify={notify}
            />
          )}

          {route === 'hub' && (
            <HubTab
              exchanges={exchanges}
              onSendToRepeater={handleSendToRepeater}
              onSendPayloadsToIntruder={(payloads) => {
                void navigator.clipboard.writeText(payloads.join('\n')).catch(() => {});
                setRoute('repeater');
                notify(`Copied ${payloads.length} payloads for Intruder Lite.`);
              }}
              onNotify={notify}
            />
          )}

          {route === 'about' && <AboutTab />}
        </main>

        <div className="dock-wrap">
          <nav className="dock" aria-label="Primary navigation">
            {DOCK_ITEMS.map((item) => (
              <button
                key={item.id}
                className={`dock-item ${route === item.id ? 'active' : ''}`}
                onClick={() => setRoute(item.id)}
              >
                {item.icon}
                <span>{item.label}</span>
                {item.id === 'proxy' && paused.length > 0 && (
                  <span className="dock-dot">{paused.length}</span>
                )}
              </button>
            ))}
          </nav>
        </div>

        {toast && <div className="toast">{toast}</div>}
      </div>
      <TagOverlay
        exchanges={overlayExchanges}
        onSendToRepeater={(raw, scheme) => handleSendToRepeater(raw, scheme)}
      />
    </div>
  );
}

export default App;
