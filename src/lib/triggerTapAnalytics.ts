// Pure browser-local TriggerTap Turbo v5.0 passive analysis engines.
// Includes: Pre-Crash Sequence Correlation, Deep Multi-Source Tag Scan,
// Crash Range Distribution, Historical Tag Prediction, Content Tag Analyzer,
// Smart SMS Segmenter, and UCMIE V1.0 statistical analytics.
// Excludes userscript GM_* APIs, external relays/MQTT, arbitrary code execution,
// iframe sandbox tampering, anti-bot/isTrusted spoofing, and frame-holding gates.

import type { TrafficExchange } from '../types';
import {
  computeHistConfidence,
  computeRobustHistStats,
  extractCrashMultiplierFromPacket,
  extractJsonPayload,
  isAnalyticsOrNoiseTag,
  isCrashLikeTagText,
  isEndOfGameTagText,
  isMultiplierOrVolatileKey,
  isNetNoiseAssetUrl,
  isProofOrHashKey,
  isPureMultiplierTagText,
  isWaitingOrBetPhaseTag,
  normalizeStructuralPathTag,
  sliceBalancedJsonOuter,
  unwrapNestedJson,
} from './triggerTapEngine';

export type NetAssetCategory = 'WS' | 'FETCH_XHR' | 'JS' | 'CSS' | 'DOC' | 'WASM' | 'FONT' | 'MEDIA';

export interface NetCatMeta {
  id: NetAssetCategory;
  label: string;
}

export const NET_CAT_LIST: NetCatMeta[] = [
  { id: 'WS', label: 'WS' },
  { id: 'FETCH_XHR', label: 'Fetch/XHR' },
  { id: 'JS', label: 'JS' },
  { id: 'CSS', label: 'CSS' },
  { id: 'DOC', label: 'Doc' },
  { id: 'WASM', label: 'Wasm' },
  { id: 'FONT', label: 'Font' },
  { id: 'MEDIA', label: 'Media' },
];

export interface PreCrashSequenceItem {
  netCat: NetAssetCategory;
  fileName: string;
  cleanPath: string;
  url: string;
  tagHint: string;
  deltaBeforeCrashMs: number;
  time: string;
}

export interface PreCrashSequence {
  id: string;
  crashTime: string;
  crashMult: number;
  items: PreCrashSequenceItem[];
}

export interface PreCrashAssetCorr {
  key: string;
  netCat: NetAssetCategory;
  fileName: string;
  cleanPath: string;
  candidateTag: string;
  crashHits: number;
  totalCrashes: number;
  hitPct: number;
  avgDeltaMs: number;
  jitterMs: number;
}

export interface PreCrashChain {
  chain: string;
  count: number;
  avgEndDeltaMs: number;
}

export interface PreCrashSequenceReport {
  sequences: PreCrashSequence[];
  topAssets: PreCrashAssetCorr[];
  chains: PreCrashChain[];
  categoryCounts: Record<NetAssetCategory, number>;
}

export interface MultiSourceTagCandidate {
  tag: string;
  sources: string[];
  score: number;
  crashHits: number;
  totalCrashes: number;
  hitPct: number;
  avgDeltaMs: number | null;
}

export interface CrashRangeBucket {
  label: string;
  min: number;
  max: number;
  count: number;
  pct: number;
  color: string;
}

export interface CrashRangeDistStats {
  total: number;
  avg: string;
  median: string;
  above2xPct: number;
  buckets: CrashRangeBucket[];
}

export interface HistTagPrediction {
  tag: string;
  samples: number;
  confidence: number;
  anchorType: 'pre-crash' | 'from-start';
  predOffsetMs: number;
  jitterMs: number;
  p10OffsetMs: number;
  p90OffsetMs: number;
  isVariableTiming: boolean;
}

export interface ContentTagSuggestion {
  tag: string;
  score: number;
  reason: string;
  alreadyActive: boolean;
}

export interface UcmieModuleOutput {
  id: number;
  code: string;
  enabled: boolean;
  health: 'NOMINAL' | 'VETO' | 'DISABLED';
  score: number;
}

export interface UcmieSnapshot {
  signal: 'INSUFFICIENT DATA' | 'WARNING' | 'STRONG' | 'MODERATE' | 'WEAK' | 'NO SIGNAL';
  confidence: number;
  reliability: number;
  indepSources: number;
  activeModules: number;
  roundsCount: number;
  eventsCount: number;
  ema5: number;
  ema13: number;
  rsi7: number;
  support: number;
  chi2: number;
  chi2Passed: boolean;
  runsZ: number;
  runsPassed: boolean;
  wilsonPct: number;
  vetoed: boolean;
  vetoReasons: string[];
  modules: UcmieModuleOutput[];
}

export interface SmartSegmentWindow {
  enabled: boolean;
  active: boolean;
  rawCount: number;
  threshold: number;
  expectedTotal: number;
  keepCount: number;
}

export type LiveTagCategory = 'FULL-WS' | 'JSON-SMS' | 'EVENT' | 'STATE' | 'FLAG' | 'FIELD' | 'XML' | 'API-SIG' | 'TEXT';

export interface DiscoveredLiveTag {
  tag: string;
  cat: LiveTagCategory;
  mode: 'contains' | 'json';
  hits: number;
  roundsHit: number;
  totalRounds: number;
  oncePerRound: boolean;
  isPostCrash: boolean;
  lastDeltaMs: number | null;
  score: number;
  sample: string;
}

const SEMANTIC_SIG_KEYS = new Set([
  'event', 'eventtype', 'ev', 'type', 'action', 'act', 'command', 'cmd', 'op', 'signal',
  'method', 'topic', 'target', 'status', 'state', 'newstate', 'newstateid', 'stage',
  'phase', 'step', 'mode', 'result', 'outcome', 'reason', 'gamestate', 'roundstate', 'roundstatus',
]);

