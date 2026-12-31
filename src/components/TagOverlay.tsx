import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Tag,
  Folder,
  FolderOpen,
  FileCode2,
  FileSearch,
  Plus,
  Trash2,
  Search,
  Copy,
  Check,
  Send,
  ChevronRight,
  ChevronDown,
  GripHorizontal,
  Upload,
  AlertTriangle,
  Crosshair,
  Lock,
  Unlock,
  Play,
  Square,
  Zap,
  RotateCcw,
  Target,
  Radio,
  RefreshCw,
} from 'lucide-react';
import type { TrafficExchange } from '../types';
import { exchangeToRawRequest, tryPrettyFormat } from '../lib/httpTools';
import {
  analyzeRoundsForTags,
  isCrashMarkerExchange,
  segmentExchangesIntoRounds,
  type DiscoveredTagCandidate,
  type RoundScanResult,
  type RoundSnapshot,
} from '../lib/roundTagFinder';

import {
  analyzeCrashFileBytes,
  buildPayloadMatchContext,
  compileTagEntry,
  isPostCrashTagPattern,
  parseTagList,
  prettyJsonIfPossible,
  sanitizeTargetLabel,
  testCompiledTagEntry,
  tryDecodeStringExtras,
  type CompiledTagEntry,
  type TagMatchMode,
} from '../lib/triggerTapEngine';
import {
  NET_CAT_LIST,
  computeCrashRangeDistribution,
  computeHistoricalTagPredictions,
  evaluateUcmieSnapshot,
  suggestTagsForContent,
  type DiscoveredLiveTag,
  type MultiSourceTagCandidate,
  type NetAssetCategory,
  type PreCrashSequenceReport,
} from '../lib/triggerTapAnalytics';
import {
  trafficWorker,
  type WorkerStatusSnapshot,
} from '../lib/trafficWorkerClient';

type MatchMode = TagMatchMode;
type V5PanelTab = 'find' | 'seq' | 'deep' | 'dist' | 'hist' | 'ucmie';
type FindFilter = 'all' | 'once' | 'json' | 'wsapi';

interface MatchClickLogEntry {
  id: string;
  time: string;
  tag: string;
  status: 'CLICKED' | 'CD' | '1x/R' | 'NO_TARGET' | 'BLOCKED' | 'NO_MATCH';
  detail: string;
  latencyMs: number | null;
}
type OverlayTab = 'tags' | 'files' | 'auto' | 'analyzer';
type FileFilter = 'all' | 'tagged' | '2xx' | 'err';
type CandidateFilter = 'verified' | 'all' | 'once' | 'precrash' | 'files';

interface LockedTarget {
  selector: string;
  label: string;
  x: number;
  y: number;
  mode: 'element' | 'point';
}

interface ClickerPrefs {
  target: LockedTarget | null;
  locked: boolean;
  roundOnce: boolean;
  cooldownMs: number;
  triggerTagId: string; // '' = any enabled tag
  requiredRounds: 2 | 3;
}

interface ButtonOption {
  selector: string;
  label: string;
  x: number;
  y: number;
  disabled: boolean;
}

interface FastClickResult {
  ok: boolean;
  clickMs: number;
  reason?: string;
}

type CompiledRule = CompiledTagEntry;

interface TagRule {
  id: string;
  label: string;
  pattern: string;
  mode: MatchMode;
  caseSensitive: boolean;
  enabled: boolean;
  color: string;
}

interface FileAnalysis {
  name: string;
  sizeBytes: number;
  mimeType: string;
  printableRatio: number;
  lineCount: number;
  isJson: boolean;
  detectedFormat: string;
  jsonKeys: string[];
  hashLikeCount: number;
  multCount: number;
  multipliers: string[];
  numberSamples: string[];
  keywordCounts: Array<{ label: string; count: number }>;
  verdict: string;
  sha256: string | null;
  preview: string;
  truncated: boolean;
}

interface TagOverlayProps {
  exchanges: TrafficExchange[];
  onSendToRepeater: (raw: string, scheme: 'http' | 'https', title?: string) => void;
}

const STORAGE_KEY = 't4x_overlay_tags_v1';
const CLICKER_STORAGE_KEY = 't4x_overlay_clicker_v1';
const MAX_ANALYZE_BYTES = 20 * 1024 * 1024;
const MAX_PREVIEW_CHARS = 8000;

function loadClickerPrefs(): ClickerPrefs {
  try {
    const raw = localStorage.getItem(CLICKER_STORAGE_KEY);
    if (!raw) {
      return { target: null, locked: false, roundOnce: true, cooldownMs: 800, triggerTagId: '', requiredRounds: 2 };
    }
    const p = JSON.parse(raw);
    return {
      target:
        p &&
        p.target &&
        typeof p.target.x === 'number' &&
        typeof p.target.y === 'number' &&
        typeof p.target.label === 'string'
          ? {
              selector: typeof p.target.selector === 'string' ? p.target.selector : '',
              label: p.target.label,
              x: p.target.x,
              y: p.target.y,
              mode: p.target.mode === 'point' ? 'point' : 'element',
            }
          : null,
      locked: Boolean(p?.locked),
      roundOnce: p?.roundOnce !== false,
      cooldownMs: Math.max(0, Math.min(10_000, Number(p?.cooldownMs) || 800)),
      triggerTagId: typeof p?.triggerTagId === 'string' ? p.triggerTagId : '',
      requiredRounds: p?.requiredRounds === 3 ? 3 : 2,
    };
  } catch {
    return { target: null, locked: false, roundOnce: true, cooldownMs: 800, triggerTagId: '', requiredRounds: 2 };
  }
}

function buildCssSelector(el: Element): string {
  if (el.id) {
    return `#${CSS.escape(el.id)}`;
  }
  const parts: string[] = [];
  let cur: Element | null = el;
  let depth = 0;
  while (cur && cur !== document.body && cur !== document.documentElement && depth < 5) {
    let seg = cur.tagName.toLowerCase();
    const aria = cur.getAttribute('aria-label');
    if (aria && depth === 0) {
      seg += `[aria-label="${aria.replace(/"/g, '\\"')}"]`;
      parts.unshift(seg);
      break;
    }
    const parent: Element | null = cur.parentElement;
    if (parent) {
      const tagName = cur.tagName;
      const sameTag = Array.from(parent.children).filter((c) => c.tagName === tagName);
      if (sameTag.length > 1) {
        seg += `:nth-of-type(${sameTag.indexOf(cur) + 1})`;
      }
    }
    parts.unshift(seg);
    cur = parent;
    depth++;
  }
  return parts.join(' > ');
}

const INTERACTIVE_SELECTOR = 'button, a[href], [role="button"], input[type="submit"], input[type="button"], [tabindex="0"]';

function findInteractiveTarget(node: Element | null): HTMLElement | null {
  if (!node || node.closest('[data-t4x-overlay="true"]')) return null;
  const closest = node.closest(INTERACTIVE_SELECTOR);
  if (closest instanceof HTMLElement && !closest.closest('[data-t4x-overlay="true"]')) {
    return closest;
  }
  if (node instanceof HTMLElement) return node;
  if (node.parentElement instanceof HTMLElement && !node.parentElement.closest('[data-t4x-overlay="true"]')) {
    return node.parentElement;
  }
  return null;
}

function getElementLabel(el: Element): string {
  const aria = el.getAttribute('aria-label')?.trim();
  const txt = (el.textContent || '').replace(/\s+/g, ' ').trim();
  const title = el.getAttribute('title')?.trim();
  const val = el instanceof HTMLInputElement ? el.value.trim() : '';
  const raw = aria || txt || val || title || el.tagName.toLowerCase();
  return raw.slice(0, 26);
}

function scanPageButtons(): ButtonOption[] {
  const nodes = Array.from(document.querySelectorAll('button, [role="button"], input[type="submit"], input[type="button"]'));
  const results: ButtonOption[] = [];
  const seen = new Set<string>();
  for (const node of nodes) {
    if (!(node instanceof HTMLElement) || node.closest('[data-t4x-overlay="true"]')) continue;
    const r = node.getBoundingClientRect();
    if (r.width < 8 || r.height < 8) continue;
    const selector = buildCssSelector(node);
    if (!selector || seen.has(selector)) continue;
    seen.add(selector);
    const rawLabel = getElementLabel(node);
    const label = sanitizeTargetLabel(rawLabel) || rawLabel;
    const disabled = node instanceof HTMLButtonElement || node instanceof HTMLInputElement ? node.disabled : node.getAttribute('aria-disabled') === 'true';
    results.push({
      selector,
      label: label || node.tagName.toLowerCase(),
      x: Math.round(r.left + r.width / 2),
      y: Math.round(r.top + r.height / 2),
      disabled,
    });
    if (results.length >= 40) break;
  }
  return results;
}

function dispatchFastClick(el: HTMLElement, x: number, y: number): FastClickResult {
  const tClick0 = performance.now();
  if (el.tagName === 'IFRAME') {
    return {
      ok: false,
      clickMs: Math.round((performance.now() - tClick0) * 100) / 100,
      reason: 'Target is inside a sandboxed iframe. Browsers block clicking inside it; lock a real page button instead.',
    };
  }
  if ((el instanceof HTMLButtonElement || el instanceof HTMLInputElement) && el.disabled) {
    return {
      ok: false,
      clickMs: Math.round((performance.now() - tClick0) * 100) / 100,
      reason: `Locked button "${getElementLabel(el)}" is currently disabled.`,
    };
  }

  const init: MouseEventInit = {
    bubbles: true,
    cancelable: true,
    composed: true,
    view: window,
    clientX: x,
    clientY: y,
    button: 0,
    buttons: 1,
  };
  const fire = (evt: Event) => {
    try {
      el.dispatchEvent(evt);
    } catch {
      // Keep firing remaining sequence
    }
  };
  if (typeof PointerEvent === 'function') {
    fire(new PointerEvent('pointerdown', { ...init, pointerId: 1, pointerType: 'mouse', isPrimary: true }));
  }
  fire(new MouseEvent('mousedown', init));
  if (typeof PointerEvent === 'function') {
    fire(new PointerEvent('pointerup', { ...init, buttons: 0, pointerId: 1, pointerType: 'mouse', isPrimary: true }));
  }
  fire(new MouseEvent('mouseup', { ...init, buttons: 0 }));
  try {
    el.click();
  } catch {
    fire(new MouseEvent('click', { ...init, buttons: 0 }));
  }
  return {
    ok: true,
    clickMs: Math.max(0.01, Math.round((performance.now() - tClick0) * 100) / 100),
  };
}

const DEFAULT_TAGS: TagRule[] = [
  {
    id: 'tag-json',
    label: 'JSON',
    pattern: 'application/json',
    mode: 'contains',
    caseSensitive: false,
    enabled: true,
    color: '#ef4444',
  },
  {
    id: 'tag-auth',
    label: 'Auth',
    pattern: 'authorization',
    mode: 'contains',
    caseSensitive: false,
    enabled: true,
    color: '#f97316',
  },
  {
    id: 'tag-api',
    label: 'API',
    pattern: '/api/',
    mode: 'contains',
    caseSensitive: false,
    enabled: true,
    color: '#fb7185',
  },
];

function loadSavedTags(): TagRule[] {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return DEFAULT_TAGS;
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return DEFAULT_TAGS;
    return parsed.filter(
      (item): item is TagRule =>
        Boolean(item) &&
        typeof item.id === 'string' &&
        typeof item.label === 'string' &&
        typeof item.pattern === 'string' &&
        (item.mode === 'contains' || item.mode === 'exact' || item.mode === 'regex' || item.mode === 'json'),
    );
  } catch {
    return DEFAULT_TAGS;
  }
}

function buildExchangeHaystack(ex: TrafficExchange): string {
  const MAX_SCAN_CHARS = 12_000;
  const reqHeaders = ex.requestHeaders.map((h) => `${h.name}: ${h.value}`).join('\n');
  const respHeaders = ex.responseHeaders.map((h) => `${h.name}: ${h.value}`).join('\n');
  const reqRaw = ex.requestBody.length > MAX_SCAN_CHARS ? ex.requestBody.slice(0, MAX_SCAN_CHARS) : ex.requestBody;
  const respRaw = ex.responseBody.length > MAX_SCAN_CHARS ? ex.responseBody.slice(0, MAX_SCAN_CHARS) : ex.responseBody;
  const decodedReq = reqRaw ? tryDecodeStringExtras(reqRaw).text : '';
  const decodedResp = respRaw ? tryDecodeStringExtras(respRaw).text : '';
  const reqPart = decodedReq && decodedReq !== reqRaw ? `${reqRaw}\n${decodedReq}` : reqRaw;
  const respPart = decodedResp && decodedResp !== respRaw ? `${respRaw}\n${decodedResp}` : respRaw;
  return `${ex.method} ${ex.url}\n${ex.mimeType}\n${ex.status}\n${reqHeaders}\n${reqPart}\n${respHeaders}\n${respPart}`;
}

