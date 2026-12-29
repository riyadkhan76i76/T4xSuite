import type { TrafficExchange } from '../types';
import {
  computeHistConfidence,
  computeRobustHistStats,
  extractCrashMultiplierFromPacket,
  isAnalyticsOrNoiseTag,
  isCrashLikeTagText,
  isEndOfGameTagText,
  isMultiplierOrVolatileKey,
  isNetNoiseAssetUrl,
  isPostCrashTagPattern,
  isPureMultiplierTagText,
  isWaitingOrBetPhaseTag,
  normalizeStructuralPathTag,
} from './triggerTapEngine';
import { extractAllJsonObjectsFromText, isHeartbeatPacket } from './triggerTapAnalytics';

export interface RoundSnapshot {
  id: number;
  startedAt: number;
  endedAt: number;
  exchanges: TrafficExchange[];
}

export interface DiscoveredTagCandidate {
  id: string;
  label: string;
  pattern: string;
  mode: 'contains' | 'exact' | 'regex' | 'json';
  source: 'path' | 'header' | 'body' | 'url';
  isFileLoad: boolean;
  roundsSeen: number;
  consecutiveStreak: number;
  requiredRounds: 2 | 3;
  onceEveryRound: boolean;
  verified: boolean;
  avgSecBeforeCrash: number | null;
  timingJitterSec: number | null;
  inPreCrash34Window: boolean;
  confidence?: number;
  medianSecBeforeCrash?: number | null;
  p10Sec?: number | null;
  p90Sec?: number | null;
  isPostCrash?: boolean;
  category?: string;
}

export interface RoundScanResult {
  totalRounds: number;
  totalExchanges: number;
  detectionMode: 'manual' | 'marker' | 'gap' | 'single';
  requiredRounds: 2 | 3;
  verifiedCount: number;
  readyForTrigger: boolean;
  excludedRepeatingCount: number;
  excludedBrokenStreakCount: number;
  candidates: DiscoveredTagCandidate[];
  crashMultipliers?: number[];
}

const FILE_LOAD_RE = /\.(json|js|mjs|wasm|bin|dat|xml|txt|css|png|jpe?g|webp|svg|mp3|ogg|wav)(\?|$)/i;
const STOP_WORDS = new Set([
  'http',
  'https',
  'true',
  'false',
  'null',
  'none',
  'undefined',
  'utf-8',
  'utf8',
  'gzip',
  'deflate',
  'br',
  'keep-alive',
  'application',
  'text',
  'html',
  'json',
  'content-type',
  'content-length',
  'accept',
  'user-agent',
  'origin',
  'referer',
  'cache-control',
]);

export function isCrashMarkerExchange(ex: TrafficExchange): boolean {
  const hay = `${ex.path}\n${ex.requestBody.slice(0, 1200)}\n${ex.responseBody.slice(0, 1200)}`;
  return isCrashLikeTagText(hay);
}

export function segmentExchangesIntoRounds(exchanges: TrafficExchange[]): {
  rounds: RoundSnapshot[];
  detectionMode: 'marker' | 'gap' | 'single';
} {
  if (exchanges.length === 0) {
    return { rounds: [], detectionMode: 'single' };
  }

  const ordered = [...exchanges].sort((a, b) => a.timestamp - b.timestamp);

  // Strategy 1: TriggerTap crash / round-end packet markers
  const markerIndices: number[] = [];
  ordered.forEach((ex, i) => {
    if (isCrashMarkerExchange(ex)) markerIndices.push(i);
  });
  if (markerIndices.length >= 2) {
    const rounds: RoundSnapshot[] = [];
    let startIdx = 0;
    for (const endIdx of markerIndices) {
      const slice = ordered.slice(startIdx, endIdx + 1);
      if (slice.length > 0) {
        rounds.push({
          id: rounds.length + 1,
          startedAt: slice[0].timestamp,
          endedAt: slice[slice.length - 1].timestamp,
          exchanges: slice,
        });
      }
      startIdx = endIdx + 1;
    }
    return { rounds, detectionMode: 'marker' };
  }

  // Strategy 2: time gap >= 5s between exchanges
  const gapRounds: RoundSnapshot[] = [];
  let bucket: TrafficExchange[] = [ordered[0]];
  for (let i = 1; i < ordered.length; i++) {
    const prev = ordered[i - 1];
    const cur = ordered[i];
    if (cur.timestamp - prev.timestamp >= 5000) {
      gapRounds.push({
        id: gapRounds.length + 1,
        startedAt: bucket[0].timestamp,
        endedAt: bucket[bucket.length - 1].timestamp,
        exchanges: bucket,
      });
      bucket = [cur];
    } else {
      bucket.push(cur);
    }
  }
  if (bucket.length > 0) {
    gapRounds.push({
      id: gapRounds.length + 1,
      startedAt: bucket[0].timestamp,
      endedAt: bucket[bucket.length - 1].timestamp,
      exchanges: bucket,
    });
  }

  if (gapRounds.length >= 2) {
    return { rounds: gapRounds, detectionMode: 'gap' };
  }

  return { rounds: gapRounds, detectionMode: 'single' };
}

