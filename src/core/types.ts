export type RouteId = 'browser' | 'proxy' | 'history' | 'repeater' | 'hub' | 'about';
export type ProtocolFilter = 'all' | 'http' | 'ws' | 'sse' | 'grpc';

export type RuleId =
  | 'HSTS'
  | 'CSP'
  | 'FRAME'
  | 'COOKIE_SECURE'
  | 'COOKIE_HTTP_ONLY'
  | 'COOKIE_SAME_SITE';

export interface RuleDefinition {
  id: RuleId;
  title: string;
  severity: 'Low' | 'Info';
  action: string;
}

export interface HeaderPair {
  name: string;
  value: string;
  summary?: string | null;
}

export interface Exchange {
  id: string;
  timestamp: number;
  protocol: 'http' | 'ws' | 'sse' | 'grpc';
  method: string;
  scheme: 'http' | 'https';
  host: string;
  path: string;
  url: string;
  status: number;
  elapsedMs: number | null;
  mime: string;
  sizeBytes: number;
  requestHeaders: HeaderPair[];
  responseHeaders: HeaderPair[];
  requestBody: string;
  responseBody: string;
  rules: RuleId[];
  source: 'demo' | 'har' | 'browser' | 'repeater' | 'intruder';
}

export interface Finding {
  rule: RuleDefinition;
  count: number;
}

export type MatchReplaceType =
  | 'REQUEST_HEADER'
  | 'REQUEST_BODY'
  | 'RESPONSE_HEADER'
  | 'RESPONSE_BODY'
  | 'REQUEST_PARAM_NAME'
  | 'REQUEST_PARAM_VALUE'
  | 'REQUEST_FIRST_LINE';

export interface MatchReplaceRule {
  id: string;
  enabled: boolean;
  type: MatchReplaceType;
  match: string;
  replace: string;
  comment: string;
  isRegex: boolean;
}

export interface PausedExchange {
  id: string;
  kind: 'request' | 'response';
  timestamp: number;
  method: string;
  url: string;
  rawRequest: string;
  rawResponse?: string;
  status?: number;
  resolve: (action: 'forward' | 'drop', editedRaw?: string) => void;
}

export interface RepeaterResponse {
  ok: boolean;
  status: number;
  statusText: string;
  url: string;
  elapsedMs: number;
  sizeBytes: number;
  truncated?: boolean;
  headers: HeaderPair[];
  contentType: string;
  body: string;
  bodyBase64?: string;
  error?: string;
}

export interface RepeaterTab {
  id: string;
  label: string;
  scheme: 'http' | 'https';
  rawRequest: string;
  response: RepeaterResponse | null;
  loading: boolean;
  error: string | null;
}

export interface T4xRegexRule {
  label: string;
  pattern: string;
  group?: number;
}

export interface T4xModule {
  schema: 't4x-module-v1';
  id: string;
  type: 'tool' | 'payload' | 'wiki';
  name: string;
  version: string;
  author?: string;
  description: string;
  icon_svg?: string;
  builtIn?: boolean;
  engine?: 'http_probe' | 'regex_extract' | 'html_app';
  method?: 'GET' | 'HEAD';
  paths?: string[];
  match_statuses?: number[];
  regex_rules?: T4xRegexRule[];
  html_content?: string;
  category?: string;
  payloads?: string[];
  content_md?: string;
}

export interface StoreEntry {
  id: string;
  type: 'tool' | 'payload' | 'wiki';
  name: string;
  version: string;
  author: string;
  description: string;
  path: string;
  icon_svg?: string;
}