const SKIP_CONTAINER_KEYS = new Set([
  'bets', 'activebets', 'otherbets', 'userbets', 'playerbets', 'mybets', 'players', 'users',
  'winners', 'losers', 'cashouts', 'history', 'previous', 'lastrounds', 'roundhistory',
  'gamehistory', 'pastrounds', 'roundresults', 'results', 'stats', 'recent', 'notifications',
  'events', 'leaderboard', 'top', 'statistics', 'chat', 'messages', 'onlineplayers', 'clients',
]);

const UCMIE_MODULES: Array<{ id: number; code: string; group: string }> = [
  { id: 1, code: 'ACIE', group: 'round_history' },
  { id: 2, code: 'MSET9', group: 'risk_gate' },
  { id: 3, code: 'UCF-ASE-X', group: 'meta_calibration' },
  { id: 4, code: 'CONSENSUS-16', group: 'meta_calibration' },
  { id: 5, code: 'STAT-500R', group: 'round_history' },
  { id: 6, code: 'FORENSIC-5S', group: 'forensic_timing' },
  { id: 7, code: 'SMS-TIER', group: 'sms_dom' },
  { id: 8, code: 'SMS-SEQ', group: 'sms_dom' },
  { id: 9, code: 'CHART-200R', group: 'round_history' },
  { id: 10, code: 'PREFLIGHT-PF', group: 'provably_fair' },
  { id: 11, code: 'UNIFIED-FLOOR', group: 'risk_gate' },
  { id: 12, code: 'PREROUND-RISK', group: 'risk_gate' },
  { id: 13, code: 'HIST-TAG-PRED', group: 'sms_dom' },
  { id: 14, code: 'CADENCE', group: 'forensic_timing' },
  { id: 15, code: 'CAUSAL-KIN', group: 'forensic_timing' },
  { id: 16, code: 'SMS-LOCK', group: 'sms_dom' },
  { id: 17, code: 'SELF-CORRECTOR', group: 'meta_calibration' },
  { id: 18, code: 'API-PRO', group: 'http_api' },
  { id: 19, code: 'NET-TAP', group: 'ws_stream' },
  { id: 20, code: 'TARGET-MOB', group: 'sms_dom' },
];

function fmtTime(ts: number): string {
  const d = new Date(ts);
  return `${d.toTimeString().slice(0, 8)}.${String(d.getMilliseconds()).padStart(3, '0')}`;
}

export function classifyExchangeCategory(ex: TrafficExchange): NetAssetCategory {
  const path = (ex.path || '').split('?')[0].split('#')[0].toLowerCase();
  const mime = (ex.mimeType || '').toLowerCase();
  if (ex.url.startsWith('ws://') || ex.url.startsWith('wss://') || path.includes('socket') || mime.includes('event-stream')) {
    return 'WS';
  }
  if (path.endsWith('.wasm') || mime.includes('wasm')) return 'WASM';
  if (mime.includes('javascript') || /\.(m?js|cjs)$/.test(path)) return 'JS';
  if (mime.includes('css') || /\.(css|scss|less)$/.test(path)) return 'CSS';
  if (mime.includes('font') || /\.(woff2?|ttf|otf|eot)$/.test(path)) return 'FONT';
  if (mime.includes('image') || mime.includes('audio') || mime.includes('video') || /\.(png|jpe?g|gif|svg|webp|mp3|ogg|wav|mp4|webm)$/.test(path)) {
    return 'MEDIA';
  }
  if (mime.includes('html') || /\.(html?|php|aspx?)$/.test(path)) return 'DOC';
  return 'FETCH_XHR';
}

function cleanPathParts(path: string): { fileName: string; cleanPath: string } {
  const noQ = (path || '/').split('?')[0].split('#')[0];
  const segs = noQ.split('/').filter(Boolean);
  const fileName = (segs.length ? segs[segs.length - 1] : '/').slice(0, 64);
  const cleanPath = (segs.length >= 2 ? `/${segs.slice(-2).join('/')}` : (segs[0] ? `/${segs[0]}` : '/')).slice(0, 96);
  return { fileName, cleanPath };
}

const WRAPPER_KEYS = new Set([
  'data', 'payload', 'message', 'msg', 'body', 'params', 'd', 'p', 'args', 'arguments',
  'result', 'info', 'game', 'round', 'state', 'status', 'action', 'event', 'type',
]);

const FLAG_KEYS = new Set([
  'active', 'running', 'waiting', 'betting', 'started', 'ended', 'finished', 'closed',
  'cancashout', 'cashout', 'cashoutavailable', 'isopen', 'allowbet', 'allowcashout',
  'won', 'win', 'iswin', 'enabled', 'disabled', 'success', 'ok',
]);

export function isHeartbeatPacket(rawText: string): boolean {
  const s = String(rawText || '').trim();
  if (!s) return true;
  if (s === '2' || s === '3' || s === 'h' || s === 'o' || s === 'ping' || s === 'pong' || s === 'hb') return true;
  if (s.startsWith('{') && s.length <= 96) {
    if (s.includes('"ping"') || s.includes('"pong"') || s.includes('"welcome"') || s.includes('"confirm_subscription"') || s.includes('"type":6')) {
      try {
        const hb = JSON.parse(s) as Record<string, unknown>;
        if (hb && (hb.type === 6 || hb.type === 'ping' || hb.type === 'pong' || hb.type === 'welcome' || hb.type === 'confirm_subscription')) {
          return true;
        }
      } catch {
        // Not valid JSON heartbeat
      }
    }
  }
  return false;
}