interface ExtractedToken {
  label: string;
  pattern: string;
  source: 'path' | 'header' | 'body' | 'url';
  isFileLoad: boolean;
  category: string;
}

interface TokenOccurrence extends ExtractedToken {
  roundIndex: number;
  secBeforeCrash: number;
}

function classifyNetCategory(ex: TrafficExchange): string {
  const path = ex.path.toLowerCase();
  const mime = (ex.mimeType || '').toLowerCase();
  if (path.includes('ws') || mime.includes('websocket')) return 'WS';
  if (mime.includes('wasm') || /\.wasm(\?|$)/.test(path)) return 'WASM';
  if (mime.includes('javascript') || /\.(js|mjs)(\?|$)/.test(path)) return 'JS';
  if (mime.includes('css') || /\.css(\?|$)/.test(path)) return 'CSS';
  if (mime.includes('font') || /\.(woff2?|ttf|otf)(\?|$)/.test(path)) return 'FONT';
  if (mime.includes('image') || mime.includes('audio') || mime.includes('video')) return 'MEDIA';
  if (mime.includes('html') || /\.html?(\?|$)/.test(path)) return 'DOC';
  return 'FETCH_XHR';
}

function extractTokens(ex: TrafficExchange): ExtractedToken[] {
  if (isNetNoiseAssetUrl(ex.url)) return [];

  const out: ExtractedToken[] = [];
  const seen = new Set<string>();
  const category = classifyNetCategory(ex);
  const srcTag = category === 'JS' ? 'NET-JS' : category === 'CSS' ? 'NET-CSS' : 'API-REQ';

  const push = (
    label: string,
    pattern: string,
    source: 'path' | 'header' | 'body' | 'url',
    isFileLoad: boolean,
  ) => {
    const clean = normalizeStructuralPathTag(pattern);
    if (clean.length < 3 || clean.length > 80) return;
    if (isPureMultiplierTagText(clean)) return;
    if (isEndOfGameTagText(clean)) return;
    if (isWaitingOrBetPhaseTag(clean, srcTag)) return;
    if (isAnalyticsOrNoiseTag(clean, srcTag, ex.url)) return;
    const key = clean.toLowerCase();
    if (STOP_WORDS.has(key) || seen.has(key)) return;
    seen.add(key);
    out.push({ label: label.slice(0, 18), pattern: clean, source, isFileLoad, category });
  };

  const pathOnly = ex.path.split('?')[0] || '/';
  const isFile = FILE_LOAD_RE.test(ex.path);
  if (pathOnly !== '/' && pathOnly.length >= 3) {
    const segs = pathOnly.split('/').filter((s) => s.length >= 3 && s.length <= 28);
    const tail = segs[segs.length - 1] || pathOnly;
    push(tail, pathOnly, 'path', isFile);
  }

  // Extract structured JSON keys, compound FULL-WS signatures, and event names (skip heartbeats, volatile multipliers & noise)
  const bodySample = `${ex.requestBody.slice(0, 2400)}\n${ex.responseBody.slice(0, 2400)}`.trim();
  if (!isHeartbeatPacket(bodySample)) {
    const jsonObjs = extractAllJsonObjectsFromText(bodySample, 3);
    const skipWrap = new Set(['data', 'payload', 'message', 'msg', 'body', 'params', 'd', 'p', 'args', 'result', 'info', 'game', 'round', 'state', 'status', 'action', 'event', 'type']);
    const semKeys = new Set(['event', 'eventtype', 'ev', 'type', 'action', 'act', 'command', 'cmd', 'op', 'signal', 'method', 'topic', 'target', 'status', 'state', 'newstate', 'newstateid', 'stage', 'phase', 'step', 'mode', 'gamestate', 'roundstate', 'roundstatus']);
    for (const root of jsonObjs) {
      if (!root || typeof root !== 'object') continue;
      const comp: Record<string, unknown> = {};
      let cnt = 0;
      const walk = (nd: unknown, dp: number) => {
        if (dp > 4 || cnt >= 3 || !nd || typeof nd !== 'object') return;
        if (Array.isArray(nd)) {
          for (let i = 0; i < Math.min(nd.length, 4) && cnt < 3; i++) walk(nd[i], dp + 1);
          return;
        }
        const rec = nd as Record<string, unknown>;
        for (const k of Object.keys(rec)) {
          if (cnt >= 3) break;
          const lk = k.toLowerCase();
          if (isMultiplierOrVolatileKey(k) || skipWrap.has(lk)) continue;
          const v = rec[k];
          if (typeof v === 'boolean' || (typeof v === 'number' && Number.isInteger(v) && semKeys.has(lk)) || (typeof v === 'string' && v.trim() && v.trim().length <= 28 && !isPureMultiplierTagText(v.trim()) && !/^https?:/i.test(v.trim()))) {
            if (!(k in comp)) {
              comp[k] = typeof v === 'string' ? v.trim() : v;
              cnt++;
            }
          }
        }
        for (const k of Object.keys(rec)) {
          if (!isMultiplierOrVolatileKey(k) && rec[k] && typeof rec[k] === 'object') walk(rec[k], dp + 1);
        }
      };
      walk(root, 0);
      if (cnt >= 2) {
        const compStr = JSON.stringify(comp);
        if (compStr.length <= 100) push(compStr.slice(0, 18), compStr, 'body', false);
      }
    }

    const keyMatches = bodySample.match(/"([a-zA-Z_][a-zA-Z0-9_-]{2,24})"\s*:/g) || [];
    for (const raw of keyMatches.slice(0, 18)) {
      const m = raw.slice(1, raw.indexOf('"', 1));
      if (isMultiplierOrVolatileKey(m)) continue;
      push(m, `"${m}"`, 'body', false);
    }

    // Extract event/type/action string signatures (e.g. "event":"roundStart")
    const evMatches = bodySample.match(/"(event|type|action|cmd|method|topic|channel|target)"\s*:\s*"([a-zA-Z0-9_.:-]{2,32})"/gi) || [];
    for (const raw of evMatches.slice(0, 8)) {
      const cleaned = raw.replace(/\s+/g, '');
      push(cleaned.split(':')[1]?.replace(/"/g, '') || cleaned.slice(0, 18), cleaned, 'body', false);
    }

    // XML packet tags (e.g. <roundEnd status="finished">)
    if (bodySample.startsWith('<') && !bodySample.startsWith('<!DOCTYPE') && !bodySample.startsWith('<html')) {
      const xm = bodySample.match(/^<([a-zA-Z_][a-zA-Z0-9_.:-]{1,40})([^>]{0,280})>/);
      if (xm) {
        push(`<${xm[1]}`, `<${xm[1]}`, 'body', false);
        const attrRe = /([a-zA-Z_][a-zA-Z0-9_.:-]{1,28})\s*=\s*"([^"]{1,32})"/g;
        let am: RegExpExecArray | null;
        while ((am = attrRe.exec(xm[2] || '')) !== null) {
          if (!isMultiplierOrVolatileKey(am[1]) && !isPureMultiplierTagText(am[2])) {
            push(`${am[1]}="${am[2]}"`, `${am[1]}="${am[2]}"`, 'body', false);
          }
        }
      }
    }
  }

  // Notable path/query keywords
  const kwMatches = ex.path.match(/\b[a-zA-Z][a-zA-Z0-9_-]{3,20}\b/g) || [];
  for (const kw of kwMatches.slice(0, 6)) {
    if (!STOP_WORDS.has(kw.toLowerCase()) && !isMultiplierOrVolatileKey(kw)) {
      push(kw, kw, 'url', isFile);
    }
  }

  return out;
}

