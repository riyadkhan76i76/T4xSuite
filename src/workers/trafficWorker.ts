import { computeFindings, parseHarJson } from '../core/har';
import type { Exchange, Finding, ProtocolFilter, RuleId } from '../core/types';
import {
  buildPreCrashSequenceReport,
  discoverLiveTags,
  extractAllCrashMultipliers,
  runDeepMultiSourceScan,
  type DiscoveredLiveTag,
  type MultiSourceTagCandidate,
  type PreCrashSequenceReport,
} from '../lib/triggerTapAnalytics';
import { isCrashLikeTagText } from '../lib/triggerTapEngine';
import type { TrafficExchange } from '../types';

const STATIC_RE = /\.(png|jpe?g|gif|svg|ico|webp|woff2?|ttf|eot|css)(\?|$)/i;
const MAX_RETAINED = 10000;
const MAX_LOG_ENTRIES = 120;

export interface SitemapPathEntry {
  id: string;
  method: string;
  path: string;
  host: string;
  scheme: 'http' | 'https';
  requestBody: string;
  rules: RuleId[];
}

export interface SitemapGroupData {
  host: string;
  entries: SitemapPathEntry[];
}

export interface ExchangeLogEntry {
  seq: number;
  id: string;
  timestamp: number;
  method: string;
  status: number;
  protocol: Exchange['protocol'];
  host: string;
  path: string;
  sizeBytes: number;
  elapsedMs: number | null;
  ruleCount: number;
}

export interface FilterRequestPayload {
  protocol: ProtocolFilter;
  hideStatic: boolean;
  flaggedOnly: boolean;
  search: string;
}

export interface FilterResultPayload {
  ids: string[];
  totalCount: number;
  usedBytes: number;
  findings: Finding[];
}

export interface TagAnalyticsPayload {
  liveDiscoveredTags: DiscoveredLiveTag[];
  seqReport: PreCrashSequenceReport;
  crashMults: number[];
  deepCandidates: MultiSourceTagCandidate[];
}

export interface InstantSignalPayload {
  id?: string;
  text: string;
  resetRound: boolean;
  source: 'ws' | 'exchange';
  sentAt: number;
  processedAt: number;
}

export type TrafficWorkerRequest =
  | { type: 'SET_EXCHANGES'; exchanges: Exchange[] }
  | { type: 'APPEND_EXCHANGE'; exchange: Exchange; sentAt?: number }
  | { type: 'APPEND_EXCHANGES'; exchanges: Exchange[]; prepend?: boolean; sentAt?: number }
  | { type: 'WS_FRAME'; text: string; id?: string; resetRound?: boolean; sentAt: number }
  | { type: 'DELETE_EXCHANGE'; id: string }
  | { type: 'CLEAR_EXCHANGES' }
  | { type: 'FILTER_HISTORY'; requestId: number; payload: FilterRequestPayload }
  | { type: 'BUILD_SITEMAP'; requestId: number }
  | { type: 'PARSE_HAR'; requestId: number; rawText: string; source: Exchange['source'] }
  | { type: 'ANALYZE_TAGS'; requestId: number; lookbackMs: number; exchanges: TrafficExchange[] };

export type TrafficWorkerResponse =
  | { type: 'READY' }
  | { type: 'FILTER_RESULT'; requestId: number; payload: FilterResultPayload }
  | { type: 'SITEMAP_RESULT'; requestId: number; groups: SitemapGroupData[] }
  | { type: 'PARSE_HAR_RESULT'; requestId: number; exchanges?: Exchange[]; error?: string }
  | { type: 'TAG_ANALYTICS_RESULT'; requestId: number; payload: TagAnalyticsPayload }
  | { type: 'INSTANT_SIGNAL'; payload: InstantSignalPayload }
  | { type: 'LOG_BATCH'; entries: ExchangeLogEntry[]; totalLogged: number };

interface WorkerGlobalLike {
  onmessage: ((event: MessageEvent<TrafficWorkerRequest>) => void) | null;
  postMessage: (message: TrafficWorkerResponse) => void;
}

interface IndexedExchange {
  ex: Exchange;
  searchText: string;
  isStatic: boolean;
  totalBytes: number;
}

const workerSelf = globalThis as unknown as WorkerGlobalLike;

let store: IndexedExchange[] = [];
const indexById = new Map<string, IndexedExchange>();
let cachedUsedBytes = 0;
let cachedFindings: Finding[] = [];
let findingsDirty = true;

let logSeq = 0;
let logBuffer: ExchangeLogEntry[] = [];
let pendingLogFlush: ExchangeLogEntry[] = [];
let flushQueued = false;