export function extractAllJsonObjectsFromText(rawText: string, maxObjects = 6): unknown[] {
  const out: unknown[] = [];
  const text = String(rawText || '');
  if (!text || (!text.includes('{') && !text.includes('['))) return out;
  const parts = text.includes('\x1e') ? text.split('\x1e') : [text];
  for (const part of parts) {
    if (out.length >= maxObjects) break;
    const trimmed = part.trim();
    if (!trimmed) continue;
    let searchFrom = 0;
    while (out.length < maxObjects && searchFrom < trimmed.length) {
      const iObj = trimmed.indexOf('{', searchFrom);
      const iArr = trimmed.indexOf('[', searchFrom);
      let start = -1;
      if (iObj >= 0 && iArr >= 0) start = Math.min(iObj, iArr);
      else start = iObj >= 0 ? iObj : iArr;
      if (start < 0) break;
      const sliced = sliceBalancedJsonOuter(trimmed, start);
      if (!sliced) break;
      searchFrom = start + sliced.length;
      try {
        const parsed = unwrapNestedJson(JSON.parse(sliced), 0);
        if (parsed && typeof parsed === 'object') out.push(parsed);
      } catch {
        // Skip invalid slice
      }
    }
    if (out.length === 0) {
      const fallback = extractJsonPayload(trimmed, false);
      if (fallback?.parsed && typeof fallback.parsed === 'object') {
        out.push(unwrapNestedJson(fallback.parsed, 0));
      }
    }
  }
  return out;
}

function extractXmlPacketTags(rawText: string): Array<{ tag: string; cat: LiveTagCategory }> {
  const out: Array<{ tag: string; cat: LiveTagCategory }> = [];
  const s = String(rawText || '').trim();
  if (!s.startsWith('<') || s.length < 4 || s.startsWith('<!DOCTYPE') || s.startsWith('<html')) return out;
  const m = s.match(/^<([a-zA-Z_][a-zA-Z0-9_.:-]{1,40})([^>]{0,400})>/);
  if (!m) return out;
  const tagName = m[1];
  const attrs = m[2] || '';
  if (!isPureMultiplierTagText(tagName) && !isEndOfGameTagText(tagName)) {
    out.push({ tag: `<${tagName}`, cat: 'XML' });
  }
  const attrRe = /([a-zA-Z_][a-zA-Z0-9_.:-]{1,28})\s*=\s*"([^"]{1,36})"/g;
  let am: RegExpExecArray | null;
  while ((am = attrRe.exec(attrs)) !== null && out.length < 6) {
    const k = am[1];
    const v = am[2].trim();
    if (!v || isMultiplierOrVolatileKey(k) || isProofOrHashKey(k) || isPureMultiplierTagText(v)) continue;
    out.push({ tag: `${k}="${v}"`, cat: 'STATE' });
  }
  return out;
}

function extractSemanticJsonTags(rawText: string): Array<{ tag: string; cat: LiveTagCategory }> {
  const out: Array<{ tag: string; cat: LiveTagCategory }> = [];
  const seen = new Set<string>();
  const push = (tag: string, cat: LiveTagCategory) => {
    const clean = String(tag || '').trim();
    if (!clean || clean.length < 2 || clean.length > 118 || seen.has(clean)) return;
    if (isPureMultiplierTagText(clean) || isEndOfGameTagText(clean)) return;
    seen.add(clean);
    out.push({ tag: clean, cat });
  };

  if (isHeartbeatPacket(rawText)) return out;

  const jsonObjs = extractAllJsonObjectsFromText(rawText, 4);
  if (jsonObjs.length === 0) {
    for (const xt of extractXmlPacketTags(rawText)) push(xt.tag, xt.cat);
    return out;
  }

  for (const root of jsonObjs) {
    if (out.length >= 16) break;
    // 1) Individual semantic keys & event names (TriggerTap JSON-SMS / EVENT / STATE / FLAG)
    const walk = (node: unknown, depth: number) => {
      if (depth > 5 || !node || typeof node !== 'object' || out.length >= 14) return;
      if (Array.isArray(node)) {
        if (depth === 0 && typeof node[0] === 'string') {
          const s0 = node[0].trim();
          if (s0.length >= 2 && s0.length <= 48 && !isPureMultiplierTagText(s0) && !isEndOfGameTagText(s0)) {
            push(JSON.stringify(s0), 'EVENT');
          }
        }
        for (let i = 0; i < Math.min(node.length, 5); i++) walk(node[i], depth + 1);
        return;
      }
      const rec = node as Record<string, unknown>;
      const ks = Object.keys(rec);
      for (let i = 0; i < Math.min(ks.length, 32); i++) {
        const k = ks[i];
        const lk = k.toLowerCase();
        if (SKIP_CONTAINER_KEYS.has(lk) || isMultiplierOrVolatileKey(k) || isProofOrHashKey(k)) continue;
        const v = rec[k];
        if (typeof v === 'string') {
          const sv = v.trim();
          if (sv && sv.length <= 42 && !isPureMultiplierTagText(sv) && (SEMANTIC_SIG_KEYS.has(lk) || /^[a-zA-Z_][a-zA-Z0-9_.-]{2,32}$/.test(sv))) {
            push(`${JSON.stringify(k)}:${JSON.stringify(sv)}`, SEMANTIC_SIG_KEYS.has(lk) ? 'JSON-SMS' : 'FIELD');
          }
        } else if (typeof v === 'boolean') {
          push(`${JSON.stringify(k)}:${v ? 'true' : 'false'}`, 'FLAG');
        } else if (typeof v === 'number' && Number.isInteger(v) && v >= -10 && v <= 999 && (SEMANTIC_SIG_KEYS.has(lk) || FLAG_KEYS.has(lk))) {
          push(`${JSON.stringify(k)}:${v}`, 'STATE');
        } else if (v && typeof v === 'object') {
          walk(v, depth + 1);
        }
      }
    };
    walk(root, 0);

    // 2) Compound FULL-WS signature (up to 3 non-volatile semantic key/value pairs)
    const compPairObj: Record<string, unknown> = {};
    let compKeyCnt = 0;
    const collectCompound = (nd: unknown, dp: number) => {
      if (dp > 4 || compKeyCnt >= 3 || !nd || typeof nd !== 'object') return;
      if (Array.isArray(nd)) {
        for (let ai = 0; ai < Math.min(nd.length, 4) && compKeyCnt < 3; ai++) collectCompound(nd[ai], dp + 1);
        return;
      }
      const rec = nd as Record<string, unknown>;
      const nks = Object.keys(rec);
      for (let ki = 0; ki < nks.length && compKeyCnt < 3; ki++) {
        const k = nks[ki];
        const lk = k.toLowerCase();
        if (SKIP_CONTAINER_KEYS.has(lk) || isMultiplierOrVolatileKey(k) || isProofOrHashKey(k) || WRAPPER_KEYS.has(lk)) continue;
        const v = rec[k];
        if (
          typeof v === 'boolean' ||
          (typeof v === 'number' && Number.isInteger(v) && v >= -10 && v <= 999 && (SEMANTIC_SIG_KEYS.has(lk) || FLAG_KEYS.has(lk))) ||
          (typeof v === 'string' && v.trim() && v.trim().length <= 28 && !isPureMultiplierTagText(v.trim()) && !/^https?:/i.test(v.trim()))
        ) {
          if (!Object.prototype.hasOwnProperty.call(compPairObj, k)) {
            compPairObj[k] = typeof v === 'string' ? v.trim() : v;
            compKeyCnt += 1;
          }
        }
      }
      for (let ki = 0; ki < nks.length && compKeyCnt < 3; ki++) {
        const k = nks[ki];
        if (SKIP_CONTAINER_KEYS.has(k.toLowerCase()) || isMultiplierOrVolatileKey(k)) continue;
        if (rec[k] && typeof rec[k] === 'object') collectCompound(rec[k], dp + 1);
      }
    };
    collectCompound(root, 0);
    if (compKeyCnt >= 2) {
      try {
        const compJsonTag = JSON.stringify(compPairObj);
        if (compJsonTag && compJsonTag.length <= 115) {
          push(compJsonTag, 'FULL-WS');
        }
      } catch {
        // Ignore stringify errors
      }
    }
  }
  return out;
}