function isInvalidRegex(pattern: string, mode: MatchMode): boolean {
  if (mode !== 'regex' || !pattern.trim()) return false;
  try {
    new RegExp(pattern);
    return false;
  } catch {
    return true;
  }
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

async function analyzeLocalFile(file: File): Promise<FileAnalysis> {
  const buffer = await file.arrayBuffer();
  const bytes = new Uint8Array(buffer);
  const report = analyzeCrashFileBytes(file.name, file.size, bytes);

  let sha256: string | null = null;
  if (typeof crypto !== 'undefined' && crypto.subtle && bytes.length <= MAX_ANALYZE_BYTES) {
    try {
      const digest = await crypto.subtle.digest('SHA-256', bytes);
      sha256 = Array.from(new Uint8Array(digest))
        .map((b) => b.toString(16).padStart(2, '0'))
        .join('')
        .slice(0, 24);
    } catch {
      sha256 = null;
    }
  }

  return {
    name: report.fileName,
    sizeBytes: report.fileSize,
    mimeType: file.type || 'application/octet-stream',
    printableRatio: report.percent,
    lineCount: report.lineCount,
    isJson: report.likelyJson,
    detectedFormat: report.detectedFormat,
    jsonKeys: report.jsonKeys,
    hashLikeCount: report.hashCount,
    multCount: report.multCount,
    multipliers: report.multipliers,
    numberSamples: report.numberSamples,
    keywordCounts: [
      { label: 'Crash Terms', count: report.crashTerms.length },
      { label: 'JSON Terms', count: report.jsonTerms.length },
      { label: 'Cert / X.509', count: report.certTerms.length },
      { label: 'Multipliers (x)', count: report.multCount },
      { label: 'HTTP / URLs', count: report.httpUrlCount },
      { label: 'Tokens / Auth', count: report.authTokenCount },
      { label: 'Errors / Status', count: report.errorTermCount },
    ],
    verdict: report.verdict,
    sha256,
    preview: report.preview.slice(0, MAX_PREVIEW_CHARS),
    truncated: report.truncated || report.preview.length > MAX_PREVIEW_CHARS,
  };
}

function clampPosition(x: number, y: number, width: number, height: number) {
  const maxX = Math.max(8, window.innerWidth - width - 8);
  const maxY = Math.max(8, window.innerHeight - height - 8);
  return {
    x: Math.min(Math.max(8, x), maxX),
    y: Math.min(Math.max(8, y), maxY),
  };
}

export function TagOverlay({ exchanges, onSendToRepeater }: TagOverlayProps) {
  const [open, setOpen] = useState(false);
  const [activeTab, setActiveTab] = useState<OverlayTab>('tags');
  const [tags, setTags] = useState<TagRule[]>(loadSavedTags);

  // Add-tag form state
  const [newLabel, setNewLabel] = useState('');
  const [newPattern, setNewPattern] = useState('');
  const [newMode, setNewMode] = useState<MatchMode>('contains');
  const [newCaseSensitive, setNewCaseSensitive] = useState(false);

  // Files explorer state
  const [fileSearch, setFileSearch] = useState('');
  const [fileFilter, setFileFilter] = useState<FileFilter>('all');
  const [activeTagId, setActiveTagId] = useState<string | null>(null);
  const [expandedHosts, setExpandedHosts] = useState<Set<string>>(new Set());
  const [selectedExchangeId, setSelectedExchangeId] = useState<string | null>(null);
  const [previewSide, setPreviewSide] = useState<'response' | 'request' | 'headers'>('response');
  const [copiedId, setCopiedId] = useState<string | null>(null);

  // Analyzer state
  const [analysis, setAnalysis] = useState<FileAnalysis | null>(null);
  const [analyzing, setAnalyzing] = useState(false);
  const [analyzeError, setAnalyzeError] = useState<string | null>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);

  // Round Tag Finder state (2-3 consecutive rounds)
  const initialClicker = useMemo(loadClickerPrefs, []);
  const [requiredRounds, setRequiredRounds] = useState<2 | 3>(initialClicker.requiredRounds);
  const [watchingRounds, setWatchingRounds] = useState(false);
  const [manualRounds, setManualRounds] = useState<RoundSnapshot[]>([]);
  const [activeRoundStart, setActiveRoundStart] = useState<number | null>(null);
  const [activeRoundExchanges, setActiveRoundExchanges] = useState<TrafficExchange[]>([]);
  const [scanResult, setScanResult] = useState<RoundScanResult | null>(null);
  const [candidateFilter, setCandidateFilter] = useState<CandidateFilter>('all');
  const seenRoundIdsRef = useRef<Set<string>>(new Set());

  // Clicker / Target Lock state (persisted)
  const [armed, setArmed] = useState(false);
  const [lockedTarget, setLockedTarget] = useState<LockedTarget | null>(initialClicker.target);
  const [targetLocked, setTargetLocked] = useState(initialClicker.locked);
  const [roundOnce, setRoundOnce] = useState(initialClicker.roundOnce);
  const [roundLockedFired, setRoundLockedFired] = useState(false);
  const [cooldownMs, setCooldownMs] = useState(initialClicker.cooldownMs);
  const [triggerTagId, setTriggerTagId] = useState(initialClicker.triggerTagId);
  const [selectorInput, setSelectorInput] = useState(initialClicker.target?.selector || '');
  const [availableButtons, setAvailableButtons] = useState<ButtonOption[]>([]);
  const [picking, setPicking] = useState(false);
  const [hoverRect, setHoverRect] = useState<{ left: number; top: number; width: number; height: number; x: number; y: number; label: string; isIframe: boolean } | null>(null);
  const [pinPlacing, setPinPlacing] = useState(false);
  const [pinPos, setPinPos] = useState<{ x: number; y: number }>(() =>
    initialClicker.target
      ? { x: initialClicker.target.x, y: initialClicker.target.y }
      : { x: Math.round(window.innerWidth * 0.5), y: Math.round(window.innerHeight * 0.45) },
  );
  const [pinHoverLabel, setPinHoverLabel] = useState<string>('');
  const [clickHits, setClickHits] = useState(0);
  const [lastMatchMs, setLastMatchMs] = useState<number | null>(null);
  const [lastClickMs, setLastClickMs] = useState<number | null>(null);
  const [lastLatencyMs, setLastLatencyMs] = useState<number | null>(null);
  const [lastTriggeredTag, setLastTriggeredTag] = useState<string | null>(null);
  const [clickFlash, setClickFlash] = useState(false);
  const [clickStatusNote, setClickStatusNote] = useState<{ kind: 'ok' | 'warn'; text: string } | null>(null);
  const [workerStatus, setWorkerStatus] = useState<WorkerStatusSnapshot>(() => trafficWorker.getStatus());

  // TriggerTap v5.0 passive local analytics & Match-Click state
  const [autoArmOnAdd, setAutoArmOnAdd] = useState(true);
  const [matchClickLog, setMatchClickLog] = useState<MatchClickLogEntry[]>([]);
  const [findFilter, setFindFilter] = useState<FindFilter>('all');
  const [v5Panel, setV5Panel] = useState<V5PanelTab | null>('find');
  const [seqLookbackMs, setSeqLookbackMs] = useState<500 | 1500 | 3500 | 10000>(3500);
  const [seqCatFilter, setSeqCatFilter] = useState<Record<NetAssetCategory, boolean>>({
    WS: true,
    FETCH_XHR: true,
    JS: true,
    CSS: true,
    DOC: true,
    WASM: true,
    FONT: true,
    MEDIA: true,
  });
  const [histMinSamples, setHistMinSamples] = useState(1);
  const [histMinConf, setHistMinConf] = useState(10);
  const [contentAnalyzeInput, setContentAnalyzeInput] = useState('');
  const [ucmieDisabled, setUcmieDisabled] = useState<Set<number>>(() => new Set());

  // Hot-path refs (zero React overhead during match + click)
  const lockedElRef = useRef<HTMLElement | null>(null);
  const lockedTargetRef = useRef<LockedTarget | null>(lockedTarget);
  const armedRef = useRef(armed);
  const targetLockedRef = useRef(targetLocked);
  const roundOnceRef = useRef(roundOnce);
  const cooldownMsRef = useRef(cooldownMs);
  const triggerTagIdRef = useRef(triggerTagId);
  const lastClickAtRef = useRef(0);
  const firedThisRoundRef = useRef(false);
  const seenTriggerIdsRef = useRef<Set<string>>(new Set());
  const compiledRulesRef = useRef<CompiledRule[]>([]);
  const pinDragRef = useRef<{ pointerId: number; startX: number; startY: number; ox: number; oy: number } | null>(null);

  // Floating drag coordinates
  const [badgePos, setBadgePos] = useState<{ x: number; y: number } | null>(null);
  const [panelPos, setPanelPos] = useState<{ x: number; y: number } | null>(null);
  const dragStateRef = useRef<{
    kind: 'badge' | 'panel';
    pointerId: number;
    startX: number;
    startY: number;
    originX: number;
    originY: number;
    moved: boolean;
  } | null>(null);

  useEffect(() => {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(tags));
    } catch {
      // Ignore quota errors
    }
  }, [tags]);

  // Persist clicker preferences
  useEffect(() => {
    try {
      const payload: ClickerPrefs = {
        target: lockedTarget,
        locked: targetLocked,
        roundOnce,
        cooldownMs,
        triggerTagId,
        requiredRounds,
      };
      localStorage.setItem(CLICKER_STORAGE_KEY, JSON.stringify(payload));
    } catch {
      // Ignore quota errors
    }
  }, [cooldownMs, lockedTarget, requiredRounds, roundOnce, targetLocked, triggerTagId]);

  // Refresh target button list when Auto tab opens
  useEffect(() => {
    if (open && activeTab === 'auto') {
      setAvailableButtons(scanPageButtons());
    }
  }, [activeTab, open]);

  // Update hovered target label while dragging crosshair pin
  useEffect(() => {
    if (!pinPlacing) return;
    const stack = document.elementsFromPoint(pinPos.x, pinPos.y);
    for (const node of stack) {
      if (node.closest('[data-t4x-overlay="true"]')) continue;
      if (node.tagName === 'IFRAME') {
        setPinHoverLabel('IFRAME (sandboxed)');
        return;
      }
      const interactive = findInteractiveTarget(node);
      if (interactive) {
        setPinHoverLabel(getElementLabel(interactive));
        return;
      }
    }
    setPinHoverLabel('');
  }, [pinPlacing, pinPos.x, pinPos.y]);

  // Sync hot-path refs
  useEffect(() => {
    armedRef.current = armed;
    targetLockedRef.current = targetLocked;
    lockedTargetRef.current = lockedTarget;
    roundOnceRef.current = roundOnce;
    cooldownMsRef.current = cooldownMs;
    triggerTagIdRef.current = triggerTagId;
  }, [armed, cooldownMs, lockedTarget, roundOnce, targetLocked, triggerTagId]);

  // Synchronous rule compiler so freshly added/toggled tags match in 0ms (no useEffect lag)
  const syncCompiledRules = useCallback((list: TagRule[]) => {
    const compiled: CompiledRule[] = [];
    for (const t of list) {
      if (!t.enabled || !t.pattern.trim()) continue;
      compiled.push(compileTagEntry(t.id, t.label, t.pattern, t.mode, t.caseSensitive));
    }
    compiledRulesRef.current = compiled;
    return compiled;
  }, []);

  const pushMatchClickLog = useCallback(
    (tag: string, status: MatchClickLogEntry['status'], detail: string, latencyMs: number | null = null) => {
      const d = new Date();
      const time = `${d.toTimeString().slice(0, 8)}.${String(d.getMilliseconds()).padStart(3, '0')}`;
      setMatchClickLog((prev) => [
        {
          id: `${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
          time,
          tag: tag.slice(0, 22),
          status,
          detail: detail.slice(0, 64),
          latencyMs,
        },
        ...prev,
      ].slice(0, 8));
    },
    [],
  );

  // Pre-compile enabled tag rules using TriggerTap engine (JSON, KV, JSONPath, Regex, Exact, Contains)
  useEffect(() => {
    syncCompiledRules(tags);
  }, [syncCompiledRules, tags]);

  // Resolve cached DOM element whenever lockedTarget changes
  useEffect(() => {
    if (!lockedTarget) {
      lockedElRef.current = null;
      return;
    }
    setSelectorInput(lockedTarget.selector || '');
    if (lockedTarget.mode === 'point' || !lockedTarget.selector) {
      lockedElRef.current = null;
      return;
    }
    try {
      const found = document.querySelector(lockedTarget.selector);
      lockedElRef.current = found && !found.closest('[data-t4x-overlay="true"]') ? findInteractiveTarget(found) : null;
    } catch {
      lockedElRef.current = null;
    }
  }, [lockedTarget]);

  const resolveClickableElement = useCallback((): { el: HTMLElement; x: number; y: number } | null => {
    const t = lockedTargetRef.current;
    if (!t) return null;

    if (t.mode === 'element') {
      const cached = lockedElRef.current;
      if (cached && cached.isConnected && !cached.closest('[data-t4x-overlay="true"]')) {
        const r = cached.getBoundingClientRect();
        if (r.width > 0 && r.height > 0) {
          return { el: cached, x: r.left + r.width / 2, y: r.top + r.height / 2 };
        }
      }
      if (t.selector) {
        try {
          const found = document.querySelector(t.selector);
          const btn = findInteractiveTarget(found);
          if (btn && btn.isConnected) {
            lockedElRef.current = btn;
            const r = btn.getBoundingClientRect();
            if (r.width > 0 && r.height > 0) {
              return { el: btn, x: r.left + r.width / 2, y: r.top + r.height / 2 };
            }
          }
        } catch {
          // Fall through to coordinate fallback
        }
      }
    }

    // Coordinate fallback (skips TagOverlay elements and resolves SVG/span up to real button)
    const stack = document.elementsFromPoint(t.x, t.y);
    for (const node of stack) {
      if (node.closest('[data-t4x-overlay="true"]')) continue;
      if (node.tagName === 'IFRAME' && node instanceof HTMLElement) {
        return { el: node, x: t.x, y: t.y };
      }
      const btn = findInteractiveTarget(node);
      if (btn) {
        return { el: btn, x: t.x, y: t.y };
      }
    }
    return null;
  }, []);

  const fireLockedClick = useCallback(
    (matchedLabel: string, matchStartMs?: number, matchDurationMs?: number) => {
      const t0 = matchStartMs ?? performance.now();
      const resolved = resolveClickableElement();
      if (!resolved) {
        setClickStatusNote({ kind: 'warn', text: 'Target button not visible on current screen. Re-pick or switch tab.' });
        pushMatchClickLog(matchedLabel, 'NO_TARGET', 'Target button not visible');
        return false;
      }
      const result = dispatchFastClick(resolved.el, resolved.x, resolved.y);
      const totalMs = Math.max(0.01, Math.round((performance.now() - t0) * 100) / 100);
      if (!result.ok) {
        setClickStatusNote({ kind: 'warn', text: result.reason || 'Unable to click target.' });
        pushMatchClickLog(matchedLabel, 'BLOCKED', result.reason || 'Click blocked', totalMs);
        return false;
      }
      lastClickAtRef.current = performance.now();
      setLastMatchMs(matchDurationMs !== undefined ? Math.max(0.01, Math.round(matchDurationMs * 100) / 100) : null);
      setLastClickMs(result.clickMs);
      setLastLatencyMs(totalMs);
      setLastTriggeredTag(matchedLabel);
      setClickHits((n) => n + 1);
      const btnLabel = getElementLabel(resolved.el);
      setClickStatusNote({
        kind: 'ok',
        text: `Clicked "${btnLabel}" in ${totalMs.toFixed(2)} ms`,
      });
      pushMatchClickLog(matchedLabel, 'CLICKED', `→ ${btnLabel}`, totalMs);
      setClickFlash(true);
      setTimeout(() => setClickFlash(false), 450);
      return true;
    },
    [pushMatchClickLog, resolveClickableElement],
  );

  // Unified sub-millisecond rule matcher + synchronous click trigger
  const matchAndFire = useCallback(
    (text: string, allowBypassLocks = false): boolean => {
      if (!allowBypassLocks && !armedRef.current) return false;

      const rules = triggerTagIdRef.current
        ? compiledRulesRef.current.filter((r) => r.id === triggerTagIdRef.current)
        : compiledRulesRef.current;
      if (rules.length === 0) return false;

      const tStart = performance.now();
      const ctx = buildPayloadMatchContext(text);
      for (const rule of rules) {
        if (testCompiledTagEntry(rule, ctx)) {
          const matchMs = performance.now() - tStart;
          if (!targetLockedRef.current || !lockedTargetRef.current) {
            setLastMatchMs(Math.max(0.01, Math.round(matchMs * 100) / 100));
            setLastTriggeredTag(rule.label);
            setClickStatusNote({ kind: 'warn', text: `Tag "${rule.label}" matched! Lock a target button to auto-click.` });
            pushMatchClickLog(rule.label, 'NO_TARGET', 'Matched, lock target to click', Math.max(0.01, Math.round(matchMs * 100) / 100));
            return false;
          }
          if (!allowBypassLocks && roundOnceRef.current && firedThisRoundRef.current) {
            pushMatchClickLog(rule.label, '1x/R', 'Blocked by 1×/R lock');
            return false;
          }
          const nowPerf = performance.now();
          if (!allowBypassLocks && nowPerf - lastClickAtRef.current < cooldownMsRef.current) {
            pushMatchClickLog(rule.label, 'CD', `Cooldown ${cooldownMsRef.current}ms`);
            return false;
          }
          const ok = fireLockedClick(rule.label, tStart, matchMs);
          if (ok && !allowBypassLocks && roundOnceRef.current) {
            firedThisRoundRef.current = true;
            setRoundLockedFired(true);
          }
          return ok;
        }
      }
      return false;
    },
    [fireLockedClick, pushMatchClickLog],
  );

  // Watch incoming exchanges for Round Recording, auto crash-reset, and <1ms Auto-Click Trigger
  useEffect(() => {
    if (exchanges.length === 0) return;

    // On first non-empty mount, snapshot existing demo/history IDs so they never auto-fire clicker
    if (seenTriggerIdsRef.current.size === 0 && !armedRef.current) {
      for (const ex of exchanges) {
        seenTriggerIdsRef.current.add(ex.id);
      }
    }

    // Feed live round recorder independently of instant trigger deduplication
    if (watchingRounds) {
      const toAdd = exchanges.filter((ex) => !seenRoundIdsRef.current.has(ex.id));
      if (toAdd.length > 0) {
        for (const ex of toAdd) seenRoundIdsRef.current.add(ex.id);
        setActiveRoundExchanges((prev) => [...prev, ...toAdd]);
      }
    }

    const fresh: TrafficExchange[] = [];
    for (const ex of exchanges) {
      if (!seenTriggerIdsRef.current.has(ex.id)) {
        seenTriggerIdsRef.current.add(ex.id);
        fresh.push(ex);
      }
    }
    if (fresh.length === 0) return;

    // Auto-unlock 1x/R latch if a new round crash marker arrives
    if (fresh.some(isCrashMarkerExchange) && firedThisRoundRef.current) {
      firedThisRoundRef.current = false;
      setRoundLockedFired(false);
    }

    // Fast-path <1ms match + click when armed (even warns & logs if target not locked yet)
    if (!armedRef.current) return;
    for (const ex of fresh) {
      if (matchAndFire(buildExchangeHaystack(ex))) {
        return;
      }
    }
  }, [exchanges, matchAndFire, watchingRounds]);

  // Subscribe directly to live Web Worker status & zero-delay incoming signals (WS / HTTP / worker)
  useEffect(() => {
    const unsubStatus = trafficWorker.subscribeStatus((snap) => {
      setWorkerStatus(snap);
    });
    const unsubSignals = trafficWorker.subscribeSignals((signal) => {
      if (signal.resetRound && firedThisRoundRef.current) {
        firedThisRoundRef.current = false;
        setRoundLockedFired(false);
      }
      if (signal.id) {
        if (seenTriggerIdsRef.current.has(signal.id)) return;
        seenTriggerIdsRef.current.add(signal.id);
      }
      if (!armedRef.current || !signal.text) return;
      matchAndFire(signal.text);
    });
    return () => {
      unsubStatus();
      unsubSignals();
    };
  }, [matchAndFire]);

  // Direct window event trigger + window.__t4xClicker bridge (0 React diff wait!)
  useEffect(() => {
    const onDirectSignal = (ev: Event) => {
      const detail = (ev as CustomEvent<{ id?: string; text?: string; tag?: string; resetRound?: boolean }>).detail;
      const payloadText = String(detail?.text || detail?.tag || '');
      if (detail?.resetRound) {
        firedThisRoundRef.current = false;
        setRoundLockedFired(false);
      }
      if (!payloadText) return;
      trafficWorker.dispatchWsFrame(payloadText, detail?.id, Boolean(detail?.resetRound));
    };
    window.addEventListener('t4x:tag-signal', onDirectSignal);
    (window as unknown as Record<string, unknown>).__t4xClicker = {
      trigger: (text: string) => matchAndFire(String(text || '')),
      pushWsMessage: (text: string, id?: string, resetRound = false) =>
        trafficWorker.dispatchWsFrame(String(text || ''), id, resetRound),
      click: () => fireLockedClick('DIRECT'),
      resetRound: () => {
        firedThisRoundRef.current = false;
        setRoundLockedFired(false);
      },
      status: () => ({
        armed: armedRef.current,
        locked: targetLockedRef.current,
        target: lockedTargetRef.current,
        roundOnce: roundOnceRef.current,
        firedThisRound: firedThisRoundRef.current,
        compiledRules: compiledRulesRef.current.length,
        worker: trafficWorker.getStatus(),
      }),
    };
    return () => {
      window.removeEventListener('t4x:tag-signal', onDirectSignal);
    };
  }, [fireLockedClick, matchAndFire]);

  // Interactive DOM button picker (capture-phase, mouse + touch safe, skips overlay UI)
  useEffect(() => {
    if (!picking) {
      setHoverRect(null);
      return;
    }

    const getHoverInfo = (clientX: number, clientY: number) => {
      const raw = document.elementFromPoint(clientX, clientY);
      if (!raw || raw.closest('[data-t4x-overlay="true"]')) return null;
      const isIframe = raw.tagName === 'IFRAME';
      const btn = isIframe ? (raw as HTMLElement) : findInteractiveTarget(raw);
      if (!btn) return null;
      const r = btn.getBoundingClientRect();
      return {
        btn,
        rect: {
          left: r.left,
          top: r.top,
          width: r.width,
          height: r.height,
          x: Math.round(r.left + r.width / 2),
          y: Math.round(r.top + r.height / 2),
          label: isIframe ? 'IFRAME (sandboxed)' : getElementLabel(btn),
          isIframe,
        },
      };
    };

    const onMove = (e: PointerEvent) => {
      const info = getHoverInfo(e.clientX, e.clientY);
      setHoverRect(info ? info.rect : null);
    };

    const onPick = (e: MouseEvent) => {
      const info = getHoverInfo(e.clientX, e.clientY);
      if (!info) return;
      e.preventDefault();
      e.stopPropagation();
      e.stopImmediatePropagation();
      if (info.rect.isIframe) {
        setPicking(false);
        setHoverRect(null);
        setOpen(true);
        setActiveTab('auto');
        setClickStatusNote({
          kind: 'warn',
          text: 'Cannot lock inside a sandboxed preview iframe. Pick a real page button or use the Button Selector.',
        });
        return;
      }
      const nextTarget: LockedTarget = {
        selector: buildCssSelector(info.btn),
        label: info.rect.label,
        x: info.rect.x,
        y: info.rect.y,
        mode: 'element',
      };
      lockedElRef.current = info.btn;
      setLockedTarget(nextTarget);
      setPinPos({ x: nextTarget.x, y: nextTarget.y });
      setSelectorInput(nextTarget.selector);
      setTargetLocked(true);
      setPicking(false);
      setHoverRect(null);
      setClickStatusNote({ kind: 'ok', text: `Locked "${nextTarget.label}" (${nextTarget.x}, ${nextTarget.y})` });
      setOpen(true);
      setActiveTab('auto');
    };

    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setPicking(false);
        setHoverRect(null);
      }
    };

    document.addEventListener('pointermove', onMove, true);
    document.addEventListener('click', onPick, true);
    document.addEventListener('keydown', onKey, true);
    return () => {
      document.removeEventListener('pointermove', onMove, true);
      document.removeEventListener('click', onPick, true);
      document.removeEventListener('keydown', onKey, true);
    };
  }, [picking]);

  useEffect(() => {
    const onResize = () => {
      setBadgePos((prev) => (prev ? clampPosition(prev.x, prev.y, 56, 56) : null));
      setPanelPos((prev) => (prev ? clampPosition(prev.x, prev.y, Math.min(372, window.innerWidth - 16), Math.min(540, window.innerHeight - 96)) : null));
    };
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, []);

  // Precompute haystacks and tag matches across T4xSuite exchanges
  const matchData = useMemo(() => {
    const exchangeTagMap = new Map<string, TagRule[]>();
    const tagCountMap = new Map<string, number>();
    let taggedExchangeCount = 0;

    const compiledPairs: Array<{ tag: TagRule; compiled: CompiledRule }> = [];
    for (const tag of tags) {
      tagCountMap.set(tag.id, 0);
      if (tag.enabled && tag.pattern.trim()) {
        compiledPairs.push({
          tag,
          compiled: compileTagEntry(tag.id, tag.label, tag.pattern, tag.mode, tag.caseSensitive),
        });
      }
    }

    if (compiledPairs.length === 0 || exchanges.length === 0) {
      return { exchangeTagMap, tagCountMap, taggedExchangeCount };
    }

    const scanLimit = open ? Math.min(exchanges.length, 2000) : Math.min(exchanges.length, 500);
    for (let i = 0; i < scanLimit; i++) {
      const ex = exchanges[i];
      const hay = buildExchangeHaystack(ex);
      const ctx = buildPayloadMatchContext(hay);
      const matched: TagRule[] = [];
      for (let j = 0; j < compiledPairs.length; j++) {
        const pair = compiledPairs[j];
        if (testCompiledTagEntry(pair.compiled, ctx)) {
          matched.push(pair.tag);
          tagCountMap.set(pair.tag.id, (tagCountMap.get(pair.tag.id) || 0) + 1);
        }
      }
      exchangeTagMap.set(ex.id, matched);
      if (matched.length > 0) taggedExchangeCount++;
    }

    return { exchangeTagMap, tagCountMap, taggedExchangeCount };
  }, [exchanges, open, tags]);

  // Auto-suggest candidate tags from captured hosts, paths, and JSON keys
  const suggestions = useMemo(() => {
    const existing = new Set(tags.map((t) => t.pattern.toLowerCase()));
    const freq = new Map<string, number>();
    for (const ex of exchanges.slice(0, 80)) {
      const segs = ex.path.split(/[/?&=._-]+/).filter((s) => s.length >= 3 && s.length <= 18 && /^[a-zA-Z]/.test(s));
      for (const seg of segs) {
        const lower = seg.toLowerCase();
        if (!existing.has(lower) && !['http', 'https', 'html', 'json', 'true', 'false'].includes(lower)) {
          freq.set(lower, (freq.get(lower) || 0) + 1);
        }
      }
    }
    return Array.from(freq.entries())
      .sort((a, b) => b[1] - a[1])
      .slice(0, 6)
      .map(([term]) => term);
  }, [exchanges, tags]);

  // Filtered and folder-grouped exchanges for the Files tab
  const filteredFolders = useMemo(() => {
    const q = fileSearch.trim().toLowerCase();
    const groups = new Map<string, TrafficExchange[]>();

    for (const ex of exchanges) {
      const matchedTags = matchData.exchangeTagMap.get(ex.id) || [];
      if (activeTagId && !matchedTags.some((t) => t.id === activeTagId)) continue;
      if (fileFilter === 'tagged' && matchedTags.length === 0) continue;
      if (fileFilter === '2xx' && (ex.status < 200 || ex.status >= 300)) continue;
      if (fileFilter === 'err' && ex.status < 400) continue;
      if (q) {
        const tagNames = matchedTags.map((t) => `${t.label} ${t.pattern}`).join(' ');
        const hay = `${ex.method} ${ex.host} ${ex.path} ${ex.status} ${ex.mimeType} ${tagNames}`.toLowerCase();
        if (!hay.includes(q)) continue;
      }
      const list = groups.get(ex.host) || [];
      list.push(ex);
      groups.set(ex.host, list);
    }

    return Array.from(groups.entries()).sort((a, b) => b[1].length - a[1].length);
  }, [activeTagId, exchanges, fileFilter, fileSearch, matchData.exchangeTagMap]);

  const selectedExchange = useMemo(
    () => exchanges.find((e) => e.id === selectedExchangeId) || null,
    [exchanges, selectedExchangeId],
  );

  const copySafe = useCallback((id: string, text: string) => {
    void navigator.clipboard
      ?.writeText(text)
      .then(() => {
        setCopiedId(id);
        setTimeout(() => setCopiedId((prev) => (prev === id ? null : prev)), 1400);
      })
      .catch(() => undefined);
  }, []);

  const detectTagMode = (pattern: string, requestedMode: MatchMode): MatchMode => {
    if (requestedMode !== 'contains') return requestedMode;
    const trimmed = pattern.trim();
    if (
      trimmed.startsWith('{') ||
      trimmed.startsWith('$.') ||
      trimmed.startsWith('$..') ||
      /^"[^"]+"\s*:/.test(trimmed) ||
      /^[a-zA-Z_][a-zA-Z0-9_.-]*\s*(?:==|!=|>=|<=|>|<|=)\s*.+/.test(trimmed)
    ) {
      return 'json';
    }
    return 'contains';
  };

  const handleAddTag = () => {
    const raw = newPattern.trim();
    if (!raw || isInvalidRegex(raw, newMode)) return;
    // Support TriggerTap quote/brace/bracket-safe multi-tag lists (e.g. {"state":3}, "event":"crash")
    const parts = newMode === 'regex' ? [raw] : parseTagList(raw);
    const items = parts.length > 0 ? parts : [raw];
    const createdList: TagRule[] = items.map((item, idx) => {
      const mode = detectTagMode(item, newMode);
      const label =
        items.length === 1 && newLabel.trim()
          ? newLabel.trim()
          : item.replace(/^["'{]+|["'}]+$/g, '').slice(0, 16) || `Tag ${idx + 1}`;
      return {
        id: `tag-${Date.now()}-${idx}-${Math.random().toString(36).slice(2, 6)}`,
        label,
        pattern: item,
        mode,
        caseSensitive: newCaseSensitive,
        enabled: true,
        color: '#ef4444',
      };
    });
    const nextTags = [...createdList, ...tags];
    setTags(nextTags);
    syncCompiledRules(nextTags);
    setNewLabel('');
    setNewPattern('');

    if (autoArmOnAdd) {
      seenTriggerIdsRef.current = new Set(exchanges.map((e) => e.id));
      firedThisRoundRef.current = false;
      setRoundLockedFired(false);
      lastClickAtRef.current = 0;
      const targetRule = createdList[0];
      if (targetRule && !triggerTagId) {
        triggerTagIdRef.current = '';
      }
      armedRef.current = true;
      setArmed(true);
      const joined = createdList.map((t) => t.pattern).join(', ');
      if (!targetLockedRef.current || !lockedTargetRef.current) {
        setClickStatusNote({
          kind: 'warn',
          text: `Added ${createdList.length} tag(s) & Armed. Lock a target button so click fires on match.`,
        });
      } else if (isPostCrashTagPattern(joined)) {
        setClickStatusNote({
          kind: 'warn',
          text: 'Warning: Post-Crash tag detected! Server closes round before sending this tag.',
        });
      } else {
        setClickStatusNote({
          kind: 'ok',
          text: `Added & Armed (${createdList.length}) — instant click ready on match.`,
        });
      }
    }
  };

  // TriggerTap v5.0 background Web Worker analytics (non-blocking UI)
  const analyticsSeqRef = useRef(0);
  const [workerAnalytics, setWorkerAnalytics] = useState<{
    liveDiscoveredTags: DiscoveredLiveTag[];
    seqReport: PreCrashSequenceReport;
    crashMults: number[];
    deepCandidates: MultiSourceTagCandidate[];
  }>({
    liveDiscoveredTags: [],
    seqReport: {
      sequences: [],
      topAssets: [],
      chains: [],
      categoryCounts: { WS: 0, FETCH_XHR: 0, JS: 0, CSS: 0, DOC: 0, WASM: 0, FONT: 0, MEDIA: 0 },
    },
    crashMults: [],
    deepCandidates: [],
  });

  useEffect(() => {
    const seq = ++analyticsSeqRef.current;
    void trafficWorker.analyzeTags(exchanges, seqLookbackMs).then((res) => {
      if (seq !== analyticsSeqRef.current) return;
      setWorkerAnalytics(res);
    });
  }, [exchanges, seqLookbackMs]);

  const { liveDiscoveredTags, seqReport, crashMults, deepCandidates } = workerAnalytics;

  const filteredLiveTags = useMemo(() => {
    return liveDiscoveredTags.filter((t) => {
      if (findFilter === 'once') return t.oncePerRound;
      if (findFilter === 'json') return t.mode === 'json' || t.cat === 'FULL-WS' || t.cat === 'JSON-SMS' || t.cat === 'STATE' || t.cat === 'FLAG';
      if (findFilter === 'wsapi') return t.cat === 'FULL-WS' || t.cat === 'JSON-SMS' || t.cat === 'API-SIG' || t.cat === 'EVENT';
      return true;
    });
  }, [findFilter, liveDiscoveredTags]);

  const distStats = useMemo(() => computeCrashRangeDistribution(crashMults), [crashMults]);

  const histPredictions = useMemo(
    () => computeHistoricalTagPredictions(seqReport, Math.max(1, histMinSamples), Math.max(0, Math.min(100, histMinConf))),
    [histMinConf, histMinSamples, seqReport],
  );

  const contentSuggestions = useMemo(
    () => suggestTagsForContent(contentAnalyzeInput, tags.map((t) => t.pattern)),
    [contentAnalyzeInput, tags],
  );

  const ucmieSnap = useMemo(
    () => evaluateUcmieSnapshot(exchanges, crashMults, ucmieDisabled),
    [crashMults, exchanges, ucmieDisabled],
  );

  const applyPatternRule = useCallback(
    (pattern: string, mode: MatchMode = 'contains', setAsTrigger = false) => {
      const clean = pattern.trim();
      if (!clean) return;
      const effectiveMode = detectTagMode(clean, mode);
      const existing = tags.find((t) => t.pattern.toLowerCase() === clean.toLowerCase());
      let chosenId = existing?.id || '';
      let nextTags = tags;
      if (existing) {
        if (!existing.enabled || existing.mode !== effectiveMode) {
          nextTags = tags.map((t) => (t.id === existing.id ? { ...t, enabled: true, mode: effectiveMode } : t));
          setTags(nextTags);
        }
      } else {
        const created: TagRule = {
          id: `tag-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
          label: clean.replace(/^["'{]+|["'}]+$/g, '').slice(0, 16) || 'Tag',
          pattern: clean,
          mode: effectiveMode,
          caseSensitive: false,
          enabled: true,
          color: '#ef4444',
        };
        chosenId = created.id;
        nextTags = [created, ...tags];
        setTags(nextTags);
      }
      // Sync immediately with zero useEffect delay
      syncCompiledRules(nextTags);
      if (setAsTrigger && chosenId) {
        triggerTagIdRef.current = chosenId;
        setTriggerTagId(chosenId);
      }
      if (setAsTrigger && autoArmOnAdd) {
        seenTriggerIdsRef.current = new Set(exchanges.map((e) => e.id));
        firedThisRoundRef.current = false;
        setRoundLockedFired(false);
        lastClickAtRef.current = 0;
        armedRef.current = true;
        setArmed(true);
        if (!targetLockedRef.current || !lockedTargetRef.current) {
          setClickStatusNote({
            kind: 'warn',
            text: `Tag "${clean.slice(0, 20)}" active & armed. Lock a button to fire click on match.`,
          });
        } else {
          setClickStatusNote({
            kind: 'ok',
            text: `Active & Armed "${clean.slice(0, 20)}" — click fires immediately on match.`,
          });
        }
      }
    },
    [autoArmOnAdd, exchanges, syncCompiledRules, tags],
  );

  const handleMatchNow = useCallback(() => {
    const compiled = syncCompiledRules(tags);
    if (compiled.length === 0) {
      setClickStatusNote({ kind: 'warn', text: 'Add and enable at least one Tag rule first.' });
      return;
    }
    if (exchanges.length === 0) {
      setClickStatusNote({ kind: 'warn', text: 'No captured traffic yet. Run Match Test or capture traffic first.' });
      pushMatchClickLog('SCAN', 'NO_MATCH', 'No captured traffic');
      return;
    }
    for (const ex of exchanges) {
      const hay = buildExchangeHaystack(ex);
      const t0 = performance.now();
      const ctx = buildPayloadMatchContext(hay);
      const rules = triggerTagIdRef.current
        ? compiled.filter((r) => r.id === triggerTagIdRef.current)
        : compiled;
      const hit = rules.find((r) => testCompiledTagEntry(r, ctx));
      if (hit) {
        const matchMs = performance.now() - t0;
        if (!targetLockedRef.current || !lockedTargetRef.current) {
          setLastMatchMs(Math.max(0.01, Math.round(matchMs * 100) / 100));
          setLastTriggeredTag(hit.label);
          setClickStatusNote({ kind: 'warn', text: `Matched "${hit.label}" in ${ex.path} — lock a target button to click.` });
          pushMatchClickLog(hit.label, 'NO_TARGET', `Matched ${ex.path}`, Math.max(0.01, Math.round(matchMs * 100) / 100));
          return;
        }
        fireLockedClick(hit.label, t0, matchMs);
        return;
      }
    }
    setClickStatusNote({ kind: 'warn', text: 'No current captured exchange matched active tag(s).' });
    pushMatchClickLog('SCAN', 'NO_MATCH', `Checked ${exchanges.length} item(s)`);
  }, [exchanges, fireLockedClick, pushMatchClickLog, syncCompiledRules, tags]);

  const toggleSeqCat = useCallback((cat: NetAssetCategory) => {
    setSeqCatFilter((prev) => ({ ...prev, [cat]: !prev[cat] }));
  }, []);

  const toggleUcmieModule = useCallback((id: number) => {
    setUcmieDisabled((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }, []);

  const handleLoadLastExchangePayload = useCallback(() => {
    const latest = exchanges[0];
    if (!latest) return;
    const raw = latest.responseBody?.trim() || latest.requestBody?.trim() || `${latest.method} ${latest.path}`;
    setContentAnalyzeInput(prettyJsonIfPossible(raw.slice(0, 4000)));
  }, [exchanges]);

  const handlePickFile = async (file: File | undefined) => {
    if (!file) return;
    setAnalyzeError(null);
    if (file.size > MAX_ANALYZE_BYTES) {
      setAnalyzeError(`File is ${formatBytes(file.size)}. Maximum local limit is 20 MB.`);
      return;
    }
    setAnalyzing(true);
    try {
      const result = await analyzeLocalFile(file);
      setAnalysis(result);
    } catch (err) {
      setAnalyzeError(err instanceof Error ? err.message : 'Unable to analyze local file.');
    } finally {
      setAnalyzing(false);
    }
  };

  const beginDrag = (kind: 'badge' | 'panel', e: React.PointerEvent<HTMLElement>) => {
    if ((e.target as HTMLElement).closest('button[data-nodrag="true"]')) return;
    const rect = (kind === 'badge' ? e.currentTarget : e.currentTarget.parentElement)?.getBoundingClientRect();
    if (!rect) return;
    dragStateRef.current = {
      kind,
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      originX: rect.left,
      originY: rect.top,
      moved: false,
    };
    e.currentTarget.setPointerCapture(e.pointerId);
  };

  const moveDrag = (e: React.PointerEvent<HTMLElement>) => {
    const state = dragStateRef.current;
    if (!state || state.pointerId !== e.pointerId) return;
    const dx = e.clientX - state.startX;
    const dy = e.clientY - state.startY;
    if (Math.hypot(dx, dy) > 5) state.moved = true;
    if (!state.moved) return;

    if (state.kind === 'badge') {
      setBadgePos(clampPosition(state.originX + dx, state.originY + dy, 56, 56));
    } else {
      const width = Math.min(372, window.innerWidth - 16);
      const height = Math.min(540, window.innerHeight - 96);
      setPanelPos(clampPosition(state.originX + dx, state.originY + dy, width, height));
    }
  };

  const endDrag = (e: React.PointerEvent<HTMLElement>) => {
    const state = dragStateRef.current;
    if (!state || state.pointerId !== e.pointerId) return;
    dragStateRef.current = null;
    if (e.currentTarget.hasPointerCapture(e.pointerId)) {
      e.currentTarget.releasePointerCapture(e.pointerId);
    }
    if (state.kind === 'badge' && !state.moved) {
      setOpen(true);
    }
  };

  const toggleFolder = (host: string) => {
    setExpandedHosts((prev) => {
      const next = new Set(prev);
      if (next.has(host)) next.delete(host);
      else next.add(host);
      return next;
    });
  };

  // Round scanner actions (enforces 2-3 consecutive rounds before verification)
  const handleStartWatchingRounds = () => {
    seenRoundIdsRef.current = new Set(exchanges.map((e) => e.id));
    setWatchingRounds(true);
    setActiveRoundStart(Date.now());
    setActiveRoundExchanges([]);
    firedThisRoundRef.current = false;
    setRoundLockedFired(false);
  };

  const handleMarkCrashEndRound = () => {
    const endedAt = Date.now();
    const roundExchanges = [...activeRoundExchanges];
    const startedAt = activeRoundStart ?? (roundExchanges[0]?.timestamp || endedAt);
    const nextRounds: RoundSnapshot[] = [
      ...manualRounds,
      {
        id: manualRounds.length + 1,
        startedAt,
        endedAt,
        exchanges: roundExchanges,
      },
    ];
    setManualRounds(nextRounds);
    setActiveRoundStart(endedAt);
    setActiveRoundExchanges([]);
    firedThisRoundRef.current = false;
    setRoundLockedFired(false);
    setScanResult(analyzeRoundsForTags(nextRounds, 'manual', requiredRounds));
  };

  const handleAutoScanExistingTraffic = () => {
    const { rounds, detectionMode } = segmentExchangesIntoRounds(exchanges);
    const result = analyzeRoundsForTags(rounds, detectionMode, requiredRounds);
    setScanResult(result);
    if (result.verifiedCount > 0) setCandidateFilter('verified');
    else setCandidateFilter('all');
  };

  const handleChangeRequiredRounds = (req: 2 | 3) => {
    setRequiredRounds(req);
    if (manualRounds.length > 0) {
      setScanResult(analyzeRoundsForTags(manualRounds, 'manual', req));
    } else if (scanResult) {
      const { rounds, detectionMode } = segmentExchangesIntoRounds(exchanges);
      setScanResult(analyzeRoundsForTags(rounds, detectionMode, req));
    }
  };

  const handleResetRounds = () => {
    setWatchingRounds(false);
    setManualRounds([]);
    setActiveRoundStart(null);
    setActiveRoundExchanges([]);
    setScanResult(null);
    firedThisRoundRef.current = false;
    setRoundLockedFired(false);
  };

  const handleResetRoundLock = () => {
    firedThisRoundRef.current = false;
    setRoundLockedFired(false);
    setClickStatusNote({ kind: 'ok', text: 'Round lock cleared — ready to click on next match.' });
  };

  const handleApplyCandidate = (cand: DiscoveredTagCandidate, armImmediately: boolean) => {
    const existing = tags.find((t) => t.pattern.toLowerCase() === cand.pattern.toLowerCase());
    let chosenId = existing?.id;
    if (existing) {
      setTags((prev) => prev.map((t) => (t.id === existing.id ? { ...t, enabled: true } : t)));
    } else {
      const created: TagRule = {
        id: `tag-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
        label: cand.label,
        pattern: cand.pattern,
        mode: cand.mode,
        caseSensitive: false,
        enabled: true,
        color: '#ef4444',
      };
      chosenId = created.id;
      setTags((prev) => [created, ...prev]);
    }
    if (chosenId) setTriggerTagId(chosenId);
    if (armImmediately && cand.verified) {
      seenTriggerIdsRef.current = new Set(exchanges.map((e) => e.id));
      firedThisRoundRef.current = false;
      setRoundLockedFired(false);
      setArmed(true);
      setClickStatusNote({
        kind: 'ok',
        text: `Verified (${cand.consecutiveStreak}/${cand.requiredRounds}R) & Armed "${cand.label}"`,
      });
    } else if (armImmediately && !cand.verified) {
      setClickStatusNote({
        kind: 'warn',
        text: `Tag added, waiting ${cand.requiredRounds} consecutive rounds (${cand.consecutiveStreak}/${cand.requiredRounds}R) before auto-arm.`,
      });
    }
  };

  const handleToggleArmed = () => {
    setArmed((prev) => {
      const next = !prev;
      if (next) {
        seenTriggerIdsRef.current = new Set(exchanges.map((e) => e.id));
        firedThisRoundRef.current = false;
        setRoundLockedFired(false);
        const activePatterns = (triggerTagId
          ? tags.filter((t) => t.id === triggerTagId && t.enabled)
          : tags.filter((t) => t.enabled)
        )
          .map((t) => t.pattern)
          .join(', ');
        if (!targetLockedRef.current || !lockedTargetRef.current) {
          setClickStatusNote({ kind: 'warn', text: 'Armed ON, but no button is locked yet! Pick or select a target button.' });
        } else if (isPostCrashTagPattern(activePatterns)) {
          setClickStatusNote({
            kind: 'warn',
            text: 'Warning: Post-Crash tag detected! Server closes round before sending this tag.',
          });
        } else {
          setClickStatusNote({ kind: 'ok', text: `Armed ON — listening for ${triggerTagId ? 'selected tag' : 'any enabled tag'}.` });
        }
      } else {
        setClickStatusNote(null);
      }
      return next;
    });
  };

  const handleSelectButtonOption = (selector: string) => {
    const opt = availableButtons.find((b) => b.selector === selector);
    if (!opt) return;
    try {
      const found = document.querySelector(opt.selector);
      const el = findInteractiveTarget(found);
      if (el) {
        const r = el.getBoundingClientRect();
        lockedElRef.current = el;
        const next: LockedTarget = {
          selector: opt.selector,
          label: opt.label,
          x: Math.round(r.left + r.width / 2),
          y: Math.round(r.top + r.height / 2),
          mode: 'element',
        };
        setLockedTarget(next);
        setPinPos({ x: next.x, y: next.y });
        setSelectorInput(next.selector);
        setTargetLocked(true);
        setClickStatusNote({ kind: 'ok', text: `Locked "${next.label}" (${next.x}, ${next.y})` });
      }
    } catch {
      setClickStatusNote({ kind: 'warn', text: 'Could not lock selected button.' });
    }
  };

  const handleApplySelector = () => {
    const raw = selectorInput.trim();
    if (!raw) return;
    try {
      const found = document.querySelector(raw);
      const el = findInteractiveTarget(found);
      if (!el) {
        setClickStatusNote({ kind: 'warn', text: 'Selector did not match any visible page element.' });
        return;
      }
      const r = el.getBoundingClientRect();
      lockedElRef.current = el;
      const next: LockedTarget = {
        selector: raw,
        label: getElementLabel(el),
        x: Math.round(r.left + r.width / 2),
        y: Math.round(r.top + r.height / 2),
        mode: 'element',
      };
      setLockedTarget(next);
      setPinPos({ x: next.x, y: next.y });
      setTargetLocked(true);
      setClickStatusNote({ kind: 'ok', text: `Locked "${next.label}" via selector.` });
    } catch {
      setClickStatusNote({ kind: 'warn', text: 'Invalid CSS selector syntax.' });
    }
  };

  const handleLockPinPoint = () => {
    const stack = document.elementsFromPoint(pinPos.x, pinPos.y);
    let underlying: HTMLElement | null = null;
    let hitIframe = false;
    for (const node of stack) {
      if (node.closest('[data-t4x-overlay="true"]')) continue;
      if (node.tagName === 'IFRAME') {
        hitIframe = true;
        break;
      }
      const interactive = findInteractiveTarget(node);
      if (interactive) {
        underlying = interactive;
        break;
      }
    }
    if (hitIframe) {
      setClickStatusNote({
        kind: 'warn',
        text: 'Pin is over a sandboxed iframe. Move it over a real page button or use Pick/Selector.',
      });
      return;
    }
    const nextTarget: LockedTarget = {
      selector: underlying ? buildCssSelector(underlying) : '',
      label: underlying ? getElementLabel(underlying) : `Pin (${Math.round(pinPos.x)}, ${Math.round(pinPos.y)})`,
      x: Math.round(pinPos.x),
      y: Math.round(pinPos.y),
      mode: underlying ? 'element' : 'point',
    };
    lockedElRef.current = underlying;
    setLockedTarget(nextTarget);
    setSelectorInput(nextTarget.selector);
    setTargetLocked(true);
    setPinPlacing(false);
    setClickStatusNote({ kind: 'ok', text: `Locked "${nextTarget.label}" at (${nextTarget.x}, ${nextTarget.y})` });
  };

  const nudgePin = (dx: number, dy: number) => {
    const nx = Math.min(Math.max(0, Math.round((pinPlacing ? pinPos.x : lockedTarget?.x ?? pinPos.x) + dx)), window.innerWidth);
    const ny = Math.min(Math.max(0, Math.round((pinPlacing ? pinPos.y : lockedTarget?.y ?? pinPos.y) + dy)), window.innerHeight);
    setPinPos({ x: nx, y: ny });
    if (!pinPlacing && lockedTarget) {
      setLockedTarget({ ...lockedTarget, x: nx, y: ny, mode: 'point' });
      lockedElRef.current = null;
    }
  };

  const handleSimulateMatchTest = () => {
    syncCompiledRules(tags);
    const chosenRule = triggerTagId
      ? tags.find((t) => t.id === triggerTagId && t.enabled)
      : tags.find((t) => t.enabled);
    if (!chosenRule) {
      setClickStatusNote({ kind: 'warn', text: 'Enable at least one Tag rule first.' });
      return;
    }
    if (!lockedTargetRef.current || !targetLockedRef.current) {
      setClickStatusNote({ kind: 'warn', text: 'Lock a target button first before running Match Test.' });
      pushMatchClickLog(chosenRule.label, 'NO_TARGET', 'Lock target to run Match Test');
      return;
    }

    // Build a valid synthetic payload for contains, exact, regex, json, KV, and JSONPath rules
    const p = chosenRule.pattern.trim();
    let syntheticText = `MATCH_TEST ${p}`;
    if (chosenRule.mode === 'regex') {
      syntheticText = p.replace(/\\b|\^|\$/g, '');
    } else if (chosenRule.mode === 'exact') {
      syntheticText = p;
    } else if (chosenRule.mode === 'json' || p.startsWith('{') || /^"[^"]+"\s*:/.test(p)) {
      if (p.startsWith('{') || p.startsWith('[')) {
        syntheticText = p;
      } else if (/^"[^"]+"\s*:/.test(p)) {
        syntheticText = `{${p}}`;
      } else if (p.startsWith('$.')) {
        const key = p.replace(/^\$\.+/, '').split('.')[0] || 'test';
        syntheticText = JSON.stringify({ [key]: 1 });
      } else {
        const kv = p.match(/^([a-zA-Z_][a-zA-Z0-9_.-]*)\s*(?:==|=)\s*(.+)$/);
        if (kv) {
          const valRaw = kv[2].trim().replace(/^["']|["']$/g, '');
          const parsedVal = valRaw === 'true' ? true : valRaw === 'false' ? false : Number.isFinite(Number(valRaw)) && valRaw !== '' ? Number(valRaw) : valRaw;
          syntheticText = JSON.stringify({ [kv[1]]: parsedVal });
        } else {
          syntheticText = p;
        }
      }
    }

    const ok = matchAndFire(syntheticText, true);
    if (!ok) {
      setClickStatusNote((prev) => prev || { kind: 'warn', text: `Rule "${chosenRule.label}" did not match synthetic test.` });
    }
  };

  const filteredCandidates = useMemo(() => {
    if (!scanResult) return [];
    return scanResult.candidates.filter((c) => {
      if (candidateFilter === 'verified') return c.verified;
      if (candidateFilter === 'once') return c.onceEveryRound;
      if (candidateFilter === 'precrash') return c.inPreCrash34Window;
      if (candidateFilter === 'files') return c.isFileLoad;
      return true;
    });
  }, [candidateFilter, scanResult]);

  // Persistent visual overlays: hover picker box, draggable pin, locked target ring
  const targetVisualOverlays = (
    <>
      {picking && hoverRect && (
        <div
          data-t4x-overlay="true"
          className={`pointer-events-none fixed z-[60] rounded-lg border-2 ${
            hoverRect.isIframe
              ? 'border-amber-400 bg-amber-500/15 shadow-[0_0_16px_rgba(245,158,11,0.65)]'
              : 'border-red-400 bg-red-500/15 shadow-[0_0_16px_rgba(239,68,68,0.75)]'
          }`}
          style={{
            left: `${hoverRect.left - 2}px`,
            top: `${hoverRect.top - 2}px`,
            width: `${Math.max(12, hoverRect.width + 4)}px`,
            height: `${Math.max(12, hoverRect.height + 4)}px`,
          }}
        >
          <span className={`absolute -top-5 left-0 whitespace-nowrap rounded px-1.5 py-0.5 font-mono text-[9px] font-bold text-white shadow ${hoverRect.isIframe ? 'bg-amber-600' : 'bg-red-600'}`}>
            ⊕ {hoverRect.label} ({hoverRect.x},{hoverRect.y})
          </span>
        </div>
      )}

      {picking && (
        <div
          data-t4x-overlay="true"
          className="fixed left-1/2 top-3 z-[60] flex -translate-x-1/2 items-center gap-2 rounded-full border border-red-400 bg-[#140407]/95 px-3 py-1.5 font-mono text-[10px] font-bold text-red-100 shadow-[0_0_24px_rgba(239,68,68,0.55)]"
        >
          <Crosshair className="h-3.5 w-3.5 animate-spin text-red-400" />
          <span>Tap any button to lock · Esc to cancel</span>
          <button
            type="button"
            onClick={() => setPicking(false)}
            className="rounded border border-red-400/50 bg-red-900/60 px-1.5 py-0.5 text-[9px] text-white"
          >
            Cancel
          </button>
        </div>
      )}

      {pinPlacing && (
        <div
          data-t4x-overlay="true"
          onPointerDown={(e) => {
            pinDragRef.current = {
              pointerId: e.pointerId,
              startX: e.clientX,
              startY: e.clientY,
              ox: pinPos.x,
              oy: pinPos.y,
            };
            e.currentTarget.setPointerCapture(e.pointerId);
          }}
          onPointerMove={(e) => {
            const st = pinDragRef.current;
            if (!st || st.pointerId !== e.pointerId) return;
            setPinPos({
              x: Math.round(Math.min(Math.max(12, st.ox + (e.clientX - st.startX)), window.innerWidth - 12)),
              y: Math.round(Math.min(Math.max(12, st.oy + (e.clientY - st.startY)), window.innerHeight - 12)),
            });
          }}
          onPointerUp={(e) => {
            if (pinDragRef.current?.pointerId === e.pointerId) {
              pinDragRef.current = null;
              if (e.currentTarget.hasPointerCapture(e.pointerId)) {
                e.currentTarget.releasePointerCapture(e.pointerId);
              }
            }
          }}
          style={{ left: `${pinPos.x}px`, top: `${pinPos.y}px` }}
          className="fixed z-[55] flex h-12 w-12 -translate-x-1/2 -translate-y-1/2 cursor-move touch-none items-center justify-center rounded-full border-2 border-red-400 bg-red-600/25 shadow-[0_0_20px_rgba(239,68,68,0.85)]"
        >
          <span className="pointer-events-none absolute -top-6 whitespace-nowrap rounded border border-red-300/60 bg-[#140407]/95 px-1.5 py-0.5 font-mono text-[8px] font-bold text-red-100 shadow">
            {pinPos.x},{pinPos.y}{pinHoverLabel ? ` · ${pinHoverLabel}` : ''}
          </span>
          <Crosshair className="h-5 w-5 text-white" />
          <button
            type="button"
            onPointerDown={(e) => e.stopPropagation()}
            onClick={(e) => {
              e.stopPropagation();
              handleLockPinPoint();
            }}
            className="absolute -bottom-6 whitespace-nowrap rounded border border-red-300 bg-red-600 px-1.5 py-0.5 font-mono text-[9px] font-bold text-white shadow"
          >
            LOCK HERE
          </button>
        </div>
      )}

      {!pinPlacing && targetLocked && lockedTarget && (
        <div
          data-t4x-overlay="true"
          style={{ left: `${lockedTarget.x}px`, top: `${lockedTarget.y}px` }}
          className={`pointer-events-none fixed z-[39] flex h-9 w-9 -translate-x-1/2 -translate-y-1/2 items-center justify-center rounded-full border-2 transition-all duration-150 ${
            clickFlash
              ? 'scale-150 border-emerald-300 bg-emerald-500/40 shadow-[0_0_26px_rgba(16,185,129,1)]'
              : armed
                ? 'border-red-400 bg-red-500/20 shadow-[0_0_16px_rgba(239,68,68,0.8)]'
                : 'border-red-400/55 bg-red-500/10'
          }`}
        >
          <span className={`h-1.5 w-1.5 rounded-full ${clickFlash ? 'bg-emerald-100' : 'bg-red-400'}`} />
        </div>
      )}
    </>
  );

  if (!open) {
    return (
      <>
        {targetVisualOverlays}
        <button
          type="button"
          data-t4x-overlay="true"
          aria-label="Open T4xSuite Tag Overlay"
          title="Tag Overlay (drag to move, tap to open)"
          onPointerDown={(e) => beginDrag('badge', e)}
          onPointerMove={moveDrag}
          onPointerUp={endDrag}
          onPointerCancel={endDrag}
          style={
            badgePos
              ? { left: `${badgePos.x}px`, top: `${badgePos.y}px`, right: 'auto', bottom: 'auto' }
              : undefined
          }
          className="t4x-crimson-badge fixed bottom-[76px] right-4 z-40 flex h-14 w-14 touch-none select-none items-center justify-center rounded-full text-red-100 transition-transform active:scale-95"
        >
          <img src="/assets/ic_t4xsuite.svg" alt="" className="pointer-events-none h-7 w-7 object-contain drop-shadow-[0_0_8px_rgba(239,68,68,0.8)]" />
          <span className="pointer-events-none absolute -right-0.5 -top-0.5 flex h-5 min-w-[20px] items-center justify-center rounded-full border border-red-200/70 bg-red-600 px-1 font-mono text-[10px] font-bold text-white shadow-[0_0_10px_rgba(239,68,68,0.85)]">
            {matchData.taggedExchangeCount}
          </span>
          {armed && targetLocked && (
            <span className="pointer-events-none absolute -bottom-0.5 -left-0.5 h-3.5 w-3.5 rounded-full border border-emerald-100 bg-emerald-500 shadow-[0_0_10px_rgba(16,185,129,0.95)]" />
          )}
        </button>
      </>
    );
  }

  const badRegex = isInvalidRegex(newPattern, newMode);

  return (
    <>
      {targetVisualOverlays}
      <aside
        data-t4x-overlay="true"
        aria-label="T4xSuite Tag Overlay"
        style={
          panelPos
            ? { left: `${panelPos.x}px`, top: `${panelPos.y}px`, right: 'auto', bottom: 'auto' }
            : undefined
        }
        className="t4x-crimson-panel fixed bottom-[76px] right-3 z-40 flex max-h-[min(560px,calc(100vh-110px))] w-[min(372px,calc(100vw-24px))] flex-col overflow-hidden rounded-2xl text-red-50 backdrop-blur-xl"
      >
      {/* Draggable Crimson Header (video overlay layout) */}
      <div
        onPointerDown={(e) => beginDrag('panel', e)}
        onPointerMove={moveDrag}
        onPointerUp={endDrag}
        onPointerCancel={endDrag}
        className="flex shrink-0 cursor-move touch-none select-none items-center justify-between gap-2 border-b border-red-500/40 bg-red-950/35 px-3 py-2"
      >
        <div className="flex min-w-0 items-center gap-2">
          <div className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full border border-red-500/80 bg-black/70 shadow-[0_0_10px_rgba(239,68,68,0.5)]">
            <img src="/assets/ic_t4xsuite.svg" alt="" className="h-3.5 w-3.5 object-contain" />
          </div>
          <div className="min-w-0">
            <div className="flex items-center gap-1.5">
              <span className="truncate font-mono text-[11px] font-bold tracking-[0.14em] text-red-200">
                TAG OVERLAY
              </span>
              <GripHorizontal className="h-3 w-3 shrink-0 text-red-400/70" />
            </div>
            <div className="flex items-center gap-1.5 font-mono text-[9px] tracking-[0.16em] text-red-400">
              <span className="inline-block h-1.5 w-1.5 rounded-full bg-red-500 shadow-[0_0_6px_#ef4444]" />
              LOCAL WORKBENCH
            </div>
          </div>
        </div>
        <button
          type="button"
          data-nodrag="true"
          onClick={() => setOpen(false)}
          className="shrink-0 rounded-md border border-red-400/55 bg-red-950/70 px-2.5 py-1 font-mono text-[10px] font-bold tracking-[0.12em] text-red-100 transition hover:bg-red-800/70"
        >
          HIDE
        </button>
      </div>

      {/* Live Performance Status Badge */}
      <div
        role="status"
        aria-live="polite"
        data-testid="tag-overlay-perf-badge"
        className="flex shrink-0 items-center justify-between gap-2 border-b border-red-500/30 bg-[#120407]/95 px-2.5 py-1.5 font-mono text-[9px]"
      >
        <div className="flex min-w-0 items-center gap-1.5">
          <span
            className={`inline-block h-1.5 w-1.5 shrink-0 rounded-full ${
              workerStatus.state === 'busy'
                ? 'animate-ping bg-amber-400 shadow-[0_0_8px_rgba(251,191,36,0.9)]'
                : workerStatus.state === 'active'
                  ? 'animate-pulse bg-emerald-400 shadow-[0_0_8px_rgba(52,211,153,0.9)]'
                  : workerStatus.state === 'fallback'
                    ? 'bg-amber-500 shadow-[0_0_6px_rgba(245,158,11,0.7)]'
                    : 'bg-red-500'
            }`}
          />
          <span
            className={`truncate font-bold uppercase tracking-[0.12em] ${
              workerStatus.state === 'active'
                ? 'text-emerald-300'
                : workerStatus.state === 'busy'
                  ? 'text-amber-200'
                  : workerStatus.state === 'fallback'
                    ? 'text-amber-300'
                    : 'text-red-300'
            }`}
          >
            WORKER:{' '}
            {workerStatus.state === 'active'
              ? 'LIVE'
              : workerStatus.state === 'busy'
                ? 'BUSY'
                : workerStatus.state === 'fallback'
                  ? 'FALLBACK'
                  : 'OFFLINE'}
          </span>
          {workerStatus.lastLatencyMs !== null && (
            <span className="shrink-0 text-red-300/70">
              ({workerStatus.lastLatencyMs.toFixed(2)}ms)
            </span>
          )}
        </div>
        <div
          className="flex shrink-0 items-center gap-1 rounded border border-red-500/35 bg-black/65 px-1.5 py-0.5 font-bold"
          title={
            lastLatencyMs !== null
              ? `Match: ${lastMatchMs?.toFixed(2) ?? '--'}ms · Click: ${lastClickMs?.toFixed(2) ?? '--'}ms`
              : 'Waiting for first match + click'
          }
        >
          <Zap className="h-2.5 w-2.5 text-red-400" />
          <span className="text-red-400/80">Δt</span>
          <span
            className={
              lastLatencyMs === null
                ? 'text-red-200/75'
                : lastLatencyMs < 5
                  ? 'text-emerald-300'
                  : lastLatencyMs < 25
                    ? 'text-amber-300'
                    : 'text-rose-300'
            }
          >
            {lastLatencyMs !== null ? `${lastLatencyMs.toFixed(2)} ms` : '-- ms'}
          </span>
        </div>
      </div>

      {/* Status Strip */}
      <div className="grid shrink-0 grid-cols-3 divide-x divide-red-500/25 border-b border-red-500/30 bg-black/55 font-mono text-[10px]">
        <div className="px-2 py-1.5 text-center">
          <div className="font-bold text-red-100">{exchanges.length}</div>
          <div className="text-[8px] tracking-[0.18em] text-red-400/80">FILES</div>
        </div>
        <div className="px-2 py-1.5 text-center">
          <div className="font-bold text-red-100">{tags.filter((t) => t.enabled).length}</div>
          <div className="text-[8px] tracking-[0.18em] text-red-400/80">TAGS</div>
        </div>
        <div className="px-2 py-1.5 text-center">
          <div className="font-bold text-red-300">{matchData.taggedExchangeCount}</div>
          <div className="text-[8px] tracking-[0.18em] text-red-400/80">MATCHED</div>
        </div>
      </div>

      {/* Overlay Sub-tabs */}
      <div className="grid shrink-0 grid-cols-4 gap-1 border-b border-red-500/30 bg-black/45 p-1.5">
        {(
          [
            { id: 'tags', label: 'Tags', icon: Tag },
            { id: 'files', label: 'Files', icon: Folder },
            { id: 'auto', label: 'Auto', icon: Crosshair },
            { id: 'analyzer', label: 'Scan', icon: FileSearch },
          ] as const
        ).map(({ id, label, icon: Icon }) => {
          const active = activeTab === id;
          return (
            <button
              key={id}
              type="button"
              onClick={() => setActiveTab(id)}
              className={`flex items-center justify-center gap-1 rounded-lg border py-1.5 font-mono text-[10px] font-bold uppercase tracking-wider transition ${
                active
                  ? 'border-red-400/85 bg-red-600/30 text-white shadow-[0_0_12px_rgba(239,68,68,0.35)]'
                  : 'border-red-500/20 bg-black/40 text-red-300/75 hover:border-red-500/45 hover:text-red-100'
              }`}
            >
              <Icon className="h-3.5 w-3.5" />
              {label}
            </button>
          );
        })}
      </div>

      {/* Body */}
      <div className="t4x-crimson-scroll min-h-0 flex-1 overflow-auto p-2.5">
        {activeTab === 'tags' && (
          <div className="space-y-2.5">
            {/* Add Tag Form */}
            <div className="space-y-2 rounded-xl border border-red-500/35 bg-black/55 p-2.5">
              <div className="font-mono text-[9px] font-bold tracking-[0.2em] text-red-400">
                NEW TAG RULE
              </div>
              <div className="grid grid-cols-[1fr_1.3fr] gap-1.5">
                <input
                  type="text"
                  value={newLabel}
                  onChange={(e) => setNewLabel(e.target.value)}
                  placeholder="Label (e.g. Login)"
                  className="rounded-lg border border-red-500/35 bg-[#120407] px-2 py-1.5 font-mono text-[11px] text-red-50 placeholder-red-400/45 focus:border-red-400 focus:outline-none"
                />
                <input
                  type="text"
                  value={newPattern}
                  onChange={(e) => setNewPattern(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') handleAddTag();
                  }}
                  placeholder="Match text / regex"
                  className={`rounded-lg border bg-[#120407] px-2 py-1.5 font-mono text-[11px] text-red-50 placeholder-red-400/45 focus:outline-none ${
                    badRegex ? 'border-amber-400' : 'border-red-500/35 focus:border-red-400'
                  }`}
                />
              </div>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-1.5">
                  <select
                    value={newMode}
                    onChange={(e) => setNewMode(e.target.value as MatchMode)}
                    className="rounded border border-red-500/35 bg-[#120407] px-1.5 py-1 font-mono text-[10px] text-red-200 focus:outline-none"
                  >
                    <option value="contains">Contains</option>
                    <option value="exact">Exact</option>
                    <option value="json">JSON / KV</option>
                    <option value="regex">Regex</option>
                  </select>
                  <label className="flex cursor-pointer items-center gap-1 font-mono text-[10px] text-red-300/80">
                    <input
                      type="checkbox"
                      checked={newCaseSensitive}
                      onChange={(e) => setNewCaseSensitive(e.target.checked)}
                      className="accent-red-500"
                    />
                    Aa
                  </label>
                  <label className="flex cursor-pointer items-center gap-1 font-mono text-[9px] text-red-200/90" title="Auto-arm clicker when adding a tag">
                    <input
                      type="checkbox"
                      checked={autoArmOnAdd}
                      onChange={(e) => setAutoArmOnAdd(e.target.checked)}
                      className="accent-red-500"
                    />
                    Auto-Arm
                  </label>
                </div>
                <button
                  type="button"
                  onClick={handleAddTag}
                  disabled={!newPattern.trim() || badRegex}
                  className="t4x-crimson-btn flex items-center gap-1 rounded-lg px-2.5 py-1 font-mono text-[10px] font-bold uppercase tracking-wider disabled:opacity-40"
                >
                  <Plus className="h-3 w-3" />
                  {autoArmOnAdd ? 'Add & Arm' : 'Add Tag'}
                </button>
              </div>
              <div className="font-mono text-[8px] text-red-300/60">
                Supports comma-separated multi-tags, JSON &#123;&quot;k&quot;:&quot;v&quot;&#125;, KV k=v, JSONPath $.k
              </div>
              {badRegex && (
                <div className="font-mono text-[10px] text-amber-300">Invalid regular expression.</div>
              )}
            </div>

            {/* Instant Match-Click Bar inside Tags tab */}
            <div className="space-y-1.5 rounded-xl border border-red-500/40 bg-black/60 p-2">
              <div className="flex items-center justify-between gap-1.5">
                <button
                  type="button"
                  onClick={handleToggleArmed}
                  className={`flex items-center gap-1 rounded-md border px-2 py-0.5 font-mono text-[9px] font-bold uppercase tracking-wider transition ${
                    armed
                      ? 'border-emerald-300/80 bg-emerald-600/35 text-emerald-100 shadow-[0_0_10px_rgba(16,185,129,0.45)]'
                      : 'border-red-500/35 bg-red-950/50 text-red-200 hover:border-red-400'
                  }`}
                >
                  <Zap className="h-3 w-3" />
                  {armed ? 'ARMED ON' : 'PAUSED'}
                </button>

                <button
                  type="button"
                  onClick={() => {
                    if (targetLocked && lockedTarget) {
                      setActiveTab('auto');
                    } else {
                      setPinPlacing(false);
                      setPicking(true);
                      setOpen(false);
                    }
                  }}
                  className={`flex min-w-0 flex-1 items-center justify-center gap-1 truncate rounded-md border px-1.5 py-0.5 font-mono text-[9px] font-bold ${
                    targetLocked && lockedTarget
                      ? 'border-emerald-400/45 bg-emerald-950/35 text-emerald-200'
                      : 'border-amber-400/50 bg-amber-950/35 text-amber-200'
                  }`}
                >
                  <Crosshair className="h-3 w-3 shrink-0" />
                  <span className="truncate">
                    {targetLocked && lockedTarget ? lockedTarget.label : 'Pick Target'}
                  </span>
                </button>

                <button
                  type="button"
                  onClick={() => {
                    setRoundOnce((v) => {
                      const next = !v;
                      if (!next) {
                        firedThisRoundRef.current = false;
                        setRoundLockedFired(false);
                      }
                      return next;
                    });
                  }}
                  className={`shrink-0 rounded-md border px-1.5 py-0.5 font-mono text-[9px] font-bold ${
                    roundOnce
                      ? 'border-red-400 bg-red-600/35 text-white'
                      : 'border-red-500/25 bg-black/45 text-red-300/80'
                  }`}
                  title="Click once per round (1×/R) or unlimited (∞/R)"
                >
                  {roundOnce ? '1×/R' : '∞/R'}
                </button>
              </div>

              <div className="grid grid-cols-[1fr_1fr_auto] gap-1">
                <button
                  type="button"
                  onClick={handleMatchNow}
                  className="flex items-center justify-center gap-1 rounded-md border border-red-400/55 bg-red-900/40 py-1 font-mono text-[9px] font-bold uppercase text-red-100 hover:bg-red-800/50"
                  title="Match current traffic immediately and click if matched"
                >
                  <Search className="h-3 w-3" />
                  Match Now
                </button>
                <button
                  type="button"
                  onClick={handleSimulateMatchTest}
                  className="flex items-center justify-center gap-1 rounded-md border border-emerald-400/50 bg-emerald-950/40 py-1 font-mono text-[9px] font-bold uppercase text-emerald-100 hover:bg-emerald-900/50"
                  title="Test full Match + Click pipeline"
                >
                  <Play className="h-3 w-3" />
                  Match Test
                </button>
                <label className="flex items-center gap-1 rounded-md border border-red-500/30 bg-[#120407] px-1.5 py-0.5 font-mono text-[8px] text-red-300/80">
                  CD
                  <input
                    type="number"
                    min={0}
                    max={10000}
                    step={50}
                    value={cooldownMs}
                    onChange={(e) => setCooldownMs(Math.max(0, Math.min(10000, Number(e.target.value) || 0)))}
                    className="w-10 bg-transparent text-right text-[9px] text-red-100 focus:outline-none"
                  />
                </label>
              </div>

              <div className="grid grid-cols-4 gap-1 rounded-md border border-red-500/20 bg-black/50 p-1 text-center font-mono text-[8px]">
                <div>
                  <span className="text-red-400/80">MATCH </span>
                  <span className="font-bold text-emerald-300">{lastMatchMs !== null ? `${lastMatchMs.toFixed(1)}` : '--'}</span>
                </div>
                <div>
                  <span className="text-red-400/80">CLK </span>
                  <span className="font-bold text-emerald-300">{lastClickMs !== null ? `${lastClickMs.toFixed(1)}` : '--'}</span>
                </div>
                <div>
                  <span className="text-red-400/80">TOT </span>
                  <span className="font-bold text-white">{lastLatencyMs !== null ? `${lastLatencyMs.toFixed(1)}` : '--'}</span>
                </div>
                <div>
                  <span className="text-red-400/80">HIT </span>
                  <span className="font-bold text-red-100">{clickHits}</span>
                </div>
              </div>

              {roundLockedFired && (
                <button
                  type="button"
                  onClick={handleResetRoundLock}
                  className="flex w-full items-center justify-center gap-1 rounded border border-amber-400/55 bg-amber-950/40 py-0.5 font-mono text-[9px] font-bold uppercase text-amber-100"
                >
                  <RotateCcw className="h-2.5 w-2.5" />
                  Unlock 1×/R Lock
                </button>
              )}

              {clickStatusNote && (
                <div
                  className={`flex items-start gap-1 rounded border px-1.5 py-1 font-mono text-[9px] ${
                    clickStatusNote.kind === 'ok'
                      ? 'border-emerald-400/40 bg-emerald-950/35 text-emerald-200'
                      : 'border-amber-400/40 bg-amber-950/35 text-amber-200'
                  }`}
                >
                  <span>{clickStatusNote.text}</span>
                </div>
              )}

              {matchClickLog.length > 0 && (
                <div className="max-h-24 space-y-0.5 overflow-y-auto rounded border border-red-500/20 bg-black/45 p-1 font-mono text-[8px]">
                  {matchClickLog.map((entry) => (
                    <div key={entry.id} className="flex items-center justify-between gap-1">
                      <span className="shrink-0 text-red-400/70">{entry.time}</span>
                      <span className="truncate font-bold text-red-100">{entry.tag}</span>
                      <span
                        className={`shrink-0 rounded px-1 ${
                          entry.status === 'CLICKED'
                            ? 'bg-emerald-700/40 text-emerald-200'
                            : entry.status === 'NO_TARGET' || entry.status === 'CD' || entry.status === '1x/R'
                              ? 'bg-amber-700/35 text-amber-200'
                              : 'bg-red-950 text-red-300'
                        }`}
                      >
                        {entry.status}
                        {entry.latencyMs !== null ? ` ${entry.latencyMs.toFixed(1)}ms` : ''}
                      </span>
                    </div>
                  ))}
                </div>
              )}
            </div>

            {/* Auto-suggested tags */}
            {suggestions.length > 0 && (
              <div className="space-y-1">
                <div className="font-mono text-[9px] tracking-[0.18em] text-red-400/80">
                  SUGGESTED FROM TRAFFIC
                </div>
                <div className="flex flex-wrap gap-1">
                  {suggestions.map((term) => (
                    <button
                      key={term}
                      type="button"
                      onClick={() => {
                        setNewLabel(term.toUpperCase().slice(0, 12));
                        setNewPattern(term);
                      }}
                      className="t4x-crimson-chip rounded px-2 py-0.5 font-mono text-[10px] transition hover:bg-red-600/30"
                    >
                      + {term}
                    </button>
                  ))}
                </div>
              </div>
            )}

            {/* Tag Rules List */}
            <div className="space-y-1.5">
              {tags.length === 0 ? (
                <div className="rounded-xl border border-red-500/20 bg-black/40 p-4 text-center font-mono text-[11px] text-red-300/70">
                  No tags configured yet.
                </div>
              ) : (
                tags.map((tag) => {
                  const count = matchData.tagCountMap.get(tag.id) || 0;
                  return (
                    <div
                      key={tag.id}
                      className={`flex items-center justify-between gap-2 rounded-xl border px-2.5 py-2 transition ${
                        tag.enabled
                          ? 'border-red-500/40 bg-red-950/25'
                          : 'border-red-500/15 bg-black/35 opacity-60'
                      }`}
                    >
                      <button
                        type="button"
                        onClick={() =>
                          setTags((prev) =>
                            prev.map((item) => (item.id === tag.id ? { ...item, enabled: !item.enabled } : item)),
                          )
                        }
                        className="flex min-w-0 flex-1 items-center gap-2 text-left"
                      >
                        <span
                          className={`h-2.5 w-2.5 shrink-0 rounded-full ${
                            tag.enabled
                              ? 'bg-red-500 shadow-[0_0_8px_rgba(239,68,68,0.85)]'
                              : 'bg-red-950 ring-1 ring-red-500/40'
                          }`}
                        />
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5">
                            <span className="truncate font-mono text-[11px] font-bold text-red-100">
                              {tag.label}
                            </span>
                            <span className="rounded bg-red-950/80 px-1 py-0.2 font-mono text-[8px] uppercase text-red-300">
                              {tag.mode}
                            </span>
                          </div>
                          <div className="truncate font-mono text-[10px] text-red-300/70">{tag.pattern}</div>
                        </div>
                      </button>
                      <div className="flex shrink-0 items-center gap-1">
                        <button
                          type="button"
                          onClick={() => {
                            setActiveTagId(tag.id);
                            setFileFilter('all');
                            setActiveTab('files');
                          }}
                          className="rounded border border-red-500/40 bg-black/50 px-1.5 py-0.5 font-mono text-[10px] font-bold text-red-200 hover:bg-red-700/40"
                          title="Open matching files"
                        >
                          {count}
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setTags((prev) => prev.filter((item) => item.id !== tag.id));
                            if (activeTagId === tag.id) setActiveTagId(null);
                          }}
                          className="rounded p-1 text-red-400/70 hover:bg-red-500/20 hover:text-red-200"
                          title="Delete tag"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    </div>
                  );
                })
              )}
            </div>

            {/* TriggerTap v5.0 Local Analytics Engine */}
            <div className="space-y-2 rounded-xl border border-red-500/35 bg-[#120407] p-2.5">
              <div className="flex items-center justify-between gap-2">
                <span className="font-mono text-[10px] font-bold tracking-[0.14em] text-red-200 uppercase">
                  TriggerTap v5.0 Engine
                </span>
                <span className="rounded border border-red-500/30 bg-red-950/60 px-1.5 py-0.5 font-mono text-[9px] text-red-300">
                  {v5Panel ? 'OPEN' : 'MIN'}
                </span>
              </div>

              <div className="grid grid-cols-6 gap-1">
                {(
                  [
                    { id: 'find', label: 'Find' },
                    { id: 'seq', label: 'Seq' },
                    { id: 'deep', label: 'Deep' },
                    { id: 'dist', label: 'Dist' },
                    { id: 'hist', label: 'Hist' },
                    { id: 'ucmie', label: 'UCMIE' },
                  ] as const
                ).map((item) => {
                  const active = v5Panel === item.id;
                  return (
                    <button
                      key={item.id}
                      type="button"
                      onClick={() => setV5Panel((prev) => (prev === item.id ? null : item.id))}
                      className={`rounded-lg border px-0.5 py-1 font-mono text-[9px] font-bold transition ${
                        active
                          ? 'border-red-400 bg-red-600/80 text-white'
                          : 'border-red-500/25 bg-black/45 text-red-300/80 hover:border-red-400/50 hover:text-red-100'
                      }`}
                    >
                      {item.label}
                    </button>
                  );
                })}
              </div>

              {v5Panel === 'find' && (
                <div className="space-y-2">
                  <div className="flex flex-wrap items-center justify-between gap-1">
                    <div className="flex gap-1">
                      {(
                        [
                          { id: 'all', label: `All ${liveDiscoveredTags.length}` },
                          { id: 'once', label: '1×/R' },
                          { id: 'json', label: 'JSON' },
                          { id: 'wsapi', label: 'WS/API' },
                        ] as const
                      ).map((f) => (
                        <button
                          key={f.id}
                          type="button"
                          onClick={() => setFindFilter(f.id)}
                          className={`rounded border px-1.5 py-0.5 font-mono text-[9px] ${
                            findFilter === f.id
                              ? 'border-red-400 bg-red-700/70 text-white'
                              : 'border-red-500/25 bg-black/40 text-red-300/75'
                          }`}
                        >
                          {f.label}
                        </button>
                      ))}
                    </div>
                  </div>
                  {filteredLiveTags.length === 0 ? (
                    <div className="rounded-lg border border-red-500/15 bg-black/35 p-2.5 text-center font-mono text-[10px] text-red-300/65">
                      No discovered tags yet. Capture traffic or load a file in Files tab.
                    </div>
                  ) : (
                    <div className="max-h-60 space-y-1 overflow-y-auto pr-0.5">
                      {filteredLiveTags.map((item) => (
                        <div
                          key={`${item.cat}-${item.tag}`}
                          className={`rounded-lg border px-2 py-1.5 ${
                            item.oncePerRound && !item.isPostCrash
                              ? 'border-emerald-500/40 bg-emerald-950/15'
                              : 'border-red-500/25 bg-black/40'
                          }`}
                        >
                          <div className="flex items-center justify-between gap-1.5">
                            <div className="min-w-0 flex-1">
                              <div className="flex items-center gap-1">
                                <span className="shrink-0 rounded bg-red-950 px-1 py-0.2 font-mono text-[8px] font-bold text-red-200">
                                  {item.cat}
                                </span>
                                {item.oncePerRound && (
                                  <span className="shrink-0 rounded bg-emerald-900/60 px-1 font-mono text-[8px] text-emerald-200">
                                    1×/R
                                  </span>
                                )}
                                {item.isPostCrash && (
                                  <span className="shrink-0 rounded bg-amber-900/60 px-1 font-mono text-[8px] text-amber-200">
                                    POST
                                  </span>
                                )}
                              </div>
                              <div className="mt-0.5 truncate font-mono text-[10px] font-bold text-red-100">
                                {item.tag}
                              </div>
                              <div className="font-mono text-[8px] text-red-300/70">
                                {item.hits} hit · {item.roundsHit}/{item.totalRounds}R · score {item.score}
                                {item.lastDeltaMs !== null ? ` · -${item.lastDeltaMs}ms` : ''}
                              </div>
                            </div>
                            <div className="flex shrink-0 flex-col gap-1">
                              <button
                                type="button"
                                onClick={() => applyPatternRule(item.tag, item.mode, true)}
                                className="rounded border border-red-400/50 bg-red-700/70 px-1.5 py-0.5 font-mono text-[8px] font-bold text-white"
                              >
                                Use+Arm
                              </button>
                              <div className="flex gap-1">
                                <button
                                  type="button"
                                  onClick={() => applyPatternRule(item.tag, item.mode, false)}
                                  className="flex-1 rounded border border-red-500/35 bg-black/50 px-1 py-0.5 font-mono text-[8px] text-red-200"
                                >
                                  +Add
                                </button>
                                <button
                                  type="button"
                                  onClick={() => copySafe(`find-${item.tag}`, item.tag)}
                                  className="rounded border border-red-500/35 bg-black/50 px-1 py-0.5 font-mono text-[8px] text-red-200"
                                >
                                  {copiedId === `find-${item.tag}` ? 'OK' : 'Cp'}
                                </button>
                              </div>
                            </div>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {v5Panel === 'seq' && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-1">
                    <span className="font-mono text-[9px] uppercase text-red-300/70">Lookback</span>
                    <div className="flex gap-1">
                      {([500, 1500, 3500, 10000] as const).map((ms) => (
                        <button
                          key={ms}
                          type="button"
                          onClick={() => setSeqLookbackMs(ms)}
                          className={`rounded border px-1.5 py-0.5 font-mono text-[9px] ${
                            seqLookbackMs === ms
                              ? 'border-red-400 bg-red-700/70 text-white'
                              : 'border-red-500/25 bg-black/40 text-red-300/75'
                          }`}
                        >
                          {ms >= 1000 ? `${ms / 1000}s` : `${ms}ms`}
                        </button>
                      ))}
                    </div>
                  </div>

                  <div className="flex flex-wrap gap-1">
                    {NET_CAT_LIST.map((cat) => {
                      const on = seqCatFilter[cat.id];
                      const cnt = seqReport.categoryCounts[cat.id] || 0;
                      return (
                        <button
                          key={cat.id}
                          type="button"
                          onClick={() => toggleSeqCat(cat.id)}
                          className={`rounded border px-1.5 py-0.5 font-mono text-[9px] transition ${
                            on
                              ? 'border-red-500/50 bg-red-950/60 text-red-100'
                              : 'border-red-500/15 bg-black/40 text-red-400/45'
                          }`}
                        >
                          {cat.label} {cnt}
                        </button>
                      );
                    })}
                  </div>

                  {seqReport.topAssets.length > 0 && (
                    <div className="space-y-1">
                      <div className="font-mono text-[9px] uppercase tracking-wider text-red-300/70">
                        Repeating Pre-Crash Assets
                      </div>
                      {seqReport.topAssets
                        .filter((a) => seqCatFilter[a.netCat])
                        .slice(0, 5)
                        .map((asset) => (
                          <div
                            key={asset.key}
                            className="flex items-center justify-between gap-1.5 rounded-lg border border-red-500/20 bg-black/40 px-2 py-1"
                          >
                            <div className="min-w-0 flex-1">
                              <div className="flex items-center gap-1 font-mono text-[10px] text-red-100">
                                <span className="rounded bg-red-950 px-1 text-[8px] text-red-300">
                                  {asset.netCat}
                                </span>
                                <span className="truncate">{asset.fileName}</span>
                              </div>
                              <div className="font-mono text-[9px] text-red-300/65">
                                {asset.hitPct}% ({asset.crashHits}/{asset.totalCrashes}) · -{asset.avgDeltaMs}ms · ±{asset.jitterMs}ms
                              </div>
                            </div>
                            <button
                              type="button"
                              onClick={() => applyPatternRule(asset.candidateTag, 'contains', true)}
                              className="shrink-0 rounded border border-red-500/45 bg-red-900/40 px-1.5 py-0.5 font-mono text-[9px] font-bold text-red-100 hover:bg-red-700/60"
                            >
                              +Use
                            </button>
                          </div>
                        ))}
                    </div>
                  )}

                  {seqReport.chains.length > 0 && (
                    <div className="space-y-1">
                      <div className="font-mono text-[9px] uppercase tracking-wider text-red-300/70">
                        Category Chains
                      </div>
                      {seqReport.chains.map((ch) => (
                        <div
                          key={ch.chain}
                          className="flex items-center justify-between rounded border border-red-500/20 bg-black/35 px-2 py-1 font-mono text-[9px] text-red-200"
                        >
                          <span className="truncate">{ch.chain}</span>
                          <span className="shrink-0 text-red-300/70">
                            x{ch.count} · -{ch.avgEndDeltaMs}ms
                          </span>
                        </div>
                      ))}
                    </div>
                  )}

                  {seqReport.sequences.length === 0 ? (
                    <div className="rounded-lg border border-red-500/15 bg-black/35 p-2.5 text-center font-mono text-[10px] text-red-300/65">
                      No crash sequence yet. Capture traffic or load a file in Files tab.
                    </div>
                  ) : (
                    <div className="max-h-44 space-y-1.5 overflow-y-auto pr-0.5">
                      {seqReport.sequences.slice(0, 3).map((seq) => {
                        const visibleItems = seq.items.filter((it) => seqCatFilter[it.netCat]).slice(-8);
                        return (
                          <div key={seq.id} className="rounded-lg border border-red-500/25 bg-black/45 p-1.5">
                            <div className="mb-1 flex items-center justify-between font-mono text-[9px] text-red-200">
                              <span>CRASH {seq.crashMult > 0 ? `${seq.crashMult.toFixed(2)}x` : ''}</span>
                              <span className="text-red-300/65">{seq.crashTime}</span>
                            </div>
                            <div className="space-y-0.5">
                              {visibleItems.map((it, idx) => (
                                <div
                                  key={`${seq.id}-${idx}`}
                                  className="flex items-center justify-between gap-1 font-mono text-[9px] text-red-100/90"
                                >
                                  <div className="flex min-w-0 flex-1 items-center gap-1">
                                    <span className="text-red-400/70">#{idx + 1}</span>
                                    <span className="rounded bg-red-950/90 px-1 text-[8px] text-red-300">
                                      {it.netCat}
                                    </span>
                                    <span className="truncate">{it.fileName}</span>
                                  </div>
                                  <div className="flex shrink-0 items-center gap-1">
                                    <span className="text-red-300/70">-{it.deltaBeforeCrashMs}ms</span>
                                    <button
                                      type="button"
                                      onClick={() => applyPatternRule(it.tagHint || it.cleanPath, 'contains', true)}
                                      className="rounded border border-red-500/35 px-1 text-[8px] text-red-200 hover:bg-red-700/50"
                                    >
                                      +Use
                                    </button>
                                  </div>
                                </div>
                              ))}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  )}
                </div>
              )}

              {v5Panel === 'deep' && (
                <div className="space-y-2">
                  <div className="flex flex-wrap gap-1 font-mono text-[9px] text-red-300/75">
                    {NET_CAT_LIST.map((cat) => (
                      <span key={cat.id} className="rounded border border-red-500/20 bg-black/40 px-1.5 py-0.5">
                        {cat.label}:{seqReport.categoryCounts[cat.id] || 0}
                      </span>
                    ))}
                  </div>
                  {deepCandidates.length === 0 ? (
                    <div className="rounded-lg border border-red-500/15 bg-black/35 p-2.5 text-center font-mono text-[10px] text-red-300/65">
                      No multi-source tag candidates yet.
                    </div>
                  ) : (
                    <div className="max-h-56 space-y-1 overflow-y-auto pr-0.5">
                      {deepCandidates.map((cand) => (
                        <div
                          key={cand.tag}
                          className="flex items-center justify-between gap-1.5 rounded-lg border border-red-500/25 bg-black/40 px-2 py-1.5"
                        >
                          <div className="min-w-0 flex-1">
                            <div className="truncate font-mono text-[10px] font-bold text-red-100">
                              {cand.tag}
                            </div>
                            <div className="font-mono text-[9px] text-red-300/70">
                              [{cand.sources.join(',')}] · score {cand.score}
                              {cand.hitPct > 0 ? ` · ${cand.hitPct}%` : ''}
                              {cand.avgDeltaMs !== null ? ` · -${cand.avgDeltaMs}ms` : ''}
                            </div>
                          </div>
                          <div className="flex shrink-0 gap-1">
                            <button
                              type="button"
                              onClick={() => applyPatternRule(cand.tag, 'contains', true)}
                              className="rounded border border-red-400/50 bg-red-700/60 px-1.5 py-0.5 font-mono text-[9px] font-bold text-white"
                            >
                              Use
                            </button>
                            <button
                              type="button"
                              onClick={() => applyPatternRule(cand.tag, 'contains', false)}
                              className="rounded border border-red-500/35 bg-black/50 px-1.5 py-0.5 font-mono text-[9px] text-red-200"
                            >
                              +Add
                            </button>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {v5Panel === 'dist' && (
                <div className="space-y-2">
                  <div className="grid grid-cols-4 gap-1 text-center font-mono">
                    <div className="rounded border border-red-500/25 bg-black/40 p-1.5">
                      <div className="text-[11px] font-bold text-red-100">{distStats.total}</div>
                      <div className="text-[8px] text-red-300/65">TOTAL</div>
                    </div>
                    <div className="rounded border border-red-500/25 bg-black/40 p-1.5">
                      <div className="text-[11px] font-bold text-red-100">{distStats.avg}x</div>
                      <div className="text-[8px] text-red-300/65">AVG</div>
                    </div>
                    <div className="rounded border border-red-500/25 bg-black/40 p-1.5">
                      <div className="text-[11px] font-bold text-red-100">{distStats.median}x</div>
                      <div className="text-[8px] text-red-300/65">MED</div>
                    </div>
                    <div className="rounded border border-red-500/25 bg-black/40 p-1.5">
                      <div className="text-[11px] font-bold text-red-100">{distStats.above2xPct}%</div>
                      <div className="text-[8px] text-red-300/65">2X+</div>
                    </div>
                  </div>
                  <div className="space-y-1.5">
                    {distStats.buckets.map((bk) => (
                      <div key={bk.label} className="space-y-0.5 font-mono text-[9px]">
                        <div className="flex items-center justify-between text-red-200">
                          <span>{bk.label}</span>
                          <span className="text-red-300/75">
                            {bk.count} ({bk.pct}%)
                          </span>
                        </div>
                        <svg viewBox="0 0 100 6" preserveAspectRatio="none" className="h-1.5 w-full rounded bg-black/60">
                          <rect
                            x="0"
                            y="0"
                            width={bk.count > 0 ? Math.max(2, bk.pct) : 0}
                            height="6"
                            rx="2"
                            fill={bk.color}
                          />
                        </svg>
                      </div>
                    ))}
                  </div>
                </div>
              )}

              {v5Panel === 'hist' && (
                <div className="space-y-2">
                  <div className="flex items-center gap-2 font-mono text-[9px] text-red-200">
                    <label className="flex items-center gap-1">
                      <span>MinR</span>
                      <input
                        type="number"
                        min={1}
                        max={20}
                        value={histMinSamples}
                        onChange={(e) => setHistMinSamples(Math.max(1, Number(e.target.value) || 1))}
                        className="w-11 rounded border border-red-500/35 bg-black/50 px-1 py-0.5 text-[10px] text-red-100"
                      />
                    </label>
                    <label className="flex items-center gap-1">
                      <span>Conf%</span>
                      <input
                        type="number"
                        min={0}
                        max={100}
                        value={histMinConf}
                        onChange={(e) => setHistMinConf(Math.max(0, Math.min(100, Number(e.target.value) || 0)))}
                        className="w-12 rounded border border-red-500/35 bg-black/50 px-1 py-0.5 text-[10px] text-red-100"
                      />
                    </label>
                  </div>

                  {histPredictions.length === 0 ? (
                    <div className="rounded-lg border border-red-500/15 bg-black/35 p-2 text-center font-mono text-[10px] text-red-300/65">
                      No historical predictions match these thresholds yet.
                    </div>
                  ) : (
                    <div className="max-h-40 space-y-1 overflow-y-auto pr-0.5">
                      {histPredictions.map((pred) => (
                        <div
                          key={pred.tag}
                          className="rounded-lg border border-red-500/25 bg-black/40 px-2 py-1.5"
                        >
                          <div className="flex items-center justify-between gap-1">
                            <span className="truncate font-mono text-[10px] font-bold text-red-100">
                              {pred.tag}
                            </span>
                            <span className="shrink-0 font-mono text-[9px] text-red-300">
                              {pred.confidence}%
                            </span>
                          </div>
                          <div className="mt-0.5 flex flex-wrap items-center justify-between gap-1 font-mono text-[9px] text-red-300/70">
                            <span>
                              n={pred.samples} · -{pred.predOffsetMs}ms · ±{pred.jitterMs}ms
                              {pred.isVariableTiming ? ` · VAR p10:${pred.p10OffsetMs}` : ''}
                            </span>
                            <div className="flex gap-1">
                              <button
                                type="button"
                                onClick={() => applyPatternRule(pred.tag, 'contains', true)}
                                className="rounded border border-red-400/50 bg-red-700/60 px-1 text-[8px] font-bold text-white"
                              >
                                Use
                              </button>
                              <button
                                type="button"
                                onClick={() => applyPatternRule(pred.tag, 'contains', false)}
                                className="rounded border border-red-500/35 px-1 text-[8px] text-red-200"
                              >
                                +Add
                              </button>
                              <button
                                type="button"
                                onClick={() => copySafe(`hist-${pred.tag}`, pred.tag)}
                                className="rounded border border-red-500/35 px-1 text-[8px] text-red-200"
                              >
                                {copiedId === `hist-${pred.tag}` ? 'OK' : 'Copy'}
                              </button>
                            </div>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}

                  {/* Content / Payload Tag Analyzer */}
                  <div className="space-y-1.5 border-t border-red-500/20 pt-2">
                    <div className="flex items-center justify-between">
                      <span className="font-mono text-[9px] font-bold uppercase tracking-wider text-red-200">
                        Content Tag Analyzer
                      </span>
                      <button
                        type="button"
                        onClick={handleLoadLastExchangePayload}
                        disabled={exchanges.length === 0}
                        className="rounded border border-red-500/35 bg-black/50 px-1.5 py-0.5 font-mono text-[9px] text-red-200 disabled:opacity-40"
                      >
                        Load Last
                      </button>
                    </div>
                    <textarea
                      value={contentAnalyzeInput}
                      onChange={(e) => setContentAnalyzeInput(e.target.value)}
                      placeholder="Paste WS / API JSON payload to extract tags..."
                      rows={3}
                      className="w-full resize-none rounded-lg border border-red-500/30 bg-black/50 p-1.5 font-mono text-[10px] text-red-100 placeholder:text-red-400/45 focus:border-red-400 focus:outline-none"
                    />
                    {contentSuggestions.length > 0 && (
                      <div className="space-y-1">
                        {contentSuggestions.map((s) => (
                          <div
                            key={s.tag}
                            className="flex items-center justify-between gap-1.5 rounded border border-red-500/20 bg-black/40 px-2 py-1"
                          >
                            <div className="min-w-0 flex-1">
                              <div className="truncate font-mono text-[10px] text-red-100">{s.tag}</div>
                              <div className="font-mono text-[8px] text-red-300/65">
                                {s.reason} · score {s.score}
                                {s.alreadyActive ? ' · ACTIVE' : ''}
                              </div>
                            </div>
                            <div className="flex shrink-0 gap-1">
                              <button
                                type="button"
                                onClick={() => applyPatternRule(s.tag, 'contains', true)}
                                className="rounded border border-red-400/50 bg-red-700/60 px-1.5 py-0.5 font-mono text-[8px] font-bold text-white"
                              >
                                Use
                              </button>
                              <button
                                type="button"
                                onClick={() => applyPatternRule(s.tag, 'contains', false)}
                                className="rounded border border-red-500/35 px-1.5 py-0.5 font-mono text-[8px] text-red-200"
                              >
                                +Add
                              </button>
                            </div>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                </div>
              )}

              {v5Panel === 'ucmie' && (
                <div className="space-y-2">
                  <div className="rounded-lg border border-red-500/35 bg-red-950/35 px-2.5 py-1.5 font-mono">
                    <div className="flex items-center justify-between">
                      <span className="text-[11px] font-bold text-red-100">{ucmieSnap.signal}</span>
                      <span className="text-[10px] text-red-200">
                        {ucmieSnap.activeModules}/20 ON
                      </span>
                    </div>
                    <div className="mt-0.5 text-[9px] text-red-300/75">
                      Conf {ucmieSnap.confidence}% · Rel {ucmieSnap.reliability}% · Src {ucmieSnap.indepSources} · R {ucmieSnap.roundsCount}
                    </div>
                  </div>

                  <div className="grid grid-cols-3 gap-1 font-mono text-[9px]">
                    <div className="rounded border border-red-500/20 bg-black/40 px-1.5 py-1">
                      <div className="text-red-300/65">EMA5 / 13</div>
                      <div className="font-bold text-red-100">
                        {ucmieSnap.ema5} / {ucmieSnap.ema13}
                      </div>
                    </div>
                    <div className="rounded border border-red-500/20 bg-black/40 px-1.5 py-1">
                      <div className="text-red-300/65">RSI7 / Sup</div>
                      <div className="font-bold text-red-100">
                        {ucmieSnap.rsi7} / {ucmieSnap.support}x
                      </div>
                    </div>
                    <div className="rounded border border-red-500/20 bg-black/40 px-1.5 py-1">
                      <div className="text-red-300/65">Wilson 2x</div>
                      <div className="font-bold text-red-100">{ucmieSnap.wilsonPct}%</div>
                    </div>
                    <div className="rounded border border-red-500/20 bg-black/40 px-1.5 py-1">
                      <div className="text-red-300/65">Chi2</div>
                      <div className={`font-bold ${ucmieSnap.chi2Passed ? 'text-emerald-300' : 'text-red-200'}`}>
                        {ucmieSnap.chi2}
                      </div>
                    </div>
                    <div className="rounded border border-red-500/20 bg-black/40 px-1.5 py-1">
                      <div className="text-red-300/65">Runs Z</div>
                      <div className={`font-bold ${ucmieSnap.runsPassed ? 'text-emerald-300' : 'text-red-200'}`}>
                        {ucmieSnap.runsZ}
                      </div>
                    </div>
                    <div className="rounded border border-red-500/20 bg-black/40 px-1.5 py-1">
                      <div className="text-red-300/65">Events</div>
                      <div className="font-bold text-red-100">{ucmieSnap.eventsCount}</div>
                    </div>
                  </div>

                  <div className="grid grid-cols-2 gap-1">
                    {ucmieSnap.modules.map((mod) => (
                      <button
                        key={mod.id}
                        type="button"
                        onClick={() => toggleUcmieModule(mod.id)}
                        className={`flex items-center justify-between rounded border px-1.5 py-1 font-mono text-[9px] transition ${
                          mod.enabled
                            ? 'border-red-500/35 bg-red-950/35 text-red-100'
                            : 'border-red-500/15 bg-black/40 text-red-400/45'
                        }`}
                      >
                        <span className="truncate">{mod.code}</span>
                        <span className="ml-1 shrink-0 text-[8px]">{mod.enabled ? mod.score : 'OFF'}</span>
                      </button>
                    ))}
                  </div>
                </div>
              )}
            </div>
          </div>
        )}

        {activeTab === 'files' && (
          <div className="space-y-2">
            {/* Search & Filters */}
            <div className="flex items-center gap-1.5 rounded-lg border border-red-500/35 bg-[#120407] px-2 py-1.5">
              <Search className="h-3.5 w-3.5 shrink-0 text-red-400" />
              <input
                type="text"
                value={fileSearch}
                onChange={(e) => setFileSearch(e.target.value)}
                placeholder="Search host, path, tag..."
                className="w-full bg-transparent font-mono text-[11px] text-red-50 placeholder-red-400/45 focus:outline-none"
              />
            </div>

            <div className="flex flex-wrap items-center gap-1">
              {(
                [
                  { id: 'all', label: 'All' },
                  { id: 'tagged', label: 'Tagged' },
                  { id: '2xx', label: '2xx' },
                  { id: 'err', label: 'Err' },
                ] as const
              ).map((f) => (
                <button
                  key={f.id}
                  type="button"
                  onClick={() => {
                    setFileFilter(f.id);
                    setActiveTagId(null);
                  }}
                  className={`rounded border px-2 py-0.5 font-mono text-[9px] font-bold uppercase ${
                    fileFilter === f.id && !activeTagId
                      ? 'border-red-400 bg-red-600/35 text-white'
                      : 'border-red-500/25 bg-black/40 text-red-300/75'
                  }`}
                >
                  {f.label}
                </button>
              ))}
              {activeTagId && (
                <button
                  type="button"
                  onClick={() => setActiveTagId(null)}
                  className="rounded border border-red-400 bg-red-700/40 px-2 py-0.5 font-mono text-[9px] font-bold text-white"
                >
                  Tag: {tags.find((t) => t.id === activeTagId)?.label || 'Active'} ×
                </button>
              )}
            </div>

            {/* Folder Tree */}
            {filteredFolders.length === 0 ? (
              <div className="rounded-xl border border-red-500/25 bg-black/45 p-5 text-center font-mono text-[11px] text-red-300/70">
                No matching captured files.
              </div>
            ) : (
              <div className="space-y-1.5">
                {filteredFolders.map(([host, items]) => {
                  const isOpen = expandedHosts.has(host) || filteredFolders.length <= 2;
                  return (
                    <div key={host} className="overflow-hidden rounded-xl border border-red-500/30 bg-black/45">
                      <button
                        type="button"
                        onClick={() => toggleFolder(host)}
                        className="flex w-full items-center justify-between gap-2 bg-red-950/30 px-2.5 py-1.5 text-left hover:bg-red-950/45"
                      >
                        <div className="flex min-w-0 items-center gap-1.5 font-mono text-[11px] font-bold text-red-100">
                          {isOpen ? (
                            <ChevronDown className="h-3.5 w-3.5 shrink-0 text-red-400" />
                          ) : (
                            <ChevronRight className="h-3.5 w-3.5 shrink-0 text-red-400" />
                          )}
                          {isOpen ? (
                            <FolderOpen className="h-3.5 w-3.5 shrink-0 text-red-400" />
                          ) : (
                            <Folder className="h-3.5 w-3.5 shrink-0 text-red-400" />
                          )}
                          <span className="truncate">{host}</span>
                        </div>
                        <span className="shrink-0 font-mono text-[10px] text-red-300/80">{items.length}</span>
                      </button>

                      {isOpen && (
                        <div className="divide-y divide-red-500/15 border-t border-red-500/20">
                          {items.map((ex) => {
                            const matched = matchData.exchangeTagMap.get(ex.id) || [];
                            const selected = selectedExchangeId === ex.id;
                            return (
                              <div key={ex.id}>
                                <button
                                  type="button"
                                  onClick={() => setSelectedExchangeId(selected ? null : ex.id)}
                                  className={`flex w-full items-center justify-between gap-2 px-2.5 py-1.5 text-left transition ${
                                    selected ? 'bg-red-600/25' : 'hover:bg-red-950/30'
                                  }`}
                                >
                                  <div className="flex min-w-0 items-center gap-1.5 font-mono text-[10px]">
                                    <FileCode2 className="h-3 w-3 shrink-0 text-red-400/85" />
                                    <span className="shrink-0 font-bold text-red-300">{ex.method}</span>
                                    <span className="truncate text-red-50/90">{ex.path || '/'}</span>
                                  </div>
                                  <span
                                    className={`shrink-0 rounded px-1 py-0.2 font-mono text-[9px] font-bold ${
                                      ex.status >= 400
                                        ? 'bg-red-600/35 text-red-100'
                                        : ex.status >= 300
                                          ? 'bg-amber-600/30 text-amber-200'
                                          : 'bg-emerald-600/25 text-emerald-200'
                                    }`}
                                  >
                                    {ex.status}
                                  </span>
                                </button>
                                {matched.length > 0 && (
                                  <div className="flex flex-wrap gap-1 px-7 pb-1.5">
                                    {matched.map((t) => (
                                      <span
                                        key={t.id}
                                        className="rounded border border-red-500/40 bg-red-950/70 px-1.5 py-0.2 font-mono text-[8px] font-bold uppercase text-red-200"
                                      >
                                        {t.label}
                                      </span>
                                    ))}
                                  </div>
                                )}
                              </div>
                            );
                          })}
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            )}

            {/* Selected File Inspector */}
            {selectedExchange && (
              <div className="space-y-2 rounded-xl border border-red-400/55 bg-[#0c0204] p-2.5">
                <div className="flex flex-wrap items-center justify-between gap-1.5">
                  <div className="flex gap-1">
                    {(['response', 'request', 'headers'] as const).map((side) => (
                      <button
                        key={side}
                        type="button"
                        onClick={() => setPreviewSide(side)}
                        className={`rounded px-1.5 py-0.5 font-mono text-[9px] font-bold uppercase ${
                          previewSide === side ? 'bg-red-600/40 text-white' : 'text-red-300/70 hover:text-red-100'
                        }`}
                      >
                        {side}
                      </button>
                    ))}
                  </div>
                  <div className="flex items-center gap-1">
                    <button
                      type="button"
                      onClick={() => {
                        const text =
                          previewSide === 'request'
                            ? exchangeToRawRequest(selectedExchange)
                            : previewSide === 'headers'
                              ? selectedExchange.responseHeaders.map((h) => `${h.name}: ${h.value}`).join('\n')
                              : selectedExchange.responseBody || '';
                        copySafe(selectedExchange.id, text);
                      }}
                      className="flex items-center gap-1 rounded border border-red-500/40 px-1.5 py-0.5 font-mono text-[9px] text-red-100 hover:bg-red-900/40"
                    >
                      {copiedId === selectedExchange.id ? <Check className="h-3 w-3 text-emerald-300" /> : <Copy className="h-3 w-3" />}
                      Copy
                    </button>
                    <button
                      type="button"
                      onClick={() => {
                        onSendToRepeater(
                          exchangeToRawRequest(selectedExchange),
                          selectedExchange.scheme,
                          selectedExchange.host,
                        );
                        setOpen(false);
                      }}
                      className="t4x-crimson-btn flex items-center gap-1 rounded px-1.5 py-0.5 font-mono text-[9px] font-bold uppercase"
                    >
                      <Send className="h-2.5 w-2.5" />
                      Repeater
                    </button>
                  </div>
                </div>
                <pre className="t4x-crimson-scroll max-h-40 overflow-auto whitespace-pre-wrap break-all rounded-lg border border-red-500/20 bg-black/75 p-2 font-mono text-[10px] leading-relaxed text-red-100/90">
                  {previewSide === 'request'
                    ? exchangeToRawRequest(selectedExchange)
                    : previewSide === 'headers'
                      ? selectedExchange.responseHeaders.map((h) => `${h.name}: ${h.value}`).join('\n') || '(no headers)'
                      : prettyJsonIfPossible(selectedExchange.responseBody) || tryPrettyFormat(selectedExchange.responseBody, selectedExchange.mimeType) || '(empty body)'}
                </pre>
              </div>
            )}
          </div>
        )}

        {activeTab === 'analyzer' && (
          <div className="space-y-2.5">
            <input
              ref={fileInputRef}
              type="file"
              onChange={(e) => {
                const file = e.target.files?.[0];
                e.target.value = '';
                void handlePickFile(file);
              }}
              className="hidden"
            />
            <button
              type="button"
              onClick={() => fileInputRef.current?.click()}
              disabled={analyzing}
              className="t4x-crimson-btn flex w-full items-center justify-center gap-2 rounded-xl py-2.5 font-mono text-[11px] font-bold uppercase tracking-[0.14em] disabled:opacity-50"
            >
              <Upload className="h-3.5 w-3.5" />
              {analyzing ? 'Analyzing Locally...' : 'Select Local File (Max 20 MB)'}
            </button>
            <p className="text-center font-mono text-[9px] tracking-wide text-red-300/70">
              100% browser-local inspection · nothing is uploaded
            </p>

            {analyzeError && (
              <div className="flex items-center gap-2 rounded-xl border border-amber-400/50 bg-amber-950/35 px-2.5 py-2 font-mono text-[10px] text-amber-200">
                <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                <span>{analyzeError}</span>
              </div>
            )}

            {analysis && (
              <div className="space-y-2 rounded-xl border border-red-500/35 bg-black/55 p-2.5 font-mono text-[10px]">
                <div className="flex items-center justify-between gap-2 border-b border-red-500/20 pb-1.5">
                  <span className="truncate font-bold text-red-100">{analysis.name}</span>
                  <span className="shrink-0 text-red-400">{formatBytes(analysis.sizeBytes)}</span>
                </div>

                <div className="grid grid-cols-2 gap-1.5">
                  <div className="rounded-lg border border-red-500/20 bg-red-950/20 p-1.5">
                    <div className="text-[8px] text-red-400">PRINTABLE</div>
                    <div className="font-bold text-red-100">{analysis.printableRatio}%</div>
                  </div>
                  <div className="rounded-lg border border-red-500/20 bg-red-950/20 p-1.5">
                    <div className="text-[8px] text-red-400">FORMAT</div>
                    <div className="font-bold text-red-100">{analysis.detectedFormat}</div>
                  </div>
                  <div className="rounded-lg border border-red-500/20 bg-red-950/20 p-1.5">
                    <div className="text-[8px] text-red-400">HASH TOKENS</div>
                    <div className="font-bold text-red-100">{analysis.hashLikeCount}</div>
                  </div>
                  <div className="rounded-lg border border-red-500/20 bg-red-950/20 p-1.5">
                    <div className="text-[8px] text-red-400">LINES</div>
                    <div className="font-bold text-red-100">{analysis.lineCount}</div>
                  </div>
                </div>

                {analysis.verdict && (
                  <div className="rounded-lg border border-red-500/25 bg-red-950/30 px-2 py-1.5 text-[9px] leading-relaxed text-red-200">
                    {analysis.verdict}
                  </div>
                )}

                {analysis.verdict && (
                  <div className="rounded-lg border border-red-500/25 bg-red-950/30 px-2 py-1.5 text-[9px] leading-relaxed text-red-200">
                    {analysis.verdict}
                  </div>
                )}

                {analysis.sha256 && (
                  <div className="truncate text-[9px] text-red-300/80">
                    SHA-256: <span className="text-red-100">{analysis.sha256}…</span>
                  </div>
                )}

                {analysis.jsonKeys.length > 0 && (
                  <div className="flex flex-wrap gap-1">
                    {analysis.jsonKeys.map((k) => (
                      <span key={k} className="t4x-crimson-chip rounded px-1.5 py-0.2 text-[9px]">
                        {k}
                      </span>
                    ))}
                  </div>
                )}

                <div className="space-y-1 border-t border-red-500/20 pt-1.5">
                  {analysis.keywordCounts.map((kw) => (
                    <div key={kw.label} className="flex justify-between text-[10px]">
                      <span className="text-red-300/80">{kw.label}</span>
                      <span className="font-bold text-red-100">{kw.count}</span>
                    </div>
                  ))}
                </div>

                {analysis.numberSamples.length > 0 && (
                  <div className="border-t border-red-500/20 pt-1.5">
                    <div className="mb-1 text-[8px] text-red-400">DECIMAL SAMPLES</div>
                    <div className="flex flex-wrap gap-1">
                      {analysis.numberSamples.map((num) => (
                        <span key={num} className="rounded bg-red-950/60 px-1.5 py-0.2 text-[9px] text-red-200">
                          {num}
                        </span>
                      ))}
                    </div>
                  </div>
                )}

                <div className="border-t border-red-500/20 pt-1.5">
                  <div className="mb-1 flex items-center justify-between">
                    <span className="text-[8px] text-red-400">
                      SAFE PREVIEW {analysis.truncated ? '(TRUNCATED)' : ''}
                    </span>
                    <button
                      type="button"
                      onClick={() => copySafe('analysis-preview', analysis.preview)}
                      className="flex items-center gap-1 text-[9px] text-red-200 hover:text-white"
                    >
                      {copiedId === 'analysis-preview' ? <Check className="h-3 w-3 text-emerald-300" /> : <Copy className="h-3 w-3" />}
                      Copy
                    </button>
                  </div>
                  <pre className="t4x-crimson-scroll max-h-36 overflow-auto whitespace-pre-wrap break-all rounded-lg border border-red-500/20 bg-black/80 p-2 text-[9px] leading-relaxed text-red-100/90">
                    {analysis.preview || '(empty file)'}
                  </pre>
                </div>
              </div>
            )}
          </div>
        )}
        {activeTab === 'auto' && (
          <div className="space-y-2.5">
            {/* Section 1: Locked Target Clicker (<1ms Match + Click) */}
            <div className="space-y-2 rounded-xl border border-red-500/45 bg-black/60 p-2.5">
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 font-mono text-[9px] font-bold tracking-[0.16em] text-red-300">
                  <Target className="h-3.5 w-3.5 text-red-400" />
                  CLICKER · &lt;1ms ENGINE
                </div>
                <button
                  type="button"
                  onClick={handleToggleArmed}
                  className={`flex items-center gap-1 rounded-md border px-2 py-0.5 font-mono text-[9px] font-bold uppercase tracking-wider transition ${
                    armed
                      ? 'border-emerald-300/80 bg-emerald-600/35 text-emerald-100 shadow-[0_0_12px_rgba(16,185,129,0.5)]'
                      : 'border-red-500/35 bg-red-950/50 text-red-200 hover:border-red-400'
                  }`}
                >
                  <Zap className="h-3 w-3" />
                  {armed ? 'ARMED ON' : 'PAUSED'}
                </button>
              </div>

              {/* Target Lock Status Card */}
              <div className="rounded-lg border border-red-500/25 bg-[#120407] px-2.5 py-1.5 font-mono text-[10px]">
                <div className="flex items-center justify-between gap-2">
                  <span className="truncate font-bold text-red-100">
                    {lockedTarget ? `⊕ ${lockedTarget.label}` : 'No target button locked'}
                  </span>
                  <span
                    className={`shrink-0 rounded px-1.5 py-0.2 text-[8px] font-bold uppercase ${
                      roundLockedFired
                        ? 'bg-amber-600/35 text-amber-100'
                        : targetLocked && lockedTarget
                          ? 'bg-emerald-600/30 text-emerald-200'
                          : 'bg-red-950 text-red-300/80'
                    }`}
                  >
                    {roundLockedFired ? 'FIRED 1×R' : targetLocked && lockedTarget ? 'LOCKED' : 'UNLOCKED'}
                  </span>
                </div>
                {lockedTarget && (
                  <div className="mt-0.5 truncate text-[9px] text-red-300/70">
                    ({lockedTarget.x}, {lockedTarget.y}) · {lockedTarget.selector || 'point mode'}
                  </div>
                )}
              </div>

              {/* Visual Picker / Pin / Test Click / Match Test */}
              <div className="grid grid-cols-2 gap-1.5">
                <button
                  type="button"
                  onClick={() => {
                    setPinPlacing(false);
                    setPicking(true);
                    setOpen(false);
                  }}
                  className="t4x-crimson-btn flex items-center justify-center gap-1 rounded-lg py-1.5 font-mono text-[9px] font-bold uppercase"
                  title="Pick any button on screen and lock it"
                >
                  <Crosshair className="h-3 w-3" />
                  Pick Button
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setPicking(false);
                    if (lockedTarget) setPinPos({ x: lockedTarget.x, y: lockedTarget.y });
                    setPinPlacing((v) => !v);
                  }}
                  className={`flex items-center justify-center gap-1 rounded-lg border py-1.5 font-mono text-[9px] font-bold uppercase transition ${
                    pinPlacing
                      ? 'border-red-300 bg-red-600/40 text-white'
                      : 'border-red-500/40 bg-red-950/40 text-red-100 hover:bg-red-900/45'
                  }`}
                  title="Drop draggable crosshair pin and lock exact X,Y"
                >
                  <Target className="h-3 w-3" />
                  {pinPlacing ? 'Cancel Pin' : 'Pin X,Y'}
                </button>
                <button
                  type="button"
                  disabled={!lockedTarget}
                  onClick={() => fireLockedClick('TEST')}
                  className="flex items-center justify-center gap-1 rounded-lg border border-red-400/55 bg-black/55 py-1.5 font-mono text-[9px] font-bold uppercase text-red-100 hover:bg-red-900/40 disabled:opacity-40"
                >
                  <Play className="h-3 w-3" />
                  Test Click
                </button>
                <button
                  type="button"
                  disabled={!lockedTarget}
                  onClick={handleSimulateMatchTest}
                  className="flex items-center justify-center gap-1 rounded-lg border border-emerald-400/50 bg-emerald-950/40 py-1.5 font-mono text-[9px] font-bold uppercase text-emerald-100 hover:bg-emerald-900/50 disabled:opacity-40"
                  title="Verify full Tag Match + Click pipeline and measure Δt"
                >
                  <Zap className="h-3 w-3" />
                  Match Test
                </button>
              </div>

              {/* Target Button Dropdown Selector */}
              <div className="flex items-center gap-1">
                <select
                  value={lockedTarget?.selector || ''}
                  onChange={(e) => handleSelectButtonOption(e.target.value)}
                  className="min-w-0 flex-1 rounded-lg border border-red-500/35 bg-[#120407] px-2 py-1 font-mono text-[10px] text-red-100 focus:border-red-400 focus:outline-none"
                  title="Pick a visible button on the page"
                >
                  <option value="">Select page button…</option>
                  {availableButtons.map((b) => (
                    <option key={b.selector} value={b.selector}>
                      {b.label} ({b.x},{b.y}){b.disabled ? ' [disabled]' : ''}
                    </option>
                  ))}
                </select>
                <button
                  type="button"
                  onClick={() => setAvailableButtons(scanPageButtons())}
                  className="shrink-0 rounded-lg border border-red-500/35 bg-black/45 p-1 text-red-200 hover:bg-red-900/40"
                  title="Refresh button list"
                >
                  <RefreshCw className="h-3.5 w-3.5" />
                </button>
              </div>

              {/* Manual CSS Selector + Coordinate Nudge */}
              <div className="flex items-center gap-1">
                <input
                  type="text"
                  value={selectorInput}
                  onChange={(e) => setSelectorInput(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') handleApplySelector();
                  }}
                  placeholder="CSS selector (optional)"
                  className="min-w-0 flex-1 rounded-lg border border-red-500/25 bg-[#120407] px-2 py-1 font-mono text-[9px] text-red-100 placeholder-red-400/45 focus:border-red-400 focus:outline-none"
                />
                <button
                  type="button"
                  onClick={handleApplySelector}
                  disabled={!selectorInput.trim()}
                  className="shrink-0 rounded-lg border border-red-500/40 bg-red-950/50 px-2 py-1 font-mono text-[9px] font-bold text-red-100 disabled:opacity-40"
                >
                  Set
                </button>
              </div>

              {/* X/Y Coordinate Inputs + Fine Nudge */}
              <div className="flex items-center justify-between gap-1 font-mono text-[9px]">
                <label className="flex items-center gap-1 text-red-300/80">
                  X
                  <input
                    type="number"
                    value={pinPlacing ? pinPos.x : lockedTarget?.x ?? pinPos.x}
                    onChange={(e) => {
                      const val = Math.max(0, Math.min(window.innerWidth, Math.round(Number(e.target.value) || 0)));
                      setPinPos((p) => ({ ...p, x: val }));
                      if (lockedTarget) {
                        setLockedTarget({ ...lockedTarget, x: val, mode: 'point' });
                        lockedElRef.current = null;
                      }
                    }}
                    className="w-12 rounded border border-red-500/30 bg-[#120407] px-1 py-0.5 text-center text-[9px] text-red-100 focus:outline-none"
                  />
                </label>
                <label className="flex items-center gap-1 text-red-300/80">
                  Y
                  <input
                    type="number"
                    value={pinPlacing ? pinPos.y : lockedTarget?.y ?? pinPos.y}
                    onChange={(e) => {
                      const val = Math.max(0, Math.min(window.innerHeight, Math.round(Number(e.target.value) || 0)));
                      setPinPos((p) => ({ ...p, y: val }));
                      if (lockedTarget) {
                        setLockedTarget({ ...lockedTarget, y: val, mode: 'point' });
                        lockedElRef.current = null;
                      }
                    }}
                    className="w-12 rounded border border-red-500/30 bg-[#120407] px-1 py-0.5 text-center text-[9px] text-red-100 focus:outline-none"
                  />
                </label>
                <div className="flex items-center gap-0.5">
                  <button type="button" onClick={() => nudgePin(-2, 0)} className="rounded border border-red-500/30 bg-black/50 px-1 py-0.5 text-[8px] text-red-200 hover:bg-red-900/40">←</button>
                  <button type="button" onClick={() => nudgePin(2, 0)} className="rounded border border-red-500/30 bg-black/50 px-1 py-0.5 text-[8px] text-red-200 hover:bg-red-900/40">→</button>
                  <button type="button" onClick={() => nudgePin(0, -2)} className="rounded border border-red-500/30 bg-black/50 px-1 py-0.5 text-[8px] text-red-200 hover:bg-red-900/40">↑</button>
                  <button type="button" onClick={() => nudgePin(0, 2)} className="rounded border border-red-500/30 bg-black/50 px-1 py-0.5 text-[8px] text-red-200 hover:bg-red-900/40">↓</button>
                </div>
              </div>

              {/* Trigger Tag + 1x/R + Lock Toggle */}
              <div className="flex items-center gap-1.5">
                <select
                  value={triggerTagId}
                  onChange={(e) => setTriggerTagId(e.target.value)}
                  className="min-w-0 flex-1 rounded-lg border border-red-500/35 bg-[#120407] px-2 py-1 font-mono text-[10px] text-red-100 focus:border-red-400 focus:outline-none"
                  title="Tag that triggers click"
                >
                  <option value="">Any Enabled Tag</option>
                  {tags
                    .filter((t) => t.enabled)
                    .map((t) => (
                      <option key={t.id} value={t.id}>
                        Tag: {t.label}
                      </option>
                    ))}
                </select>
                <button
                  type="button"
                  onClick={() => {
                    setRoundOnce((v) => {
                      const next = !v;
                      if (!next) {
                        firedThisRoundRef.current = false;
                        setRoundLockedFired(false);
                      }
                      return next;
                    });
                  }}
                  className={`shrink-0 rounded-lg border px-2 py-1 font-mono text-[9px] font-bold ${
                    roundOnce
                      ? 'border-red-400 bg-red-600/30 text-white'
                      : 'border-red-500/25 bg-black/40 text-red-300/75'
                  }`}
                  title="Click strictly once per round"
                >
                  {roundOnce ? '1×/R' : '∞/R'}
                </button>
                <button
                  type="button"
                  disabled={!lockedTarget}
                  onClick={() => setTargetLocked((v) => !v)}
                  className="shrink-0 rounded-lg border border-red-500/35 bg-black/45 p-1 text-red-200 hover:bg-red-900/40 disabled:opacity-40"
                  title={targetLocked ? 'Unlock target' : 'Lock target'}
                >
                  {targetLocked ? <Lock className="h-3.5 w-3.5 text-emerald-300" /> : <Unlock className="h-3.5 w-3.5" />}
                </button>
              </div>

              {roundLockedFired && (
                <button
                  type="button"
                  onClick={handleResetRoundLock}
                  className="flex w-full items-center justify-center gap-1 rounded-lg border border-amber-400/60 bg-amber-950/40 py-1 font-mono text-[9px] font-bold uppercase text-amber-100 hover:bg-amber-900/45"
                >
                  <RotateCcw className="h-3 w-3" />
                  Unlock 1×/R For Next Round
                </button>
              )}

              {/* Sub-ms Latency Readout */}
              <div className="grid grid-cols-4 gap-1 rounded-lg border border-red-500/20 bg-black/50 p-1.5 text-center font-mono text-[8px]">
                <div>
                  <div className="text-red-400/80">MATCH</div>
                  <div className="font-bold text-emerald-300">{lastMatchMs !== null ? `${lastMatchMs.toFixed(2)}ms` : '--'}</div>
                </div>
                <div>
                  <div className="text-red-400/80">CLICK</div>
                  <div className="font-bold text-emerald-300">{lastClickMs !== null ? `${lastClickMs.toFixed(2)}ms` : '--'}</div>
                </div>
                <div>
                  <div className="text-red-400/80">TOTAL</div>
                  <div className="font-bold text-white">{lastLatencyMs !== null ? `${lastLatencyMs.toFixed(2)}ms` : '--'}</div>
                </div>
                <div>
                  <div className="text-red-400/80">HITS</div>
                  <div className="font-bold text-red-100">{clickHits}</div>
                </div>
              </div>

              <div className="flex items-center justify-between gap-2 font-mono text-[9px]">
                <label className="flex items-center gap-1 text-red-300/80">
                  Cooldown
                  <input
                    type="number"
                    min={0}
                    max={10000}
                    step={50}
                    value={cooldownMs}
                    onChange={(e) => setCooldownMs(Math.max(0, Math.min(10_000, Number(e.target.value) || 0)))}
                    className="w-14 rounded border border-red-500/30 bg-[#120407] px-1 py-0.5 text-right text-[9px] text-red-100 focus:outline-none"
                  />
                  ms
                </label>
                {lastTriggeredTag && (
                  <span className="truncate text-emerald-300/90">Last: {lastTriggeredTag}</span>
                )}
              </div>

              {clickStatusNote && (
                <div
                  className={`flex items-start gap-1.5 rounded border px-2 py-1 font-mono text-[9px] ${
                    clickStatusNote.kind === 'ok'
                      ? 'border-emerald-400/45 bg-emerald-950/35 text-emerald-200'
                      : 'border-amber-400/45 bg-amber-950/35 text-amber-200'
                  }`}
                >
                  {clickStatusNote.kind === 'ok' ? (
                    <Check className="mt-0.5 h-3 w-3 shrink-0" />
                  ) : (
                    <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" />
                  )}
                  <span>{clickStatusNote.text}</span>
                </div>
              )}
            </div>

            {/* Section 2: 2–3 Consecutive Round Tag Scanner */}
            <div className="space-y-2 rounded-xl border border-red-500/35 bg-black/55 p-2.5">
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 font-mono text-[9px] font-bold tracking-[0.14em] text-red-300">
                  <Radio className={`h-3.5 w-3.5 ${watchingRounds ? 'animate-pulse text-emerald-400' : 'text-red-400'}`} />
                  ROUND SCANNER ({requiredRounds} CONSEC)
                </div>
                <div className="flex items-center gap-1">
                  {([2, 3] as const).map((r) => (
                    <button
                      key={r}
                      type="button"
                      onClick={() => handleChangeRequiredRounds(r)}
                      className={`rounded border px-1.5 py-0.2 font-mono text-[8px] font-bold ${
                        requiredRounds === r
                          ? 'border-red-300 bg-red-600/45 text-white'
                          : 'border-red-500/25 bg-black/40 text-red-300/75'
                      }`}
                    >
                      {r}R
                    </button>
                  ))}
                </div>
              </div>

              {/* Consecutive Round Progress Bar */}
              <div className="space-y-1">
                <div className="flex justify-between font-mono text-[9px]">
                  <span className={scanResult?.readyForTrigger ? 'font-bold text-emerald-300' : 'text-red-300/80'}>
                    {scanResult?.readyForTrigger
                      ? `✅ ${scanResult.verifiedCount} tag(s) verified across ${scanResult.totalRounds}R`
                      : `Monitoring consecutive rounds: ${manualRounds.length}/${requiredRounds}`}
                  </span>
                </div>
                <div className="h-1.5 overflow-hidden rounded-full bg-red-950/70">
                  <div
                    className={`h-full transition-all ${scanResult?.readyForTrigger ? 'bg-emerald-400' : 'bg-red-500'}`}
                    style={{ width: `${Math.min(100, (Math.max(manualRounds.length, scanResult?.totalRounds || 0) / requiredRounds) * 100)}%` }}
                  />
                </div>
              </div>

              <div className="grid grid-cols-2 gap-1.5">
                {!watchingRounds ? (
                  <button
                    type="button"
                    onClick={handleStartWatchingRounds}
                    className="t4x-crimson-btn flex items-center justify-center gap-1 rounded-lg py-1.5 font-mono text-[9px] font-bold uppercase"
                  >
                    <Play className="h-3 w-3" />
                    Watch Round
                  </button>
                ) : (
                  <button
                    type="button"
                    onClick={handleMarkCrashEndRound}
                    className="flex items-center justify-center gap-1 rounded-lg border border-amber-300/75 bg-amber-600/35 py-1.5 font-mono text-[9px] font-bold uppercase text-amber-50 hover:bg-amber-600/50"
                  >
                    <Square className="h-3 w-3" />
                    Crash / End R{manualRounds.length + 1}
                  </button>
                )}
                <button
                  type="button"
                  onClick={handleAutoScanExistingTraffic}
                  className="flex items-center justify-center gap-1 rounded-lg border border-red-400/55 bg-red-950/45 py-1.5 font-mono text-[9px] font-bold uppercase text-red-100 hover:bg-red-900/55"
                >
                  <Search className="h-3 w-3" />
                  Auto-Scan
                </button>
              </div>

              <div className="flex items-center justify-between gap-2 font-mono text-[9px] text-red-300/75">
                <span>
                  {watchingRounds
                    ? `Recording R${manualRounds.length + 1}: ${activeRoundExchanges.length} req/files`
                    : scanResult
                      ? `${scanResult.totalRounds}R · ${scanResult.totalExchanges} items · ${scanResult.detectionMode}`
                      : `Observe ${requiredRounds} consecutive rounds to verify tags`}
                </span>
                {(manualRounds.length > 0 || scanResult || watchingRounds) && (
                  <button
                    type="button"
                    onClick={handleResetRounds}
                    className="flex items-center gap-0.5 text-red-400 hover:text-red-200"
                    title="Reset rounds"
                  >
                    <RotateCcw className="h-2.5 w-2.5" />
                    Reset
                  </button>
                )}
              </div>

              {scanResult && (
                <>
                  <div className="flex flex-wrap gap-1">
                    {(
                      [
                        { id: 'verified', label: `Verified (${scanResult.verifiedCount})` },
                        { id: 'all', label: `All (${scanResult.candidates.length})` },
                        { id: 'once', label: '1×/R' },
                        { id: 'precrash', label: '3–4s Pre' },
                        { id: 'files', label: 'Files' },
                      ] as const
                    ).map((f) => (
                      <button
                        key={f.id}
                        type="button"
                        onClick={() => setCandidateFilter(f.id)}
                        className={`rounded border px-1.5 py-0.5 font-mono text-[8px] font-bold uppercase ${
                          candidateFilter === f.id
                            ? 'border-red-400 bg-red-600/35 text-white'
                            : 'border-red-500/25 bg-black/40 text-red-300/75'
                        }`}
                      >
                        {f.label}
                      </button>
                    ))}
                  </div>

                  {(scanResult.excludedRepeatingCount > 0 || scanResult.excludedBrokenStreakCount > 0) && (
                    <div className="font-mono text-[9px] text-red-300/65">
                      Excluded: {scanResult.excludedRepeatingCount} repeating (2+×/R) · {scanResult.excludedBrokenStreakCount} missed streak
                    </div>
                  )}

                  {filteredCandidates.length === 0 ? (
                    <div className="rounded-lg border border-red-500/20 bg-black/40 p-3 text-center font-mono text-[10px] text-red-300/70">
                      {candidateFilter === 'verified'
                        ? `No tags verified for ${requiredRounds} consecutive rounds yet. Complete ${requiredRounds} rounds or switch to All.`
                        : 'No matching 1×/R tags in this filter yet.'}
                    </div>
                  ) : (
                    <div className="t4x-crimson-scroll max-h-52 space-y-1.5 overflow-auto pr-0.5">
                      {filteredCandidates.slice(0, 20).map((c) => (
                        <div
                          key={c.id}
                          className={`rounded-lg border p-2 font-mono text-[9px] ${
                            c.verified ? 'border-emerald-400/50 bg-emerald-950/20' : 'border-red-500/30 bg-[#120407]'
                          }`}
                        >
                          <div className="flex items-start justify-between gap-1.5">
                            <div className="min-w-0 flex-1">
                              <div className="truncate font-bold text-red-100">{c.label}</div>
                              <div className="truncate text-red-300/70">{c.pattern}</div>
                            </div>
                            <button
                              type="button"
                              onClick={() => handleApplyCandidate(c, true)}
                              className={`shrink-0 rounded px-1.5 py-0.5 text-[8px] font-bold uppercase ${
                                c.verified
                                  ? 'border border-emerald-300/70 bg-emerald-600/45 text-white'
                                  : 't4x-crimson-btn'
                              }`}
                              title={c.verified ? 'Verified across consecutive rounds — add and arm' : 'Add tag (waits for consecutive verification)'}
                            >
                              {c.verified ? 'Verified→Arm' : `Use (${c.consecutiveStreak}/${c.requiredRounds}R)`}
                            </button>
                          </div>
                          <div className="mt-1 flex flex-wrap gap-1">
                            <span
                              className={`rounded px-1 py-0.2 text-[8px] font-bold ${
                                c.verified
                                  ? 'bg-emerald-600/30 text-emerald-100'
                                  : c.onceEveryRound
                                    ? 'bg-amber-600/25 text-amber-100'
                                    : 'bg-red-950 text-red-300'
                              }`}
                            >
                              Streak {c.consecutiveStreak}/{c.requiredRounds}R
                            </span>
                            {c.avgSecBeforeCrash !== null && (
                              <span
                                className={`rounded px-1 py-0.2 text-[8px] font-bold ${
                                  c.inPreCrash34Window
                                    ? 'bg-amber-500/30 text-amber-100'
                                    : 'bg-red-950/70 text-red-300/80'
                                }`}
                              >
                                -{c.avgSecBeforeCrash}s{c.timingJitterSec !== null ? ` ±${c.timingJitterSec}s` : ''}
                              </span>
                            )}
                            <span className="rounded bg-red-950/80 px-1 py-0.2 text-[8px] uppercase text-red-200">
                              {c.isFileLoad ? 'FILE' : c.source}
                            </span>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </>
              )}
            </div>
          </div>
        )}
      </div>
    </aside>
    </>
  );
}
export default TagOverlay;
