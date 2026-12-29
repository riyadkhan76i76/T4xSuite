export interface HttpHeader {
  name: string;
  value: string;
}

export interface TrafficExchange {
  id: string;
  timestamp: number;
  method: string;
  scheme: 'http' | 'https';
  host: string;
  path: string;
  url: string;
  status: number;
  mimeType: string;
  requestHeaders: HttpHeader[];
  responseHeaders: HttpHeader[];
  requestBody: string;
  responseBody: string;
}

export interface MatchReplaceRule {
  id: string;
  enabled: boolean;
  type:
    | 'REQUEST_HEADER'
    | 'REQUEST_BODY'
    | 'RESPONSE_HEADER'
    | 'RESPONSE_BODY'
    | 'REQUEST_PARAM_NAME'
    | 'REQUEST_PARAM_VALUE'
    | 'REQUEST_FIRST_LINE';
  match: string;
  replace: string;
  comment: string;
  isRegex: boolean;
}
