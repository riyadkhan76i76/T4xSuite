import { computeFindings, parseHarJson } from '../core/har';
import type { Exchange } from '../core/types';
import { isCrashLikeTagText } from './triggerTapEngine';
import {
  buildPreCrashSequenceReport,
  discoverLiveTags,
  extractAllCrashMultipliers,
  runDeepMultiSourceScan,
} from './triggerTapAnalytics';
import type { TrafficExchange } from '../types';
import type {
  ExchangeLogEntry,
  FilterRequestPayload,
  FilterResultPayload,
  InstantSignalPayload,
  SitemapGroupData,
  TagAnalyticsPayload,
  TrafficWorkerRequest,
  TrafficWorkerResponse,
} from '../workers/trafficWorker';

const STATIC_RE = /\.(png|jpe?g|gif|svg|ico|webp|woff2?|ttf|eot|css)(\?|$)/i;

export type WorkerHealthState = 'active' | 'busy' | 'fallback' | 'offline';

export interface WorkerStatusSnapshot {
  state: WorkerHealthState;
  lastLatencyMs: number | null;
  activeRequests: number;
  messagesProcessed: number;
  lastSignalAt: number | null;
}

type LogListener = (entries: ExchangeLogEntry[], totalLogged: number) => void;
type SignalListener = (signal: InstantSignalPayload) => void;
type StatusListener = (snapshot: WorkerStatusSnapshot) => void;

class TrafficWorkerClient {
  private worker: Worker | null = null;
  private workerFailed = false;
  private nextRequestId = 1;
  private pendingFilter = new Map<number, { startedAt: number; resolve: (res: FilterResultPayload) => void }>();
  private pendingSitemap = new Map<number, { startedAt: number; resolve: (groups: SitemapGroupData[]) => void }>();
  private pendingParse = new Map<number, { startedAt: number; resolve: (res: { exchanges?: Exchange[]; error?: string }) => void }>();
  private pendingTags = new Map<number, { startedAt: number; resolve: (res: TagAnalyticsPayload) => void }>();
  private logListeners = new Set<LogListener>();
  private signalListeners = new Set<SignalListener>();
  private statusListeners = new Set<StatusListener>();
  private recentLogs: ExchangeLogEntry[] = [];
  private totalLogged = 0;

  private status: WorkerStatusSnapshot = {
    state: 'offline',
    lastLatencyMs: null,
    activeRequests: 0,
    messagesProcessed: 0,
    lastSignalAt: null,
  };

  private emitStatus(patch: Partial<WorkerStatusSnapshot>): void {
    const activeRequests =
      this.pendingFilter.size +
      this.pendingSitemap.size +
      this.pendingParse.size +
      this.pendingTags.size;

    const baseState: WorkerHealthState =
      this.workerFailed || typeof Worker === 'undefined'
        ? 'fallback'
        : this.worker
          ? activeRequests > 0
            ? 'busy'
            : 'active'
          : 'offline';

    this.status = {
      ...this.status,
      ...patch,
      activeRequests,
      state: patch.state ?? baseState,
    };

    for (const listener of this.statusListeners) {
      listener(this.status);
    }
  }

  private recordRoundTrip(startedAt: number | undefined, isSignal = false): void {
    const elapsed =
      typeof startedAt === 'number'
        ? Math.max(0.01, Math.round((performance.now() - startedAt) * 100) / 100)
        : this.status.lastLatencyMs;
    this.emitStatus({
      lastLatencyMs: elapsed,
      messagesProcessed: this.status.messagesProcessed + 1,
      lastSignalAt: isSignal ? Date.now() : this.status.lastSignalAt,
    });
  }

  private emitSignal(signal: InstantSignalPayload): void {
    for (const listener of this.signalListeners) {
      listener(signal);
    }
  }