const CAT_PRIORITY: Record<LiveTagCategory, number> = {
  'FULL-WS': 95,
  'JSON-SMS': 88,
  EVENT: 82,
  STATE: 76,
  FLAG: 72,
  'API-SIG': 68,
  XML: 65,
  FIELD: 58,
  TEXT: 45,
};

export function discoverLiveTags(exchanges: TrafficExchange[]): DiscoveredLiveTag[] {
  const ordered = [...exchanges]
    .filter((ex) => !isNetNoiseAssetUrl(ex.url))
    .sort((a, b) => a.timestamp - b.timestamp);

  // Build simple round index boundaries using crash markers (or 5s gaps)
  const roundIndexById = new Map<string, number>();
  let curRound = 0;
  let lastTs = 0;
  const roundEndTs: number[] = [];
  for (const ex of ordered) {
    if (lastTs > 0 && ex.timestamp - lastTs >= 5000) {
      roundEndTs[curRound] = lastTs;
      curRound++;
    }
    roundIndexById.set(ex.id, curRound);
    roundEndTs[curRound] = ex.timestamp;
    lastTs = ex.timestamp;
    const isCrash = isCrashLikeTagText(`${ex.path}\n${ex.requestBody.slice(0, 600)}\n${ex.responseBody.slice(0, 600)}`);
    if (isCrash) {
      roundEndTs[curRound] = ex.timestamp;
      curRound++;
      lastTs = 0;
    }
  }
  const totalRounds = Math.max(1, new Set(roundIndexById.values()).size);

  const map = new Map<
    string,
    {
      cat: LiveTagCategory;
      hits: number;
      perRound: Map<number, number>;
      deltas: number[];
      sample: string;
    }
  >();

  const record = (tag: string, cat: LiveTagCategory, ex: TrafficExchange, rIdx: number, sample: string) => {
    const clean = String(tag || '').trim();
    if (!clean || clean.length < 3 || clean.length > 118) return;
    if (isPureMultiplierTagText(clean) || isEndOfGameTagText(clean, sample)) return;
    if (isAnalyticsOrNoiseTag(clean, cat, sample)) return;
    const endTs = roundEndTs[rIdx] ?? ex.timestamp;
    const deltaMs = Math.max(0, Math.round(endTs - ex.timestamp));
    let item = map.get(clean);
    if (!item) {
      item = { cat, hits: 0, perRound: new Map(), deltas: [], sample: sample.slice(0, 120) };
      map.set(clean, item);
    } else if (CAT_PRIORITY[cat] > CAT_PRIORITY[item.cat]) {
      item.cat = cat;
    }
    item.hits += 1;
    item.perRound.set(rIdx, (item.perRound.get(rIdx) || 0) + 1);
    item.deltas.push(deltaMs);
  };

  for (const ex of ordered) {
    const rIdx = roundIndexById.get(ex.id) ?? 0;
    const body = `${ex.requestBody || ''}\n${ex.responseBody || ''}`.trim();
    if (isHeartbeatPacket(body) && (!ex.path || ex.path === '/')) continue;

    // API-SIG structural path tag
    const { cleanPath } = cleanPathParts(ex.path);
    if (cleanPath && cleanPath !== '/' && !/\.(js|css|png|jpe?g|svg|webp|woff2?|ttf|otf)$/i.test(cleanPath)) {
      record(normalizeStructuralPathTag(cleanPath), 'API-SIG', ex, rIdx, `${ex.method} ${ex.path}`);
    }

    const sigs = extractSemanticJsonTags(body);
    if (sigs.length > 0) {
      for (const s of sigs) record(s.tag, s.cat, ex, rIdx, body);
    } else if (body && !body.startsWith('<binary') && !body.startsWith('<bytes')) {
      const segs = body.split(/\x1e|\r?\n/).map((x) => x.trim()).filter(Boolean);
      for (const seg of segs.slice(0, 2)) {
        if (seg.length >= 3 && seg.length <= 72 && /[a-zA-Z\u0980-\u09FF]{2,}/.test(seg) && !isWaitingOrBetPhaseTag(seg, 'TEXT')) {
          record(seg, 'TEXT', ex, rIdx, body);
        }
      }
    }
  }

  return Array.from(map.entries())
    .map(([tag, info]) => {
      const roundsHit = info.perRound.size;
      const maxPerRound = Math.max(0, ...info.perRound.values());
      const oncePerRound = roundsHit >= 1 && maxPerRound === 1;
      const lastDeltaMs = info.deltas.length ? info.deltas[info.deltas.length - 1] : null;
      const isPostCrash = isCrashLikeTagText(tag);
      const isJsonLike =
        info.cat === 'FULL-WS' ||
        info.cat === 'JSON-SMS' ||
        info.cat === 'STATE' ||
        info.cat === 'FLAG' ||
        info.cat === 'FIELD' ||
        tag.startsWith('{');
      const score = Math.min(
        99,
        Math.round(
          CAT_PRIORITY[info.cat] * 0.65 +
            (oncePerRound ? 18 : 0) +
            Math.min(16, (roundsHit / totalRounds) * 16) -
            (isPostCrash ? 20 : 0),
        ),
      );
      return {
        tag,
        cat: info.cat,
        mode: isJsonLike ? ('json' as const) : ('contains' as const),
        hits: info.hits,
        roundsHit,
        totalRounds,
        oncePerRound,
        isPostCrash,
        lastDeltaMs,
        score: Math.max(5, score),
        sample: info.sample,
      };
    })
    .sort((a, b) => {
      if (a.isPostCrash !== b.isPostCrash) return a.isPostCrash ? 1 : -1;
      if (a.oncePerRound !== b.oncePerRound) return a.oncePerRound ? -1 : 1;
      return b.score - a.score || b.roundsHit - a.roundsHit || a.hits - b.hits;
    })
    .slice(0, 40);
}

