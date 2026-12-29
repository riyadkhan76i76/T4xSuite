import type { TrafficExchange } from '../types';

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
  mode: 'contains' | 'exact' | 'regex';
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
}

const CRASH_MARKER_RE = /\b(crash|round[_-]?end|round[_-]?over|bust|explode|finished|game[_-]?over)\b/i;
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
  const hay = `${ex.path}\n${ex.requestBody.slice(0, 800)}\n${ex.responseBody.slice(0, 800)}`;
  return CRASH_MARKER_RE.test(hay);
}

export function segmentExchangesIntoRounds(exchanges: TrafficExchange[]): {
  rounds: RoundSnapshot[];
  detectionMode: 'marker' | 'gap' | 'single';
} {
  if (exchanges.length === 0) {
    return { rounds: [], detectionMode: 'single' };
  }

  const ordered = [...exchanges].sort((a, b) => a.timestamp - b.timestamp);

  // Strategy 1: explicit crash / round-end markers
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

interface TokenOccurrence {
  label: string;
  pattern: string;
  source: 'path' | 'header' | 'body' | 'url';
  isFileLoad: boolean;
  roundIndex: number;
  secBeforeCrash: number;
}

function extractTokens(ex: TrafficExchange): Array<{ label: string; pattern: string; source: 'path' | 'header' | 'body' | 'url'; isFileLoad: boolean }> {
  const out: Array<{ label: string; pattern: string; source: 'path' | 'header' | 'body' | 'url'; isFileLoad: boolean }> = [];
  const seen = new Set<string>();
  const push = (
    label: string,
    pattern: string,
    source: 'path' | 'header' | 'body' | 'url',
    isFileLoad: boolean
  ) => {
    const clean = pattern.trim();
    if (clean.length < 3 || clean.length > 80) return;
    const key = clean.toLowerCase();
    if (STOP_WORDS.has(key) || seen.has(key)) return;
    seen.add(key);
    out.push({ label: label.slice(0, 18), pattern: clean, source, isFileLoad });
  };

  const pathOnly = ex.path.split('?')[0] || '/';
  const isFile = FILE_LOAD_RE.test(ex.path);
  if (pathOnly !== '/' && pathOnly.length >= 3) {
    const segs = pathOnly.split('/').filter((s) => s.length >= 3 && s.length <= 28);
    const tail = segs[segs.length - 1] || pathOnly;
    push(tail, pathOnly, 'path', isFile);
  }

  // Extract JSON-like keys from body
  const bodySample = `${ex.requestBody.slice(0, 2000)}\n${ex.responseBody.slice(0, 2000)}`;
  const keyMatches = bodySample.match(/"([a-zA-Z_][a-zA-Z0-9_-]{2,24})"\s*:/g) || [];
  for (const raw of keyMatches.slice(0, 12)) {
    const m = raw.slice(1, raw.indexOf('"', 1));
    push(m, `"${m}"`, 'body', false);
  }

  // Notable path/query keywords
  const kwMatches = ex.path.match(/\b[a-zA-Z][a-zA-Z0-9_-]{3,20}\b/g) || [];
  for (const kw of kwMatches.slice(0, 6)) {
    if (!STOP_WORDS.has(kw.toLowerCase())) {
      push(kw, kw, 'url', isFile);
    }
  }

  return out;
}

export function analyzeRoundsForTags(
  rounds: RoundSnapshot[],
  detectionMode: 'manual' | 'marker' | 'gap' | 'single',
  requiredRounds: 2 | 3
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
    };
  }

  const perPattern = new Map<string, { meta: TokenOccurrence; countsByRound: number[]; timings: number[] }>();

  rounds.forEach((round, rIdx) => {
    const endTs = round.endedAt || round.exchanges[round.exchanges.length - 1]?.timestamp || Date.now();
    for (const ex of round.exchanges) {
      const secBefore = Math.max(0, (endTs - ex.timestamp) / 1000);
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
            timings: [],
          };
          perPattern.set(key, entry);
        }
        entry.countsByRound[rIdx]++;
        entry.timings.push(secBefore);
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

    const avg =
      entry.timings.length > 0
        ? Math.round((entry.timings.reduce((s, n) => s + n, 0) / entry.timings.length) * 10) / 10
        : null;
    const jitter =
      entry.timings.length >= 2
        ? Math.round((Math.max(...entry.timings) - Math.min(...entry.timings)) * 10) / 10
        : null;
    const inPreCrash34Window = avg !== null && avg >= 2.5 && avg <= 4.5;

    candidates.push({
      id: `cand-${key.replace(/[^a-z0-9]/gi, '_')}`,
      label: entry.meta.label,
      pattern: entry.meta.pattern,
      mode: 'contains',
      source: entry.meta.source,
      isFileLoad: entry.meta.isFileLoad,
      roundsSeen,
      consecutiveStreak: streak,
      requiredRounds,
      onceEveryRound,
      verified,
      avgSecBeforeCrash: avg,
      timingJitterSec: jitter,
      inPreCrash34Window,
    });
  }

  candidates.sort((a, b) => {
    if (a.verified !== b.verified) return a.verified ? -1 : 1;
    if (a.inPreCrash34Window !== b.inPreCrash34Window) return a.inPreCrash34Window ? -1 : 1;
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
  };
}