  private ensureWorker(): Worker | null {
    if (this.worker) return this.worker;
    if (this.workerFailed || typeof Worker === 'undefined') {
      if (this.status.state !== 'fallback') {
        this.emitStatus({ state: 'fallback' });
      }
      return null;
    }
    try {
      const w = new Worker(new URL('../workers/trafficWorker.ts', import.meta.url), {
        type: 'module',
      });
      w.onmessage = (event: MessageEvent<TrafficWorkerResponse>) => {
        const msg = event.data;
        switch (msg.type) {
          case 'READY': {
            this.emitStatus({ state: 'active' });
            break;
          }
          case 'INSTANT_SIGNAL': {
            this.recordRoundTrip(msg.payload.sentAt, true);
            this.emitSignal(msg.payload);
            break;
          }
          case 'FILTER_RESULT': {
            const entry = this.pendingFilter.get(msg.requestId);
            if (entry) {
              this.pendingFilter.delete(msg.requestId);
              this.recordRoundTrip(entry.startedAt);
              entry.resolve(msg.payload);
            }
            break;
          }
          case 'SITEMAP_RESULT': {
            const entry = this.pendingSitemap.get(msg.requestId);
            if (entry) {
              this.pendingSitemap.delete(msg.requestId);
              this.recordRoundTrip(entry.startedAt);
              entry.resolve(msg.groups);
            }
            break;
          }
          case 'PARSE_HAR_RESULT': {
            const entry = this.pendingParse.get(msg.requestId);
            if (entry) {
              this.pendingParse.delete(msg.requestId);
              this.recordRoundTrip(entry.startedAt);
              entry.resolve({ exchanges: msg.exchanges, error: msg.error });
            }
            break;
          }
          case 'TAG_ANALYTICS_RESULT': {
            const entry = this.pendingTags.get(msg.requestId);
            if (entry) {
              this.pendingTags.delete(msg.requestId);
              this.recordRoundTrip(entry.startedAt);
              entry.resolve(msg.payload);
            }
            break;
          }
          case 'LOG_BATCH': {
            this.totalLogged = msg.totalLogged;
            this.recentLogs = [...msg.entries.slice().reverse(), ...this.recentLogs].slice(0, 120);
            for (const listener of this.logListeners) {
              listener(this.recentLogs, this.totalLogged);
            }
            this.emitStatus({ messagesProcessed: this.status.messagesProcessed + 1 });
            break;
          }
        }
      };
      w.onerror = () => {
        // Keep app functional via synchronous fallback if worker crashes in restricted iframes.
        this.workerFailed = true;
        this.disposeWorker();
        this.emitStatus({ state: 'fallback' });
      };
      this.worker = w;
      this.emitStatus({ state: 'active' });
      return w;
    } catch {
      this.workerFailed = true;
      this.emitStatus({ state: 'fallback' });
      return null;
    }
  }

  private post(msg: TrafficWorkerRequest): boolean {
    const w = this.ensureWorker();
    if (!w) return false;
    w.postMessage(msg);
    return true;
  }

  private disposeWorker(): void {
    if (this.worker) {
      this.worker.terminate();
      this.worker = null;
    }
    this.pendingFilter.clear();
    this.pendingSitemap.clear();
    this.pendingParse.clear();
    this.pendingTags.clear();
  }

  warmUp(): void {
    this.ensureWorker();
  }

  getStatus(): WorkerStatusSnapshot {
    return this.status;
  }

  subscribeStatus(listener: StatusListener): () => void {
    this.ensureWorker();
    this.statusListeners.add(listener);
    listener(this.status);
    return () => {
      this.statusListeners.delete(listener);
    };
  }

  subscribeSignals(listener: SignalListener): () => void {
    this.ensureWorker();
    this.signalListeners.add(listener);
    return () => {
      this.signalListeners.delete(listener);
    };
  }

  syncExchanges(exchanges: Exchange[]): void {
    this.post({ type: 'SET_EXCHANGES', exchanges });
  }

  appendExchange(exchange: Exchange): void {
    this.post({ type: 'APPEND_EXCHANGE', exchange, sentAt: performance.now() });
  }

  /**
   * Immediately notifies tag detection listeners in 0ms (no rAF / timer wait)
   * AND mirrors the exchange into the Web Worker store.
   */
  dispatchInstantExchange(exchange: Exchange): void {
    const sentAt = performance.now();
    const isWs = exchange.protocol === 'ws';
    const text = `${exchange.method} ${exchange.url}\n${exchange.mime}\n${exchange.status}\n${exchange.requestBody}\n${exchange.responseBody}`;
    this.emitSignal({
      id: exchange.id,
      text,
      resetRound: isCrashLikeTagText(text),
      source: isWs ? 'ws' : 'exchange',
      sentAt,
      processedAt: performance.now(),
    });
    this.post({ type: 'APPEND_EXCHANGE', exchange, sentAt });
  }

  /**
   * Zero-delay WebSocket / custom signal dispatcher: evaluates on main thread immediately
   * and forwards to the Web Worker so telemetry & background processing stay synchronized.
   */
  dispatchWsFrame(text: string, id?: string, resetRound = false): void {
    const sentAt = performance.now();
    const signalId = id ?? `ws-${Date.now()}-${this.nextRequestId++}`;
    this.emitSignal({
      id: signalId,
      text,
      resetRound: resetRound || isCrashLikeTagText(text),
      source: 'ws',
      sentAt,
      processedAt: performance.now(),
    });
    this.post({ type: 'WS_FRAME', text, id: signalId, resetRound, sentAt });
  }

  appendExchanges(exchanges: Exchange[], prepend = true): void {
    this.post({ type: 'APPEND_EXCHANGES', exchanges, prepend, sentAt: performance.now() });
  }

  deleteExchange(id: string): void {
    this.post({ type: 'DELETE_EXCHANGE', id });
  }

  clearExchanges(): void {
    this.recentLogs = [];
    this.totalLogged = 0;
    this.post({ type: 'CLEAR_EXCHANGES' });
  }

  subscribeLogs(listener: LogListener): () => void {
    this.logListeners.add(listener);
    return () => {
      this.logListeners.delete(listener);
    };
  }