export function getSmartSegmentWindow(
  rawCount: number,
  enabled: boolean,
  threshold: number,
  expectedTotal: number,
): SmartSegmentWindow {
  const safeRaw = Math.max(0, Math.round(rawCount || 0));
  const safeThr = Math.max(2, Math.min(500, Math.round(threshold || 30)));
  const safeTot = Math.max(safeThr, Math.min(1000, Math.round(expectedTotal || 60)));
  const active = Boolean(enabled && safeRaw >= safeThr);
  const keepCount = active ? Math.max(1, Math.ceil(safeRaw * 0.5)) : safeRaw;
  return { enabled, active, rawCount: safeRaw, threshold: safeThr, expectedTotal: safeTot, keepCount };
}

export function extractAllCrashMultipliers(exchanges: TrafficExchange[]): number[] {
  const out: number[] = [];
  const ordered = [...exchanges].sort((a, b) => a.timestamp - b.timestamp);
  for (const ex of ordered) {
    const m = extractCrashMultiplierFromPacket(`${ex.requestBody || ''}\n${ex.responseBody || ''}`);
    if (Number.isFinite(m) && m >= 1 && m <= 100000) out.push(Number(m.toFixed(2)));
  }
  return out.slice(-200);
}

export function computeCrashRangeDistribution(multipliers: number[]): CrashRangeDistStats {
  const vals = multipliers.filter((v) => Number.isFinite(v) && v >= 1);
  const total = vals.length;
  const buckets: CrashRangeBucket[] = [
    { label: '1.00–1.49x', min: 1.0, max: 1.5, count: 0, pct: 0, color: '#fb7185' },
    { label: '1.50–1.99x', min: 1.5, max: 2.0, count: 0, pct: 0, color: '#fbbf24' },
    { label: '2.00–4.99x', min: 2.0, max: 5.0, count: 0, pct: 0, color: '#38bdf8' },
    { label: '5.00–9.99x', min: 5.0, max: 10.0, count: 0, pct: 0, color: '#a78bfa' },
    { label: '10.00x+', min: 10.0, max: Infinity, count: 0, pct: 0, color: '#34d399' },
  ];
  if (!total) return { total: 0, avg: '0.00', median: '0.00', above2xPct: 0, buckets };

  let sum = 0;
  let above2 = 0;
  for (const v of vals) {
    sum += v;
    if (v >= 2.0) above2 += 1;
    for (const bk of buckets) {
      if (v >= bk.min && v < bk.max) {
        bk.count += 1;
        break;
      }
    }
  }
  for (const bk of buckets) bk.pct = Math.round((bk.count / total) * 100);
  const sorted = vals.slice().sort((a, b) => a - b);
  const mid = Math.floor(sorted.length / 2);
  const med = sorted.length % 2 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) * 0.5;
  return {
    total,
    avg: (sum / total).toFixed(2),
    median: med.toFixed(2),
    above2xPct: Math.round((above2 / total) * 100),
    buckets,
  };
}