export function analyzeRoundsForTags(
  rounds: RoundSnapshot[],
  detectionMode: 'manual' | 'marker' | 'gap' | 'single',
  requiredRounds: 2 | 3,
): RoundScanResult {
  const totalRounds = rounds.length;
  const totalExchanges = rounds.reduce((sum, r) => sum + r.exchanges.length, 0);

  if (totalRounds === 0) {
    return {
      totalRounds: 0,
      totalExchanges: 0,
      detectionMode,
      requiredRounds,
      verifiedCount: 0,
      readyForTrigger: false,
      excludedRepeatingCount: 0,
      excludedBrokenStreakCount: 0,
      candidates: [],
      crashMultipliers: [],
    };
  }

  const perPattern = new Map<
    string,
    { meta: TokenOccurrence; countsByRound: number[]; timingsMs: number[] }
  >();
  const crashMultipliers: number[] = [];

  rounds.forEach((round, rIdx) => {
    const endTs = round.endedAt || round.exchanges[round.exchanges.length - 1]?.timestamp || Date.now();
    for (const ex of round.exchanges) {
      const mult = extractCrashMultiplierFromPacket(`${ex.requestBody}\n${ex.responseBody}`);
      if (mult >= 1) crashMultipliers.push(mult);

      const msBefore = Math.max(0, endTs - ex.timestamp);
      const secBefore = msBefore / 1000;
      const tokens = extractTokens(ex);
      for (const tok of tokens) {
        const key = tok.pattern.toLowerCase();
        let entry = perPattern.get(key);
        if (!entry) {
          entry = {
            meta: {
              ...tok,
              roundIndex: rIdx,
              secBeforeCrash: secBefore,
            },
            countsByRound: new Array(totalRounds).fill(0),
            timingsMs: [],
          };
          perPattern.set(key, entry);
        }
        entry.countsByRound[rIdx]++;
        entry.timingsMs.push(msBefore);
      }
    }
  });

  let excludedRepeatingCount = 0;
  let excludedBrokenStreakCount = 0;
  const candidates: DiscoveredTagCandidate[] = [];

  for (const [key, entry] of perPattern.entries()) {
    const maxInOneRound = Math.max(...entry.countsByRound);
    if (maxInOneRound > 1) {
      excludedRepeatingCount++;
      continue;
    }

    const roundsSeen = entry.countsByRound.filter((c) => c === 1).length;
    let streak = 0;
    for (let i = totalRounds - 1; i >= 0; i--) {
      if (entry.countsByRound[i] === 1) streak++;
      else break;
    }

    if (totalRounds >= requiredRounds && streak < requiredRounds) {
      excludedBrokenStreakCount++;
    }

    const onceEveryRound = roundsSeen === totalRounds;
    const verified = totalRounds >= requiredRounds && streak >= requiredRounds;

    const stats = computeRobustHistStats(entry.timingsMs);
    const medianSec = entry.timingsMs.length > 0 ? Math.round((stats.median / 1000) * 10) / 10 : null;
    const avgSec = entry.timingsMs.length > 0 ? Math.round((stats.mean / 1000) * 10) / 10 : null;
    const jitterSec = entry.timingsMs.length >= 2 ? Math.round((stats.jitter / 1000) * 10) / 10 : null;
    const p10Sec = entry.timingsMs.length >= 2 ? Math.round((stats.p10 / 1000) * 10) / 10 : null;
    const p90Sec = entry.timingsMs.length >= 2 ? Math.round((stats.p90 / 1000) * 10) / 10 : null;
    const confidence = computeHistConfidence(entry.timingsMs.length, stats.jitter, maxInOneRound);
    const inPreCrash34Window =
      medianSec !== null && medianSec >= 2.5 && medianSec <= 4.5 && !isPostCrashTagPattern(entry.meta.pattern);
    const isPostCrash = isPostCrashTagPattern(entry.meta.pattern);

    candidates.push({
      id: `cand-${key.replace(/[^a-z0-9]/gi, '_')}`,
      label: entry.meta.label,
      pattern: entry.meta.pattern,
      mode: entry.meta.pattern.startsWith('{') || (entry.meta.pattern.includes(':') && !entry.meta.pattern.includes('://')) ? 'json' : 'contains',
      source: entry.meta.source,
      isFileLoad: entry.meta.isFileLoad,
      roundsSeen,
      consecutiveStreak: streak,
      requiredRounds,
      onceEveryRound,
      verified,
      avgSecBeforeCrash: avgSec,
      medianSecBeforeCrash: medianSec,
      timingJitterSec: jitterSec,
      p10Sec,
      p90Sec,
      inPreCrash34Window,
      confidence,
      isPostCrash,
      category: entry.meta.category,
    });
  }

  candidates.sort((a, b) => {
    if (a.verified !== b.verified) return a.verified ? -1 : 1;
    if (Boolean(a.isPostCrash) !== Boolean(b.isPostCrash)) return a.isPostCrash ? 1 : -1;
    if (a.inPreCrash34Window !== b.inPreCrash34Window) return a.inPreCrash34Window ? -1 : 1;
    if ((b.confidence || 0) !== (a.confidence || 0)) return (b.confidence || 0) - (a.confidence || 0);
    if (a.consecutiveStreak !== b.consecutiveStreak) return b.consecutiveStreak - a.consecutiveStreak;
    return b.roundsSeen - a.roundsSeen;
  });

  const verifiedCount = candidates.filter((c) => c.verified).length;
  return {
    totalRounds,
    totalExchanges,
    detectionMode,
    requiredRounds,
    verifiedCount,
    readyForTrigger: verifiedCount > 0,
    excludedRepeatingCount,
    excludedBrokenStreakCount,
    candidates: candidates.slice(0, 60),
    crashMultipliers: crashMultipliers.slice(-200),
  };
}