  getRecentLogs(): { entries: ExchangeLogEntry[]; totalLogged: number } {
    return { entries: this.recentLogs, totalLogged: this.totalLogged };
  }

  filterHistory(
    payload: FilterRequestPayload,
    fallbackExchanges: Exchange[],
  ): Promise<FilterResultPayload> {
    const w = this.ensureWorker();
    const startedAt = performance.now();
    if (!w) {
      const q = payload.search.trim().toLowerCase();
      const terms = q ? q.split(/\s+/).filter(Boolean) : [];
      const ids: string[] = [];
      let usedBytes = 0;
      for (const ex of fallbackExchanges) {
        usedBytes += ex.sizeBytes + ex.requestBody.length;
        if (payload.protocol !== 'all' && ex.protocol !== payload.protocol) continue;
        if (payload.hideStatic && STATIC_RE.test(ex.path)) continue;
        if (payload.flaggedOnly && ex.rules.length === 0) continue;
        if (terms.length > 0) {
          const hay = `${ex.method} ${ex.host} ${ex.path} ${ex.status} ${ex.requestBody} ${ex.responseBody}`.toLowerCase();
          if (!terms.every((t) => hay.includes(t))) continue;
        }
        ids.push(ex.id);
      }
      this.recordRoundTrip(startedAt);
      return Promise.resolve({
        ids,
        totalCount: fallbackExchanges.length,
        usedBytes,
        findings: computeFindings(fallbackExchanges),
      });
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve) => {
      this.pendingFilter.set(requestId, { startedAt, resolve });
      this.emitStatus({ state: 'busy' });
      w.postMessage({ type: 'FILTER_HISTORY', requestId, payload });
    });
  }

  buildSitemap(fallbackExchanges: Exchange[]): Promise<SitemapGroupData[]> {
    const w = this.ensureWorker();
    const startedAt = performance.now();
    if (!w) {
      const map = new Map<string, { host: string; paths: Map<string, SitemapGroupData['entries'][number]> }>();
      for (const ex of fallbackExchanges) {
        let group = map.get(ex.host);
        if (!group) {
          group = { host: ex.host, paths: new Map() };
          map.set(ex.host, group);
        }
        const key = `${ex.method} ${ex.path}`;
        if (!group.paths.has(key)) {
          group.paths.set(key, {
            id: ex.id,
            method: ex.method,
            path: ex.path,
            host: ex.host,
            scheme: ex.scheme,
            requestBody: ex.requestBody,
            rules: ex.rules,
          });
        }
      }
      this.recordRoundTrip(startedAt);
      return Promise.resolve(
        Array.from(map.values())
          .sort((a, b) => a.host.localeCompare(b.host))
          .map((g) => ({ host: g.host, entries: Array.from(g.paths.values()) })),
      );
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve) => {
      this.pendingSitemap.set(requestId, { startedAt, resolve });
      this.emitStatus({ state: 'busy' });
      w.postMessage({ type: 'BUILD_SITEMAP', requestId });
    });
  }

  parseImportText(rawText: string, source: Exchange['source']): Promise<Exchange[]> {
    const w = this.ensureWorker();
    const startedAt = performance.now();
    if (!w) {
      return new Promise((resolve, reject) => {
        try {
          const parsed = JSON.parse(rawText) as unknown;
          this.recordRoundTrip(startedAt);
          resolve(Array.isArray(parsed) ? (parsed as Exchange[]) : parseHarJson(rawText, source));
        } catch (err) {
          this.recordRoundTrip(startedAt);
          reject(err instanceof Error ? err : new Error('Invalid session/HAR file.'));
        }
      });
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve, reject) => {
      this.pendingParse.set(requestId, {
        startedAt,
        resolve: (res) => {
          if (res.error) reject(new Error(res.error));
          else resolve(res.exchanges ?? []);
        },
      });
      this.emitStatus({ state: 'busy' });
      w.postMessage({ type: 'PARSE_HAR', requestId, rawText, source });
    });
  }

  analyzeTags(exchanges: TrafficExchange[], lookbackMs: number): Promise<TagAnalyticsPayload> {
    const w = this.ensureWorker();
    const startedAt = performance.now();
    if (!w) {
      const liveDiscoveredTags = discoverLiveTags(exchanges);
      const seqReport = buildPreCrashSequenceReport(exchanges, lookbackMs);
      const crashMults = extractAllCrashMultipliers(exchanges);
      const deepCandidates = runDeepMultiSourceScan(exchanges, seqReport);
      this.recordRoundTrip(startedAt);
      return Promise.resolve({ liveDiscoveredTags, seqReport, crashMults, deepCandidates });
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve) => {
      this.pendingTags.set(requestId, { startedAt, resolve });
      this.emitStatus({ state: 'busy' });
      w.postMessage({ type: 'ANALYZE_TAGS', requestId, lookbackMs, exchanges });
    });
  }
}

export const trafficWorker = new TrafficWorkerClient();
export type { ExchangeLogEntry, FilterResultPayload, InstantSignalPayload, SitemapGroupData, TagAnalyticsPayload };