export function buildPreCrashSequenceReport(
  exchanges: TrafficExchange[],
  lookbackMs = 10500,
): PreCrashSequenceReport {
  const categoryCounts: Record<NetAssetCategory, number> = {
    WS: 0,
    FETCH_XHR: 0,
    JS: 0,
    CSS: 0,
    DOC: 0,
    WASM: 0,
    FONT: 0,
    MEDIA: 0,
  };

  const ordered = [...exchanges]
    .filter((ex) => !isNetNoiseAssetUrl(ex.url))
    .sort((a, b) => a.timestamp - b.timestamp);

  const enriched = ordered.map((ex) => {
    const netCat = classifyExchangeCategory(ex);
    categoryCounts[netCat] += 1;
    const { fileName, cleanPath } = cleanPathParts(ex.path);
    const jsonSigs = extractSemanticJsonTags(`${ex.requestBody || ''}\n${ex.responseBody || ''}`);
    const tagHint = jsonSigs[0]?.tag || normalizeStructuralPathTag(cleanPath);
    const crashMult = extractCrashMultiplierFromPacket(`${ex.requestBody || ''}\n${ex.responseBody || ''}`);
    const isCrash = crashMult >= 1 || isCrashLikeTagText(`${ex.path}\n${ex.requestBody.slice(0, 800)}\n${ex.responseBody.slice(0, 800)}`);
    return { ex, netCat, fileName, cleanPath, tagHint, crashMult, isCrash };
  });

  const sequences: PreCrashSequence[] = [];
  const corrMap = new Map<string, { netCat: NetAssetCategory; fileName: string; cleanPath: string; candidateTag: string; crashHits: number; deltas: number[] }>();
  const chainMap = new Map<string, { count: number; endDeltas: number[] }>();

  enriched.forEach((entry, idx) => {
    if (!entry.isCrash) return;
    const crashTs = entry.ex.timestamp;
    const items: PreCrashSequenceItem[] = [];
    for (let j = Math.max(0, idx - 60); j < idx; j++) {
      const prev = enriched[j];
      const delta = Math.max(0, Math.round(crashTs - prev.ex.timestamp));
      if (delta <= lookbackMs) {
        items.push({
          netCat: prev.netCat,
          fileName: prev.fileName,
          cleanPath: prev.cleanPath,
          url: prev.ex.url,
          tagHint: prev.tagHint,
          deltaBeforeCrashMs: delta,
          time: fmtTime(prev.ex.timestamp),
        });
      }
    }
    if (!items.length) return;
    sequences.unshift({
      id: `seq_${crashTs}_${sequences.length + 1}`,
      crashTime: fmtTime(crashTs),
      crashMult: entry.crashMult >= 1 ? entry.crashMult : 0,
      items: items.slice(-90),
    });

    const seenInCrash = new Set<string>();
    const recentNonWs: PreCrashSequenceItem[] = [];
    for (const it of items) {
      if (it.netCat === 'WS' || it.deltaBeforeCrashMs > 5500) continue;
      const key = `${it.netCat}|${it.cleanPath || it.fileName}`;
      if (seenInCrash.has(key)) continue;
      seenInCrash.add(key);
      recentNonWs.push(it);
      let corr = corrMap.get(key);
      if (!corr) {
        corr = {
          netCat: it.netCat,
          fileName: it.fileName,
          cleanPath: it.cleanPath,
          candidateTag: it.tagHint || it.cleanPath || it.fileName,
          crashHits: 0,
          deltas: [],
        };
        corrMap.set(key, corr);
      }
      corr.crashHits += 1;
      corr.deltas.push(it.deltaBeforeCrashMs);
    }

    if (recentNonWs.length >= 2) {
      const chainKey = `${recentNonWs.slice(-3).map((x) => x.netCat).join(' → ')} → CRASH`;
      const endDelta = recentNonWs[recentNonWs.length - 1].deltaBeforeCrashMs;
      const prevChain = chainMap.get(chainKey) || { count: 0, endDeltas: [] };
      prevChain.count += 1;
      prevChain.endDeltas.push(endDelta);
      chainMap.set(chainKey, prevChain);
    }
  });

  const totalCrashes = Math.max(1, sequences.length);
  const topAssets: PreCrashAssetCorr[] = Array.from(corrMap.entries())
    .map(([key, c]) => {
      const avgDeltaMs = Math.round(c.deltas.reduce((a, b) => a + b, 0) / Math.max(1, c.deltas.length));
      const minD = Math.min(...c.deltas);
      const maxD = Math.max(...c.deltas);
      return {
        key,
        netCat: c.netCat,
        fileName: c.fileName,
        cleanPath: c.cleanPath,
        candidateTag: c.candidateTag,
        crashHits: c.crashHits,
        totalCrashes,
        hitPct: Math.min(100, Math.round((c.crashHits / totalCrashes) * 100)),
        avgDeltaMs,
        jitterMs: Math.round((maxD - minD) * 0.5),
      };
    })
    .sort((a, b) => b.crashHits - a.crashHits || a.jitterMs - b.jitterMs || a.avgDeltaMs - b.avgDeltaMs)
    .slice(0, 8);

  const chains: PreCrashChain[] = Array.from(chainMap.entries())
    .filter(([, v]) => v.count >= 2)
    .map(([chain, v]) => ({
      chain,
      count: v.count,
      avgEndDeltaMs: Math.round(v.endDeltas.reduce((a, b) => a + b, 0) / v.endDeltas.length),
    }))
    .sort((a, b) => b.count - a.count)
    .slice(0, 4);

  return {
    sequences: sequences.slice(0, 24),
    topAssets,
    chains,
    categoryCounts,
  };
}

