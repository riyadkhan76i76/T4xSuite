import { computeFindings, parseHarJson } from '../core/har';
import type { Exchange } from '../core/types';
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
  SitemapGroupData,
  TagAnalyticsPayload,
  TrafficWorkerRequest,
  TrafficWorkerResponse,
} from '../workers/trafficWorker';

const STATIC_RE = /\.(png|jpe?g|gif|svg|ico|webp|woff2?|ttf|eot|css)(\?|$)/i;

type LogListener = (entries: ExchangeLogEntry[], totalLogged: number) => void;

class TrafficWorkerClient {
  private worker: Worker | null = null;
  private nextRequestId = 1;
  private pendingFilter = new Map<number, (res: FilterResultPayload) => void>();
  private pendingSitemap = new Map<number, (groups: SitemapGroupData[]) => void>();
  private pendingParse = new Map<number, (res: { exchanges?: Exchange[]; error?: string }) => void>();
  private pendingTags = new Map<number, (res: TagAnalyticsPayload) => void>();
  private logListeners = new Set<LogListener>();
  private recentLogs: ExchangeLogEntry[] = [];
  private totalLogged = 0;

  private ensureWorker(): Worker | null {
    if (this.worker) return this.worker;
    if (typeof Worker === 'undefined') return null;
    try {
      const w = new Worker(new URL('../workers/trafficWorker.ts', import.meta.url), {
        type: 'module',
      });
      w.onmessage = (event: MessageEvent<TrafficWorkerResponse>) => {
        const msg = event.data;
        switch (msg.type) {
          case 'FILTER_RESULT': {
            const cb = this.pendingFilter.get(msg.requestId);
            if (cb) {
              this.pendingFilter.delete(msg.requestId);
              cb(msg.payload);
            }
            break;
          }
          case 'SITEMAP_RESULT': {
            const cb = this.pendingSitemap.get(msg.requestId);
            if (cb) {
              this.pendingSitemap.delete(msg.requestId);
              cb(msg.groups);
            }
            break;
          }
          case 'PARSE_HAR_RESULT': {
            const cb = this.pendingParse.get(msg.requestId);
            if (cb) {
              this.pendingParse.delete(msg.requestId);
              cb({ exchanges: msg.exchanges, error: msg.error });
            }
            break;
          }
          case 'TAG_ANALYTICS_RESULT': {
            const cb = this.pendingTags.get(msg.requestId);
            if (cb) {
              this.pendingTags.delete(msg.requestId);
              cb(msg.payload);
            }
            break;
          }
          case 'LOG_BATCH': {
            this.totalLogged = msg.totalLogged;
            this.recentLogs = [...msg.entries.slice().reverse(), ...this.recentLogs].slice(0, 120);
            for (const listener of this.logListeners) {
              listener(this.recentLogs, this.totalLogged);
            }
            break;
          }
        }
      };
      w.onerror = () => {
        // Keep app functional via synchronous fallback if worker crashes in restricted iframes.
        this.disposeWorker();
      };
      this.worker = w;
      return w;
    } catch {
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

  syncExchanges(exchanges: Exchange[]): void {
    this.post({ type: 'SET_EXCHANGES', exchanges });
  }

  appendExchange(exchange: Exchange): void {
    this.post({ type: 'APPEND_EXCHANGE', exchange });
  }

  appendExchanges(exchanges: Exchange[], prepend = true): void {
    this.post({ type: 'APPEND_EXCHANGES', exchanges, prepend });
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
      return Promise.resolve({
        ids,
        totalCount: fallbackExchanges.length,
        usedBytes,
        findings: computeFindings(fallbackExchanges),
      });
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve) => {
      this.pendingFilter.set(requestId, resolve);
      w.postMessage({ type: 'FILTER_HISTORY', requestId, payload });
    });
  }

  buildSitemap(fallbackExchanges: Exchange[]): Promise<SitemapGroupData[]> {
    const w = this.ensureWorker();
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
      return Promise.resolve(
        Array.from(map.values())
          .sort((a, b) => a.host.localeCompare(b.host))
          .map((g) => ({ host: g.host, entries: Array.from(g.paths.values()) })),
      );
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve) => {
      this.pendingSitemap.set(requestId, resolve);
      w.postMessage({ type: 'BUILD_SITEMAP', requestId });
    });
  }

  parseImportText(rawText: string, source: Exchange['source']): Promise<Exchange[]> {
    const w = this.ensureWorker();
    if (!w) {
      return new Promise((resolve, reject) => {
        try {
          const parsed = JSON.parse(rawText) as unknown;
          resolve(Array.isArray(parsed) ? (parsed as Exchange[]) : parseHarJson(rawText, source));
        } catch (err) {
          reject(err instanceof Error ? err : new Error('Invalid session/HAR file.'));
        }
      });
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve, reject) => {
      this.pendingParse.set(requestId, (res) => {
        if (res.error) reject(new Error(res.error));
        else resolve(res.exchanges ?? []);
      });
      w.postMessage({ type: 'PARSE_HAR', requestId, rawText, source });
    });
  }

  analyzeTags(exchanges: TrafficExchange[], lookbackMs: number): Promise<TagAnalyticsPayload> {
    const w = this.ensureWorker();
    if (!w) {
      const liveDiscoveredTags = discoverLiveTags(exchanges);
      const seqReport = buildPreCrashSequenceReport(exchanges, lookbackMs);
      const crashMults = extractAllCrashMultipliers(exchanges);
      const deepCandidates = runDeepMultiSourceScan(exchanges, seqReport);
      return Promise.resolve({ liveDiscoveredTags, seqReport, crashMults, deepCandidates });
    }

    const requestId = this.nextRequestId++;
    return new Promise((resolve) => {
      this.pendingTags.set(requestId, resolve);
      w.postMessage({ type: 'ANALYZE_TAGS', requestId, lookbackMs, exchanges });
    });
  }
}

export const trafficWorker = new TrafficWorkerClient();
export type { ExchangeLogEntry, FilterResultPayload, SitemapGroupData, TagAnalyticsPayload };