function buildIndexEntry(ex: Exchange): IndexedExchange {
  const reqHeaderText = ex.requestHeaders.map((h) => `${h.name}:${h.value}`).join(' ');
  const resHeaderText = ex.responseHeaders.map((h) => `${h.name}:${h.value}`).join(' ');
  // Cap body search slice to avoid blowing worker RAM on huge captures
  const reqBodySlice = ex.requestBody.length > 32768 ? ex.requestBody.slice(0, 32768) : ex.requestBody;
  const resBodySlice = ex.responseBody.length > 65536 ? ex.responseBody.slice(0, 65536) : ex.responseBody;
  const searchText = `${ex.method} ${ex.host} ${ex.path} ${ex.status} ${reqHeaderText} ${resHeaderText} ${reqBodySlice} ${resBodySlice}`.toLowerCase();
  const totalBytes = ex.sizeBytes + ex.requestBody.length;
  return {
    ex,
    searchText,
    isStatic: STATIC_RE.test(ex.path),
    totalBytes,
  };
}

function toLogEntry(ex: Exchange): ExchangeLogEntry {
  return {
    seq: ++logSeq,
    id: ex.id,
    timestamp: ex.timestamp,
    method: ex.method,
    status: ex.status,
    protocol: ex.protocol,
    host: ex.host,
    path: ex.path,
    sizeBytes: ex.sizeBytes,
    elapsedMs: ex.elapsedMs,
    ruleCount: ex.rules.length,
  };
}

function scheduleLogFlush(entry?: ExchangeLogEntry): void {
  if (entry) {
    pendingLogFlush.push(entry);
    logBuffer.unshift(entry);
    if (logBuffer.length > MAX_LOG_ENTRIES) logBuffer.length = MAX_LOG_ENTRIES;
  }
  if (flushQueued) return;
  flushQueued = true;
  queueMicrotask(() => {
    flushQueued = false;
    if (pendingLogFlush.length === 0) return;
    const batch = pendingLogFlush;
    pendingLogFlush = [];
    workerSelf.postMessage({
      type: 'LOG_BATCH',
      entries: batch,
      totalLogged: logSeq,
    });
  });
}

function emitExchangeSignal(entry: IndexedExchange, sentAt?: number): void {
  const isWs = entry.ex.protocol === 'ws';
  const text = `${entry.ex.method} ${entry.ex.url}\n${entry.ex.mime}\n${entry.ex.status}\n${entry.ex.requestBody}\n${entry.ex.responseBody}`;
  workerSelf.postMessage({
    type: 'INSTANT_SIGNAL',
    payload: {
      id: entry.ex.id,
      text,
      resetRound: isCrashLikeTagText(text),
      source: isWs ? 'ws' : 'exchange',
      sentAt: sentAt ?? performance.now(),
      processedAt: performance.now(),
    },
  });
}

function recomputeStatsIfNeeded(): void {
  if (!findingsDirty) return;
  cachedFindings = computeFindings(store.map((item) => item.ex));
  findingsDirty = false;
}

function replaceStore(exchanges: Exchange[]): void {
  const next: IndexedExchange[] = [];
  const nextMap = new Map<string, IndexedExchange>();
  let bytes = 0;

  for (let i = 0; i < exchanges.length && i < MAX_RETAINED; i++) {
    const ex = exchanges[i];
    const existing = indexById.get(ex.id);
    const entry = existing && existing.ex.sizeBytes === ex.sizeBytes && existing.ex.status === ex.status
      ? { ...existing, ex }
      : buildIndexEntry(ex);
    next.push(entry);
    nextMap.set(ex.id, entry);
    bytes += entry.totalBytes;
  }

  store = next;
  indexById.clear();
  for (const [k, v] of nextMap) indexById.set(k, v);
  cachedUsedBytes = bytes;
  findingsDirty = true;
}

function appendOne(ex: Exchange, sentAt?: number): void {
  const existing = indexById.get(ex.id);
  if (existing) {
    cachedUsedBytes -= existing.totalBytes;
    const idx = store.indexOf(existing);
    if (idx >= 0) store.splice(idx, 1);
  }
  const entry = buildIndexEntry(ex);
  store.unshift(entry);
  indexById.set(ex.id, entry);
  cachedUsedBytes += entry.totalBytes;

  while (store.length > MAX_RETAINED) {
    const dropped = store.pop();
    if (dropped) {
      indexById.delete(dropped.ex.id);
      cachedUsedBytes = Math.max(0, cachedUsedBytes - dropped.totalBytes);
    }
  }
  findingsDirty = true;
  emitExchangeSignal(entry, sentAt);
  scheduleLogFlush(toLogEntry(ex));
}

function appendMany(exchanges: Exchange[], prepend = true, sentAt?: number): void {
  if (exchanges.length === 0) return;
  const freshEntries: IndexedExchange[] = [];
  for (const ex of exchanges) {
    const existing = indexById.get(ex.id);
    if (existing) {
      cachedUsedBytes -= existing.totalBytes;
      const idx = store.indexOf(existing);
      if (idx >= 0) store.splice(idx, 1);
    }
    const entry = buildIndexEntry(ex);
    indexById.set(ex.id, entry);
    cachedUsedBytes += entry.totalBytes;
    freshEntries.push(entry);
    emitExchangeSignal(entry, sentAt);
    scheduleLogFlush(toLogEntry(ex));
  }
  store = prepend ? [...freshEntries, ...store] : [...store, ...freshEntries];
  while (store.length > MAX_RETAINED) {
    const dropped = store.pop();
    if (dropped) {
      indexById.delete(dropped.ex.id);
      cachedUsedBytes = Math.max(0, cachedUsedBytes - dropped.totalBytes);
    }
  }
  findingsDirty = true;
}