export function runDeepMultiSourceScan(
  exchanges: TrafficExchange[],
  seqReport: PreCrashSequenceReport,
  ignoredTags: Set<string> = new Set(),
): MultiSourceTagCandidate[] {
  const agg = new Map<string, { sources: Set<string>; score: number; crashHits: number; deltas: number[] }>();
  const totalCrashes = Math.max(1, seqReport.sequences.length);

  const add = (tag: string, src: string, weight: number, crashHits = 0, avgDeltaMs: number | null = null) => {
    const t = String(tag || '').trim();
    if (!t || t.length < 3 || t.length > 120) return;
    if (ignoredTags.has(t) || isPureMultiplierTagText(t) || isEndOfGameTagText(t) || isWaitingOrBetPhaseTag(t, src) || isAnalyticsOrNoiseTag(t, src, '')) {
      return;
    }
    let item = agg.get(t);
    if (!item) {
      item = { sources: new Set(), score: 0, crashHits: 0, deltas: [] };
      agg.set(t, item);
    }
    item.sources.add(src);
    item.score += weight;
    if (crashHits) item.crashHits = Math.max(item.crashHits, crashHits);
    if (avgDeltaMs !== null && Number.isFinite(avgDeltaMs) && avgDeltaMs >= 0) item.deltas.push(avgDeltaMs);
  };

  for (const cr of seqReport.topAssets) {
    const pct = cr.crashHits / totalCrashes;
    add(cr.candidateTag, cr.netCat, Math.round(20 + pct * 45 + (cr.crashHits >= 2 ? 15 : 0)), cr.crashHits, cr.avgDeltaMs);
  }

  for (const ex of exchanges.slice(0, 100)) {
    if (isNetNoiseAssetUrl(ex.url)) continue;
    const cat = classifyExchangeCategory(ex);
    const { cleanPath } = cleanPathParts(ex.path);
    if (cleanPath && cleanPath !== '/') add(cleanPath, cat, 8);
    const sigs = extractSemanticJsonTags(`${ex.requestBody || ''}\n${ex.responseBody || ''}`);
    for (const s of sigs.slice(0, 4)) add(s.tag, cat === 'WS' ? 'WS' : 'Fetch/XHR', 16);
  }

  return Array.from(agg.entries())
    .map(([tag, item]) => {
      const sources = Array.from(item.sources);
      const avgDeltaMs = item.deltas.length ? Math.round(item.deltas.reduce((a, b) => a + b, 0) / item.deltas.length) : null;
      const hitPct = item.crashHits ? Math.min(100, Math.round((item.crashHits / totalCrashes) * 100)) : 0;
      return {
        tag,
        sources,
        score: Math.min(100, Math.round(item.score + (sources.length >= 2 ? 14 : 0))),
        crashHits: item.crashHits,
        totalCrashes,
        hitPct,
        avgDeltaMs,
      };
    })
    .sort((a, b) => b.score - a.score || b.crashHits - a.crashHits || (a.avgDeltaMs ?? 999999) - (b.avgDeltaMs ?? 999999))
    .slice(0, 20);
}

export function computeHistoricalTagPredictions(
  seqReport: PreCrashSequenceReport,
  minSamples = 1,
  minConfidence = 10,
): HistTagPrediction[] {
  const byTag = new Map<string, { preDeltas: number[]; samples: number }>();

  for (const seq of seqReport.sequences) {
    const seen = new Set<string>();
    for (const it of seq.items) {
      if (!it.tagHint || seen.has(it.tagHint) || isPureMultiplierTagText(it.tagHint) || isEndOfGameTagText(it.tagHint)) continue;
      seen.add(it.tagHint);
      const rec = byTag.get(it.tagHint) || { preDeltas: [], samples: 0 };
      rec.samples += 1;
      rec.preDeltas.push(it.deltaBeforeCrashMs);
      byTag.set(it.tagHint, rec);
    }
  }

  const out: HistTagPrediction[] = [];
  for (const [tag, rec] of byTag.entries()) {
    if (rec.samples < minSamples) continue;
    const stats = computeRobustHistStats(rec.preDeltas);
    const confidence = computeHistConfidence(rec.samples, stats.jitter, 1);
    if (confidence < minConfidence) continue;
    out.push({
      tag,
      samples: rec.samples,
      confidence,
      anchorType: 'pre-crash',
      predOffsetMs: stats.median,
      jitterMs: stats.jitter,
      p10OffsetMs: stats.p10,
      p90OffsetMs: stats.p90,
      isVariableTiming: stats.jitter >= 350 && rec.preDeltas.length >= 3,
    });
  }
  return out.sort((a, b) => b.confidence - a.confidence || b.samples - a.samples || a.jitterMs - b.jitterMs).slice(0, 12);
}

export function suggestTagsForContent(rawContent: string, activePatterns: string[]): ContentTagSuggestion[] {
  const text = String(rawContent || '').trim();
  if (!text) return [];
  const activeSet = new Set(activePatterns.map((s) => s.trim().toLowerCase()));
  const out: ContentTagSuggestion[] = [];
  const seen = new Set<string>();

  const push = (tag: string, score: number, reason: string) => {
    const clean = String(tag || '').trim();
    if (!clean || clean.length < 3 || clean.length > 140 || seen.has(clean)) return;
    if (isPureMultiplierTagText(clean) || isEndOfGameTagText(clean) || isAnalyticsOrNoiseTag(clean, 'WS-IN', text)) return;
    seen.add(clean);
    out.push({
      tag: clean,
      score: Math.min(99, Math.max(10, Math.round(score))),
      reason,
      alreadyActive: activeSet.has(clean.toLowerCase()),
    });
  };

  const sigs = extractSemanticJsonTags(text);
  for (const s of sigs) {
    push(s.tag, s.cat === 'EVENT' ? 78 : 64, s.cat);
  }
  if (!out.length) {
    const lines = text.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
    const first = lines.find((ln) => ln.length >= 3 && ln.length <= 96 && !isPureMultiplierTagText(ln));
    if (first) push(first, 55, 'TEXT');
  }
  return out.sort((a, b) => b.score - a.score).slice(0, 6);
}

function calcEma(arr: number[], p: number): number {
  if (!arr.length) return 0;
  const k = 2 / (p + 1);
  let v = arr[0];
  for (let i = 1; i < arr.length; i++) v = arr[i] * k + v * (1 - k);
  return Math.round(v * 100) / 100;
}

function calcRsi(arr: number[], p: number): number {
  if (arr.length < p + 1) return 50;
  let g = 0;
  let l = 0;
  const s = Math.min(p, arr.length - 1);
  for (let i = arr.length - s; i < arr.length; i++) {
    const d = arr[i] - arr[i - 1];
    if (d >= 0) g += d;
    else l += Math.abs(d);
  }
  if (l < 1e-6) return g > 0 ? 100 : 50;
  return Math.round((100 - 100 / (1 + g / s / (l / s))) * 10) / 10;
}