function deleteById(id: string): void {
  const existing = indexById.get(id);
  if (!existing) return;
  indexById.delete(id);
  cachedUsedBytes = Math.max(0, cachedUsedBytes - existing.totalBytes);
  const idx = store.indexOf(existing);
  if (idx >= 0) store.splice(idx, 1);
  findingsDirty = true;
}

function clearAll(): void {
  store = [];
  indexById.clear();
  cachedUsedBytes = 0;
  cachedFindings = [];
  findingsDirty = false;
  logBuffer = [];
  pendingLogFlush = [];
}

function runFilter(payload: FilterRequestPayload): FilterResultPayload {
  recomputeStatsIfNeeded();
  const q = payload.search.trim().toLowerCase();
  const terms = q ? q.split(/\s+/).filter(Boolean) : [];
  const ids: string[] = [];

  for (let i = 0; i < store.length; i++) {
    const item = store[i];
    const ex = item.ex;
    if (payload.protocol !== 'all' && ex.protocol !== payload.protocol) continue;
    if (payload.hideStatic && item.isStatic) continue;
    if (payload.flaggedOnly && ex.rules.length === 0) continue;
    if (terms.length > 0) {
      let ok = true;
      for (let t = 0; t < terms.length; t++) {
        if (!item.searchText.includes(terms[t])) {
          ok = false;
          break;
        }
      }
      if (!ok) continue;
    }
    ids.push(ex.id);
  }

  return {
    ids,
    totalCount: store.length,
    usedBytes: cachedUsedBytes,
    findings: cachedFindings,
  };
}

function buildSitemapGroups(): SitemapGroupData[] {
  const map = new Map<string, { host: string; paths: Map<string, SitemapPathEntry> }>();
  for (let i = 0; i < store.length; i++) {
    const ex = store[i].ex;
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
  return Array.from(map.values())
    .sort((a, b) => a.host.localeCompare(b.host))
    .map((g) => ({
      host: g.host,
      entries: Array.from(g.paths.values()),
    }));
}

workerSelf.onmessage = (event: MessageEvent<TrafficWorkerRequest>) => {
  const msg = event.data;
  switch (msg.type) {
    case 'SET_EXCHANGES':
      replaceStore(msg.exchanges);
      break;
    case 'APPEND_EXCHANGE':
      appendOne(msg.exchange, msg.sentAt);
      break;
    case 'APPEND_EXCHANGES':
      appendMany(msg.exchanges, msg.prepend !== false, msg.sentAt);
      break;
    case 'WS_FRAME':
      workerSelf.postMessage({
        type: 'INSTANT_SIGNAL',
        payload: {
          id: msg.id,
          text: msg.text,
          resetRound: Boolean(msg.resetRound) || isCrashLikeTagText(msg.text),
          source: 'ws',
          sentAt: msg.sentAt,
          processedAt: performance.now(),
        },
      });
      break;
    case 'DELETE_EXCHANGE':
      deleteById(msg.id);
      break;
    case 'CLEAR_EXCHANGES':
      clearAll();
      break;
    case 'FILTER_HISTORY':
      workerSelf.postMessage({
        type: 'FILTER_RESULT',
        requestId: msg.requestId,
        payload: runFilter(msg.payload),
      });
      break;
    case 'BUILD_SITEMAP':
      workerSelf.postMessage({
        type: 'SITEMAP_RESULT',
        requestId: msg.requestId,
        groups: buildSitemapGroups(),
      });
      break;
    case 'PARSE_HAR': {
      try {
        const trimmed = msg.rawText.trim();
        const parsed = JSON.parse(trimmed) as unknown;
        if (Array.isArray(parsed)) {
          workerSelf.postMessage({
            type: 'PARSE_HAR_RESULT',
            requestId: msg.requestId,
            exchanges: parsed as Exchange[],
          });
        } else {
          const har = parseHarJson(trimmed, msg.source);
          workerSelf.postMessage({
            type: 'PARSE_HAR_RESULT',
            requestId: msg.requestId,
            exchanges: har,
          });
        }
      } catch (err) {
        workerSelf.postMessage({
          type: 'PARSE_HAR_RESULT',
          requestId: msg.requestId,
          error: err instanceof Error ? err.message : 'Invalid session/HAR file.',
        });
      }
      break;
    }
    case 'ANALYZE_TAGS': {
      const liveDiscoveredTags = discoverLiveTags(msg.exchanges);
      const seqReport = buildPreCrashSequenceReport(msg.exchanges, msg.lookbackMs);
      const crashMults = extractAllCrashMultipliers(msg.exchanges);
      const deepCandidates = runDeepMultiSourceScan(msg.exchanges, seqReport);
      workerSelf.postMessage({
        type: 'TAG_ANALYTICS_RESULT',
        requestId: msg.requestId,
        payload: { liveDiscoveredTags, seqReport, crashMults, deepCandidates },
      });
      break;
    }
  }
};

workerSelf.postMessage({ type: 'READY' });