function calcWilson(succ: number, tot: number) {
  if (tot <= 0) return { p: 0, low: 0, high: 0 };
  const z = 1.96;
  const p = succ / tot;
  const z2 = z * z;
  const den = 1 + z2 / tot;
  const c = (p + z2 / (2 * tot)) / den;
  const h = (z * Math.sqrt((p * (1 - p)) / tot + z2 / (4 * tot * tot))) / den;
  return { p, low: Math.max(0, c - h), high: Math.min(1, c + h) };
}

function calcChiSquare(mults: number[]) {
  const n = mults.length;
  if (n < 12) return { chi2: 0, passed: false };
  const obs = [0, 0, 0, 0];
  for (const m of mults) {
    if (m < 1.5) obs[0]++;
    else if (m < 2.0) obs[1]++;
    else if (m < 5.0) obs[2]++;
    else obs[3]++;
  }
  const expR = [0.34, 0.17, 0.3, 0.19];
  let chi2 = 0;
  for (let k = 0; k < 4; k++) {
    const e = Math.max(1, n * expR[k]);
    chi2 += ((obs[k] - e) * (obs[k] - e)) / e;
  }
  return { chi2: Math.round(chi2 * 100) / 100, passed: chi2 < 7.815 };
}

function calcRunsTest(mults: number[]) {
  const n = mults.length;
  if (n < 12) return { z: 0, passed: false };
  let n1 = 0;
  let n2 = 0;
  let runs = 0;
  let prev: boolean | null = null;
  for (const m of mults) {
    const hi = m >= 2.0;
    if (hi) n1++;
    else n2++;
    if (prev === null || prev !== hi) {
      runs++;
      prev = hi;
    }
  }
  if (!n1 || !n2) return { z: 3, passed: false };
  const expR = (2 * n1 * n2) / n + 1;
  const sd = Math.sqrt(Math.max(0.0001, (2 * n1 * n2 * (2 * n1 * n2 - n)) / (n * n * Math.max(1, n - 1))));
  const z = (runs - expR) / sd;
  return { z: Math.round(z * 100) / 100, passed: Math.abs(z) <= 1.96 };
}

export function evaluateUcmieSnapshot(
  exchanges: TrafficExchange[],
  multipliers: number[],
  disabledModuleIds: Set<number> = new Set(),
  strongThreshold = 70,
): UcmieSnapshot {
  const n = multipliers.length;
  const rec30 = multipliers.slice(-30);
  const w30 = calcWilson(rec30.filter((m) => m >= 2.0).length, rec30.length);
  const chi = calcChiSquare(multipliers.slice(-500));
  const runs = calcRunsTest(multipliers.slice(-500));
  const ema5 = calcEma(multipliers.slice(-200), 5);
  const ema13 = calcEma(multipliers.slice(-200), 13);
  const rsi7 = calcRsi(multipliers.slice(-200), 7);
  const sorted80 = multipliers.slice(-80).sort((a, b) => a - b);
  const support = sorted80.length ? Math.max(1.0, sorted80[Math.floor(sorted80.length * 0.2)] || 1.1) : 1.1;

  const hasApi = exchanges.some((ex) => classifyExchangeCategory(ex) === 'FETCH_XHR');
  const hasWs = exchanges.some((ex) => classifyExchangeCategory(ex) === 'WS');

  const activeGroups = new Set<string>();
  let modActiveCnt = 0;
  const modules: UcmieModuleOutput[] = UCMIE_MODULES.map((def) => {
    if (disabledModuleIds.has(def.id)) {
      return { id: def.id, code: def.code, enabled: false, health: 'DISABLED', score: 0 };
    }
    modActiveCnt++;
    let score = 52;
    if (def.id === 1) score = n < 10 ? 45 : Math.min(92, Math.max(15, Math.round(45 + w30.p * 42)));
    else if (def.id === 2) score = Math.max(40, exchanges.length > 0 ? 92 : 55);
    else if (def.id === 5) score = n < 12 ? 40 : Math.min(90, Math.round(40 + (chi.passed ? 18 : 0) + (runs.passed ? 18 : 0) + w30.p * 20));
    else if (def.id === 9) score = n < 10 ? 45 : Math.min(88, Math.round(50 + (ema5 >= ema13 ? 14 : -8)));
    else if (def.id === 18) score = hasApi ? 72 : 42;
    else if (def.id === 19) score = hasWs ? 75 : 40;
    else score = n < 10 ? 46 : Math.min(88, Math.round(48 + w30.p * 34));
    if (score >= 60) activeGroups.add(def.group);
    return { id: def.id, code: def.code, enabled: true, health: 'NOMINAL', score };
  });

  const avgScore = modules.filter((m) => m.enabled).reduce((s, m) => s + m.score, 0) / Math.max(1, modActiveCnt);
  const calibratedConf = Math.min(92, Math.max(10, Math.round(avgScore * (n < 15 ? 0.72 : 1))));

  let signal: UcmieSnapshot['signal'] = 'INSUFFICIENT DATA';
  if (n < 10) signal = 'INSUFFICIENT DATA';
  else if (calibratedConf >= strongThreshold && activeGroups.size >= 3) signal = 'STRONG';
  else if (calibratedConf >= Math.max(55, strongThreshold - 15)) signal = 'MODERATE';
  else if (calibratedConf >= 45) signal = 'WEAK';
  else signal = 'NO SIGNAL';

  return {
    signal,
    confidence: calibratedConf,
    reliability: Math.min(95, Math.max(20, Math.round(50 + activeGroups.size * 7 + Math.min(n, 60) * 0.35))),
    indepSources: activeGroups.size,
    activeModules: modActiveCnt,
    roundsCount: n,
    eventsCount: exchanges.length,
    ema5,
    ema13,
    rsi7,
    support: Math.round(support * 100) / 100,
    chi2: chi.chi2,
    chi2Passed: chi.passed,
    runsZ: runs.z,
    runsPassed: runs.passed,
    wilsonPct: Math.round(w30.p * 1000) / 10,
    vetoed: false,
    vetoReasons: [],
    modules,
  };
}
