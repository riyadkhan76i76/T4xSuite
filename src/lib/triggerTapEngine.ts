// Browser-native TriggerTap v7.2.3 core analysis, decoder, and matcher engine.
// Excludes userscript-only GM_* APIs, external relays/MQTT, arbitrary code execution,
// iframe sandbox tampering, anti-bot/isTrusted spoofing, and frame-holding gates.

export type TagMatchMode = 'contains' | 'exact' | 'regex' | 'json';

export interface DecodedResult {
  text: string;
  kind: string;
  compressed: 'gzip' | 'deflate' | false;
  bytes?: Uint8Array;
}

export interface ExtractedJsonPayload {
  jsonText: string;
  parsed: unknown;
  compact: string;
}

export interface KvCondition {
  path: string;
  op: '>=' | '<=' | '>' | '<' | '==' | '=';
  expectedRaw: string;
}

export interface CompiledTagEntry {
  id: string;
  label: string;
  raw: string;
  clean: string;
  mode: TagMatchMode;
  caseSensitive: boolean;
  needle: string;
  compactNoSpace: string;
  unquoted: string;
  tagJson: ExtractedJsonPayload | null;
  tagJsonCompact: string;
  kv: KvCondition | null;
  re: RegExp | null;
}

export interface RobustHistStats {
  median: number;
  mean: number;
  p10: number;
  p90: number;
  jitter: number;
  mad: number;
}

export interface TriggerTapFileAnalysis {
  fileName: string;
  fileSize: number;
  percent: number;
  likelyJson: boolean;
  jsonKeys: string[];
  lineCount: number;
  hashCount: number;
  multCount: number;
  certTerms: string[];
  crashTerms: string[];
  jsonTerms: string[];
  multipliers: string[];
  numberSamples: string[];
  verdict: string;
  preview: string;
  truncated: boolean;
  httpUrlCount: number;
  authTokenCount: number;
  errorTermCount: number;
  jsonKeyCount: number;
  detectedFormat: string;
}

const utf8Dec = typeof TextDecoder !== 'undefined' ? new TextDecoder('utf-8', { fatal: false }) : null;

export function cleanReadable(str: string): string {
  return str
    .replace(/[\x00-\x08\x0B\x0C\x0E-\x1F\x7F\uFFFD]+/g, ' ')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

export function toHex(bytes: Uint8Array, maxLen = 64): string {
  const out: string[] = [];
  const lim = Math.min(bytes.length, maxLen);
  for (let i = 0; i < lim; i++) {
    out.push(bytes[i].toString(16).padStart(2, '0'));
  }
  return out.join(' ') + (bytes.length > lim ? ' ...' : '');
}

export function softFormatJsonLike(raw: string): string {
  const limit = Math.min(raw.length, 12000);
  let out = '';
  let indent = 0;
  let inStr = false;
  let esc = false;
  for (let i = 0; i < limit; i++) {
    const ch = raw[i];
    if (inStr) {
      out += ch;
      if (esc) esc = false;
      else if (ch === '\\') esc = true;
      else if (ch === '"') inStr = false;
      continue;
    }
    if (ch === '"') {
      inStr = true;
      out += ch;
    } else if (ch === '{' || ch === '[') {
      indent = Math.min(indent + 1, 10);
      out += ch + '\n' + '  '.repeat(indent);
    } else if (ch === '}' || ch === ']') {
      indent = Math.max(indent - 1, 0);
      out += '\n' + '  '.repeat(indent) + ch;
    } else if (ch === ',') {
      out += ',\n' + '  '.repeat(indent);
    } else if (ch === ':') {
      out += ': ';
    } else if (ch === '\n' || ch === '\r' || ch === '\t') {
      // collapse raw whitespace outside strings
    } else if (ch === ' ') {
      if (out.length && out[out.length - 1] !== ' ' && out[out.length - 1] !== '\n') out += ch;
    } else {
      out += ch;
    }
  }
  if (limit < raw.length) out += raw.slice(limit);
  return out;
}

export function prettyJsonIfPossible(str: string): string {
  if (!str) return '';
  const trimmed = String(str).trim();
  if ((trimmed.startsWith('{') && trimmed.endsWith('}')) || (trimmed.startsWith('[') && trimmed.endsWith(']'))) {
    try {
      return JSON.stringify(JSON.parse(trimmed), null, 2);
    } catch {
      // fall through
    }
  }
  const idxObj = trimmed.indexOf('{');
  const idxArr = trimmed.indexOf('[');
  const startIdx = idxObj >= 0 && idxArr >= 0 ? Math.min(idxObj, idxArr) : Math.max(idxObj, idxArr);
  if (startIdx >= 0) {
    const prefix = startIdx > 0 ? trimmed.slice(0, startIdx).trim() : '';
    const rest = trimmed.slice(startIdx).trim();
    try {
      const prettyBody = JSON.stringify(JSON.parse(rest), null, 2);
      return prefix ? `${prefix}\n${prettyBody}` : prettyBody;
    } catch {
      // fall through
    }
    if (rest.length > 16 && (rest.indexOf(':') !== -1 || rest.indexOf(',') !== -1)) {
      const softBody = softFormatJsonLike(rest);
      return prefix ? `${prefix}\n${softBody}` : softBody;
    }
  }
  return trimmed;
}

export function decodeSFSObjectSync(bytes: Uint8Array): Record<string, unknown> | null {
  try {
    if (!bytes || bytes.length < 3 || bytes[0] !== 0x12) return null;
    const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const ptr = { i: 1 };
    const readStr = (len: number) => {
      if (len < 0 || ptr.i + len > bytes.length) return '';
      const sub = bytes.subarray(ptr.i, ptr.i + len);
      ptr.i += len;
      return utf8Dec ? utf8Dec.decode(sub) : '';
    };
    const readI64 = (off: number) => {
      const hi = dv.getInt32(off, false);
      const lo = dv.getUint32(off + 4, false);
      const v = hi * 4294967296 + lo;
      return Number.isSafeInteger(v) ? v : String(v);
    };
    const parseVal = (typeId: number): unknown => {
      switch (typeId) {
        case 0:
          return null;
        case 1:
          return bytes[ptr.i++] !== 0;
        case 2:
          return dv.getInt8(ptr.i++);
        case 3: {
          const v = dv.getInt16(ptr.i, false);
          ptr.i += 2;
          return v;
        }
        case 4: {
          const v = dv.getInt32(ptr.i, false);
          ptr.i += 4;
          return v;
        }
        case 5: {
          const v = readI64(ptr.i);
          ptr.i += 8;
          return v;
        }
        case 6: {
          const v = dv.getFloat32(ptr.i, false);
          ptr.i += 4;
          return Math.round(v * 10000) / 10000;
        }
        case 7: {
          const v = dv.getFloat64(ptr.i, false);
          ptr.i += 8;
          return Math.round(v * 10000) / 10000;
        }
        case 8: {
          const l = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          return readStr(l);
        }
        case 9: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: boolean[] = [];
          for (let k = 0; k < n && ptr.i < bytes.length; k++) a.push(bytes[ptr.i++] !== 0);
          return a;
        }
        case 10: {
          const n = dv.getInt32(ptr.i, false);
          ptr.i += 4;
          if (n < 0 || ptr.i + n > bytes.length) {
            ptr.i = bytes.length;
            return null;
          }
          const sub = bytes.subarray(ptr.i, ptr.i + n);
          ptr.i += n;
          if (n > 2 && sub[0] === 0x12) {
            const nested = decodeSFSObjectSync(sub);
            if (nested) return nested;
          }
          const s = utf8Dec ? utf8Dec.decode(sub) : '';
          if (s.trim().startsWith('{') || s.trim().startsWith('[')) {
            try {
              return JSON.parse(s);
            } catch {
              // ignore
            }
          }
          return `<bytes:${n}>`;
        }
        case 11: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: number[] = [];
          for (let k = 0; k < n && ptr.i + 2 <= bytes.length; k++) {
            a.push(dv.getInt16(ptr.i, false));
            ptr.i += 2;
          }
          return a;
        }
        case 12: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: number[] = [];
          for (let k = 0; k < n && ptr.i + 4 <= bytes.length; k++) {
            a.push(dv.getInt32(ptr.i, false));
            ptr.i += 4;
          }
          return a;
        }
        case 13: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: Array<number | string> = [];
          for (let k = 0; k < n && ptr.i + 8 <= bytes.length; k++) {
            a.push(readI64(ptr.i));
            ptr.i += 8;
          }
          return a;
        }
        case 14: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: number[] = [];
          for (let k = 0; k < n && ptr.i + 4 <= bytes.length; k++) {
            a.push(Math.round(dv.getFloat32(ptr.i, false) * 10000) / 10000);
            ptr.i += 4;
          }
          return a;
        }
        case 15: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: number[] = [];
          for (let k = 0; k < n && ptr.i + 8 <= bytes.length; k++) {
            a.push(Math.round(dv.getFloat64(ptr.i, false) * 10000) / 10000);
            ptr.i += 8;
          }
          return a;
        }
        case 16: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: string[] = [];
          for (let k = 0; k < n && ptr.i + 2 <= bytes.length; k++) {
            const l = dv.getUint16(ptr.i, false);
            ptr.i += 2;
            a.push(readStr(l));
          }
          return a;
        }
        case 17: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const a: unknown[] = [];
          for (let k = 0; k < n && ptr.i < bytes.length; k++) {
            const et = bytes[ptr.i++];
            a.push(parseVal(et));
          }
          return a;
        }
        case 18: {
          const n = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          const o: Record<string, unknown> = {};
          for (let k = 0; k < n && ptr.i + 2 <= bytes.length; k++) {
            const kl = dv.getUint16(ptr.i, false);
            ptr.i += 2;
            const key = readStr(kl);
            if (ptr.i >= bytes.length) break;
            const vt = bytes[ptr.i++];
            o[key] = parseVal(vt);
          }
          return o;
        }
        case 19: {
          const l = dv.getUint16(ptr.i, false);
          ptr.i += 2;
          return readStr(l);
        }
        case 20: {
          const l = dv.getInt32(ptr.i, false);
          ptr.i += 4;
          return l > 0 ? readStr(l) : '';
        }
        default:
          throw new Error('SFS');
      }
    };
    const res = parseVal(18);
    return res && typeof res === 'object' && !Array.isArray(res) ? (res as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

export function decodeMsgPack(bytes: Uint8Array): unknown {
  let offset = 0;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const readU64 = (signed: boolean) => {
    const hi = signed ? view.getInt32(offset) : view.getUint32(offset);
    const lo = view.getUint32(offset + 4);
    offset += 8;
    const val = hi * 4294967296 + lo;
    return Number.isSafeInteger(val) ? val : String(val);
  };
  const skipBytes = (len: number) => {
    if (len < 0 || offset + len > bytes.length) throw new Error('EOF');
    offset += len;
    return `<ext:${len}>`;
  };
  const readStr = (len: number) => {
    if (len < 0 || offset + len > bytes.length) throw new Error('EOF');
    const sub = bytes.subarray(offset, offset + len);
    offset += len;
    if (utf8Dec) return utf8Dec.decode(sub);
    let s = '';
    for (let i = 0; i < sub.length; i += 32768) {
      s += String.fromCharCode(...Array.from(sub.subarray(i, Math.min(sub.length, i + 32768))));
    }
    return s;
  };
  const readBin = (len: number) => {
    if (len < 0 || offset + len > bytes.length) throw new Error('EOF');
    const sub = bytes.subarray(offset, offset + len);
    offset += len;
    return utf8Dec ? cleanReadable(utf8Dec.decode(sub)) : '';
  };
  const readArray = (len: number, d: number): unknown[] => {
    if (len > 4096) throw new Error('Limit');
    const arr: unknown[] = [];
    for (let i = 0; i < len; i++) arr.push(read(d));
    return arr;
  };
  const readMap = (len: number, d: number): Record<string, unknown> => {
    if (len > 4096) throw new Error('Limit');
    const obj: Record<string, unknown> = {};
    for (let i = 0; i < len; i++) {
      const k = read(d);
      obj[String(k)] = read(d);
    }
    return obj;
  };
  const read = (depth: number): unknown => {
    if (offset >= bytes.length || depth > 16) throw new Error('EOF');
    const d = depth + 1;
    const b = bytes[offset++];
    if (b <= 0x7f) return b;
    if (b >= 0xe0) return b - 256;
    if ((b & 0xf0) === 0x80) return readMap(b & 0x0f, d);
    if ((b & 0xf0) === 0x90) return readArray(b & 0x0f, d);
    if ((b & 0xe0) === 0xa0) return readStr(b & 0x1f);
    switch (b) {
      case 0xc0:
        return null;
      case 0xc2:
        return false;
      case 0xc3:
        return true;
      case 0xc4:
        return readBin(bytes[offset++]);
      case 0xc5: {
        const l = view.getUint16(offset);
        offset += 2;
        return readBin(l);
      }
      case 0xc6: {
        const l = view.getUint32(offset);
        offset += 4;
        return readBin(l);
      }
      case 0xc7: {
        const l = bytes[offset++];
        offset += 1;
        return skipBytes(l);
      }
      case 0xc8: {
        const l = view.getUint16(offset);
        offset += 3;
        return skipBytes(l);
      }
      case 0xc9: {
        const l = view.getUint32(offset);
        offset += 5;
        return skipBytes(l);
      }
      case 0xca: {
        const v = view.getFloat32(offset);
        offset += 4;
        return Number(v.toFixed(6));
      }
      case 0xcb: {
        const v = view.getFloat64(offset);
        offset += 8;
        return v;
      }
      case 0xcc:
        return bytes[offset++];
      case 0xcd: {
        const v = view.getUint16(offset);
        offset += 2;
        return v;
      }
      case 0xce: {
        const v = view.getUint32(offset);
        offset += 4;
        return v;
      }
      case 0xcf:
        return readU64(false);
      case 0xd0: {
        const v = view.getInt8(offset);
        offset += 1;
        return v;
      }
      case 0xd1: {
        const v = view.getInt16(offset);
        offset += 2;
        return v;
      }
      case 0xd2: {
        const v = view.getInt32(offset);
        offset += 4;
        return v;
      }
      case 0xd3:
        return readU64(true);
      case 0xd4:
        return skipBytes(2);
      case 0xd5:
        return skipBytes(3);
      case 0xd6:
        return skipBytes(5);
      case 0xd7:
        return skipBytes(9);
      case 0xd8:
        return skipBytes(17);
      case 0xd9:
        return readStr(bytes[offset++]);
      case 0xda: {
        const l = view.getUint16(offset);
        offset += 2;
        return readStr(l);
      }
      case 0xdb: {
        const l = view.getUint32(offset);
        offset += 4;
        return readStr(l);
      }
      case 0xdc: {
        const l = view.getUint16(offset);
        offset += 2;
        return readArray(l, d);
      }
      case 0xdd: {
        const l = view.getUint32(offset);
        offset += 4;
        return readArray(l, d);
      }
      case 0xde: {
        const l = view.getUint16(offset);
        offset += 2;
        return readMap(l, d);
      }
      case 0xdf: {
        const l = view.getUint32(offset);
        offset += 4;
        return readMap(l, d);
      }
      default:
        throw new Error('Unsupported');
    }
  };
  const val = read(0);
  if (offset !== bytes.length) throw new Error('Trailing');
  return val;
}

export function decodeProtobufSync(bytes: Uint8Array, depth = 0): Record<string, unknown> | null {
  try {
    if (!bytes || bytes.length < 2 || depth > 4) return null;
    const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    let o = 0;
    const end = bytes.length;
    const readVi = (): number | string | null => {
      let lo = 0;
      let hi = 0;
      let shift = 0;
      for (let c = 0; c < 10; c++) {
        if (o >= end) return null;
        const b = bytes[o++];
        if (shift < 28) lo |= (b & 0x7f) << shift;
        else hi |= (b & 0x7f) << (shift - 28);
        if ((b & 0x80) === 0) {
          if (hi === 0) return lo >>> 0;
          const big = hi * 268435456 + (lo >>> 0);
          return Number.isSafeInteger(big) ? big : String(big);
        }
        shift += 7;
      }
      return null;
    };
    const out: Record<string, unknown> = {};
    let count = 0;
    let goodStrOrFloat = 0;
    while (o < end && count < 64) {
      const tag = readVi();
      if (typeof tag !== 'number' || tag <= 0) return null;
      const wt = tag & 7;
      const fn = tag >>> 3;
      if (fn <= 0 || fn > 50000) return null;
      const key = `f${fn}`;
      let val: unknown;
      if (wt === 0) {
        val = readVi();
        if (val === null) return null;
      } else if (wt === 1) {
        if (o + 8 > end) return null;
        const f64 = dv.getFloat64(o, true);
        o += 8;
        if (Number.isFinite(f64) && (f64 === 0 || (Math.abs(f64) >= 1e-5 && Math.abs(f64) < 1e9))) {
          val = Math.round(f64 * 100000) / 100000;
          goodStrOrFloat++;
        } else {
          val = '<i64>';
        }
      } else if (wt === 2) {
        const len = readVi();
        if (typeof len !== 'number' || len < 0 || o + len > end) return null;
        const sub = bytes.subarray(o, o + len);
        o += len;
        if (len === 0) {
          val = '';
        } else {
          const nested = len >= 3 ? decodeProtobufSync(sub, depth + 1) : null;
          if (nested) {
            val = nested;
            goodStrOrFloat++;
          } else {
            const rawS = utf8Dec ? utf8Dec.decode(sub) : '';
            const cl = cleanReadable(rawS);
            const ratio = rawS.length ? cl.replace(/\s/g, '').length / rawS.length : 0;
            if (cl && ratio >= 0.72) {
              if (cl.startsWith('{') || cl.startsWith('[')) {
                try {
                  val = JSON.parse(cl);
                } catch {
                  val = cl;
                }
              } else {
                val = cl;
              }
              goodStrOrFloat++;
            } else {
              val = `<bytes:${len}>`;
            }
          }
        }
      } else if (wt === 5) {
        if (o + 4 > end) return null;
        const f32 = dv.getFloat32(o, true);
        o += 4;
        val =
          Number.isFinite(f32) && (f32 === 0 || (Math.abs(f32) >= 1e-5 && Math.abs(f32) < 1e8))
            ? Math.round(f32 * 10000) / 10000
            : dv.getInt32(o - 4, true);
      } else {
        return null;
      }
      if (Object.prototype.hasOwnProperty.call(out, key)) {
        if (Array.isArray(out[key])) (out[key] as unknown[]).push(val);
        else out[key] = [out[key], val];
      } else {
        out[key] = val;
      }
      count++;
    }
    if (o !== end || count === 0 || (depth === 0 && goodStrOrFloat === 0 && count < 2)) return null;
    return out;
  } catch {
    return null;
  }
}

export function tryDecodeStringExtras(str: string): { text: string; kind: string } {
  const trimmed = str.trim();
  if (!trimmed) return { text: '', kind: 'TEXT' };

  if (/^\d{1,3}\[/.test(trimmed) || /^\d{1,3}\{/.test(trimmed) || /^\d{1,4}-\[/.test(trimmed)) {
    return { text: trimmed, kind: 'SIO' };
  }

  if (trimmed.length >= 8 && trimmed.length % 4 === 0 && /^[A-Za-z0-9+/]+=*$/.test(trimmed)) {
    try {
      const binStr = atob(trimmed);
      const bytes = new Uint8Array(binStr.length);
      for (let i = 0; i < binStr.length; i++) bytes[i] = binStr.charCodeAt(i);
      const decoded = utf8Dec ? utf8Dec.decode(bytes) : binStr;
      const cleaned = cleanReadable(decoded);
      if (cleaned && cleaned.length >= 2 && (cleaned.startsWith('{') || cleaned.startsWith('[') || /^[\x20-\x7E\u0980-\u09FF]+$/.test(cleaned))) {
        return { text: cleaned, kind: 'B64' };
      }
    } catch {
      // ignore invalid base64
    }
  }

  if (trimmed.includes('%7B') || trimmed.includes('%22')) {
    try {
      return { text: decodeURIComponent(trimmed), kind: 'URL' };
    } catch {
      // ignore
    }
  }

  if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
    return { text: trimmed, kind: 'JSON' };
  }

  return { text: cleanReadable(trimmed) || trimmed, kind: 'TEXT' };
}

export function decodeBytesSync(bytes: Uint8Array): DecodedResult {
  if (!bytes || !bytes.length) return { text: '', kind: 'BIN', compressed: false };

  if ((bytes[0] & 0x80) !== 0 && bytes.length >= 4) {
    const isCompressed = (bytes[0] & 0x20) !== 0;
    const isBigSized = (bytes[0] & 0x08) !== 0;
    const hdrLen = isBigSized ? 5 : 3;
    if (bytes.length > hdrLen) {
      const body = bytes.subarray(hdrLen);
      if (isCompressed || (body.length > 2 && body[0] === 0x78)) {
        return { text: '', kind: 'SFS2X-Z', compressed: 'deflate', bytes: body };
      }
      if (body[0] === 0x12) {
        const sfs = decodeSFSObjectSync(body);
        if (sfs && typeof sfs === 'object') return { text: JSON.stringify(sfs), kind: 'SFS2X', compressed: false };
      }
    }
  }
  if (bytes.length >= 3 && bytes[0] === 0x12) {
    const sfs = decodeSFSObjectSync(bytes);
    if (sfs && typeof sfs === 'object') return { text: JSON.stringify(sfs), kind: 'SFS2X', compressed: false };
  }

  if (bytes.length >= 2 && bytes[0] === 0x1f && bytes[1] === 0x8b) {
    return { text: '', kind: 'GZIP', compressed: 'gzip', bytes };
  }
  if (bytes.length >= 2 && bytes[0] === 0x78 && (bytes[1] === 0x9c || bytes[1] === 0xda || bytes[1] === 0x01 || bytes[1] === 0x5e)) {
    return { text: '', kind: 'ZLIB', compressed: 'deflate', bytes };
  }

  if (bytes[0] !== 0x7b && bytes[0] !== 0x5b) {
    try {
      const mp = decodeMsgPack(bytes);
      if (mp !== null && typeof mp === 'object') {
        return { text: JSON.stringify(mp), kind: 'MSGPACK', compressed: false };
      }
    } catch {
      // ignore
    }
  }

  const rawUtf8 = utf8Dec ? utf8Dec.decode(bytes) : '';
  const trimmedUtf8 = rawUtf8.trim();
  if (trimmedUtf8.startsWith('{') || trimmedUtf8.startsWith('[')) {
    try {
      JSON.parse(trimmedUtf8);
      return { text: trimmedUtf8, kind: 'JSON', compressed: false };
    } catch {
      // ignore
    }
  }

  if (bytes.length >= 4 && bytes[0] !== 0x7b && bytes[0] !== 0x5b) {
    let jsonOff = -1;
    for (let i = 1; i < Math.min(bytes.length, 16); i++) {
      if (bytes[i] === 0x7b || bytes[i] === 0x5b) {
        jsonOff = i;
        break;
      }
    }
    if (jsonOff > 0) {
      const subS = (utf8Dec ? utf8Dec.decode(bytes.subarray(jsonOff)) : '').trim();
      if (subS.startsWith('{') || subS.startsWith('[')) {
        try {
          JSON.parse(subS);
          return { text: subS, kind: 'BIN→JSON', compressed: false };
        } catch {
          // ignore
        }
      }
    }
    const pb = decodeProtobufSync(bytes, 0);
    if (pb) {
      return { text: JSON.stringify(pb), kind: 'PROTOBUF', compressed: false };
    }
  }

  const cleaned = cleanReadable(rawUtf8);
  const printableRatio = rawUtf8.length ? cleaned.replace(/\s/g, '').length / rawUtf8.length : 0;
  if (cleaned && (cleaned.includes('{') || cleaned.includes('[') || printableRatio > 0.35)) {
    const extra = tryDecodeStringExtras(cleaned);
    return { text: extra.text, kind: extra.kind === 'JSON' ? 'BIN→JSON' : 'BIN→UTF8', compressed: false };
  }

  return { text: (cleaned ? `${cleaned} | ` : '') + `HEX: ${toHex(bytes, 48)}`, kind: 'HEX', compressed: false };
}

export async function decompressBytesIfNeeded(decoded: DecodedResult): Promise<DecodedResult> {
  if (!decoded.compressed || !decoded.bytes || typeof DecompressionStream === 'undefined') {
    return decoded;
  }
  const candidates: Array<'gzip' | 'deflate' | 'deflate-raw'> =
    decoded.compressed === 'gzip' ? ['gzip'] : ['deflate', 'deflate-raw'];
  for (const algo of candidates) {
    try {
      const ds = new DecompressionStream(algo);
      const copy = new Uint8Array(decoded.bytes);
      const stream = new Blob([copy]).stream().pipeThrough(ds);
      const buf = await new Response(stream).arrayBuffer();
      const outBytes = new Uint8Array(buf);
      const next = decodeBytesSync(outBytes);
      return {
        ...next,
        kind: `${algo}→${next.kind}`,
      };
    } catch {
      // try next algorithm
    }
  }
  return decoded;
}

export function sliceBalancedJsonOuter(str: string, startIdx: number): string | null {
  if (!str || startIdx < 0 || startIdx >= str.length) return null;
  const openCh = str[startIdx];
  if (openCh !== '{' && openCh !== '[') return null;
  let depth = 0;
  let inStr = false;
  let esc = false;
  for (let i = startIdx; i < str.length; i++) {
    const ch = str[i];
    if (esc) {
      esc = false;
      continue;
    }
    if (inStr) {
      if (ch === '\\') esc = true;
      else if (ch === '"') inStr = false;
      continue;
    }
    if (ch === '"') {
      inStr = true;
      continue;
    }
    if (ch === '{' || ch === '[') depth++;
    else if (ch === '}' || ch === ']') {
      depth--;
      if (depth === 0) return str.slice(startIdx, i + 1);
      if (depth < 0) return null;
    }
  }
  return null;
}

export function extractJsonPayload(str: string, skipCompact = false): ExtractedJsonPayload | null {
  if (!str) return null;
  const rawStr = String(str);
  const segments = rawStr.includes('\x1e')
    ? rawStr.split('\x1e').map((s) => s.trim()).filter(Boolean)
    : [rawStr.trim()];
  for (let si = 0; si < segments.length; si++) {
    const trimmed = segments[si];
    if (!trimmed) continue;
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
      try {
        const parsed = JSON.parse(trimmed);
        return { jsonText: trimmed, parsed, compact: skipCompact ? '' : JSON.stringify(parsed) };
      } catch {
        const bal = sliceBalancedJsonOuter(trimmed, 0);
        if (bal && bal !== trimmed) {
          try {
            const parsed = JSON.parse(bal);
            return { jsonText: bal, parsed, compact: skipCompact ? '' : JSON.stringify(parsed) };
          } catch {
            // ignore
          }
        }
      }
    }
    const idxObj = trimmed.indexOf('{');
    const idxArr = trimmed.indexOf('[');
    const candidates = [idxObj, idxArr].filter((i) => i >= 0).sort((a, b) => a - b);
    for (let i = 0; i < candidates.length; i++) {
      const sub = trimmed.slice(candidates[i]).trim();
      try {
        const parsed = JSON.parse(sub);
        return { jsonText: sub, parsed, compact: skipCompact ? '' : JSON.stringify(parsed) };
      } catch {
        const bal = sliceBalancedJsonOuter(sub, 0);
        if (bal) {
          try {
            const parsed = JSON.parse(bal);
            return { jsonText: bal, parsed, compact: skipCompact ? '' : JSON.stringify(parsed) };
          } catch {
            // ignore
          }
        }
      }
    }
  }
  return null;
}

export function unwrapNestedJson(val: unknown, depth = 0): unknown {
  if (depth > 4 || val == null) return val;
  if (typeof val === 'string') {
    const s = val.trim();
    if (s.length >= 2 && s.length <= 4000 && ((s.startsWith('{') && s.endsWith('}')) || (s.startsWith('[') && s.endsWith(']')))) {
      try {
        return unwrapNestedJson(JSON.parse(s), depth + 1);
      } catch {
        return val;
      }
    }
    return val;
  }
  if (Array.isArray(val)) return val.map((it) => unwrapNestedJson(it, depth + 1));
  if (typeof val === 'object') {
    const out: Record<string, unknown> = {};
    for (const k of Object.keys(val as Record<string, unknown>)) {
      out[k] = unwrapNestedJson((val as Record<string, unknown>)[k], depth + 1);
    }
    return out;
  }
  return val;
}

function resolveKey(obj: Record<string, unknown>, key: string, caseSensitive: boolean): string | undefined {
  if (Object.prototype.hasOwnProperty.call(obj, key)) return key;
  if (caseSensitive) return undefined;
  const lk = key.toLowerCase();
  for (const k of Object.keys(obj)) {
    if (k.toLowerCase() === lk) return k;
  }
  return undefined;
}

export function findKeyDeep(obj: unknown, key: string, caseSensitive = false): unknown {
  if (!obj || typeof obj !== 'object') return undefined;
  if (Array.isArray(obj)) {
    for (let i = 0; i < obj.length; i++) {
      const found = findKeyDeep(obj[i], key, caseSensitive);
      if (found !== undefined) return found;
    }
    return undefined;
  }
  const rec = obj as Record<string, unknown>;
  const rk = resolveKey(rec, key, caseSensitive);
  if (rk !== undefined) return rec[rk];
  for (const k of Object.keys(rec)) {
    const found = findKeyDeep(rec[k], key, caseSensitive);
    if (found !== undefined) return found;
  }
  return undefined;
}

export function parseNumLikeOuter(v: unknown): number {
  if (typeof v === 'number') return Number.isFinite(v) ? v : NaN;
  if (typeof v !== 'string') return NaN;
  let raw = v.trim().replace(/^["']|["']$/g, '').trim().replace(/^[x×]/i, '').trim().replace(/\s*[x×%]$/i, '').trim();
  if (!raw) return NaN;
  if (raw.includes(',') && !raw.includes('.')) {
    raw = /^\d+,\d{1,2}$/.test(raw) ? raw.replace(',', '.') : raw.replace(/,/g, '');
  } else {
    raw = raw.replace(/,/g, '');
  }
  if (!raw || !/^[+-]?(?:\d+(?:\.\d+)?|\.\d+)$/.test(raw)) return NaN;
  const n = parseFloat(raw);
  return Number.isFinite(n) ? n : NaN;
}

export function lookupJsonPath(parsed: unknown, path: string, caseSensitive = false): unknown {
  if (parsed == null || !path) return undefined;
  const parts = path.replace(/^\$\.?/, '').replace(/\[(\d+)\]/g, '.$1').split('.').filter(Boolean);
  let cur: unknown = parsed;
  for (let i = 0; i < parts.length; i++) {
    if (cur == null || typeof cur !== 'object') {
      cur = undefined;
      break;
    }
    if (Array.isArray(cur)) {
      const idx = /^\d+$/.test(parts[i]) ? Number(parts[i]) : -1;
      cur = idx >= 0 && idx < cur.length ? cur[idx] : undefined;
    } else {
      const rec = cur as Record<string, unknown>;
      const rk = resolveKey(rec, parts[i], caseSensitive);
      cur = rk !== undefined ? rec[rk] : undefined;
    }
  }
  if (cur !== undefined) return cur;
  if (parts.length === 1) {
    const deep = findKeyDeep(parsed, parts[0], caseSensitive);
    if (deep !== undefined) return deep;
    if (Array.isArray(parsed) && parsed.length >= 2 && typeof parsed[0] === 'string' && parsed[0].toLowerCase() === parts[0].toLowerCase()) {
      return parsed[1];
    }
    if (
      typeof parsed === 'object' &&
      !Array.isArray(parsed) &&
      typeof (parsed as Record<string, unknown>).target === 'string' &&
      String((parsed as Record<string, unknown>).target).toLowerCase() === parts[0].toLowerCase() &&
      Array.isArray((parsed as Record<string, unknown>).arguments)
    ) {
      const args = (parsed as Record<string, unknown>).arguments as unknown[];
      if (typeof args[0] === 'number' || typeof args[0] === 'string') return args[0];
    }
  }
  return undefined;
}

type JsonPathToken =
  | { kind: 'child'; key: string }
  | { kind: 'recursive'; key: string }
  | { kind: 'wildcard' }
  | { kind: 'index'; index: number };

function tokenizeJsonPath(expr: string): JsonPathToken[] {
  let s = String(expr || '').trim();
  if (s.startsWith('$')) s = s.slice(1);
  const tokens: JsonPathToken[] = [];
  let pos = 0;
  const isIdCh = (cc: number) =>
    (cc >= 48 && cc <= 57) || (cc >= 65 && cc <= 90) || (cc >= 97 && cc <= 122) || cc === 95 || cc === 42 || cc === 45;
  while (pos < s.length) {
    if (s[pos] === '.' && s[pos + 1] === '.') {
      pos += 2;
      const st = pos;
      while (pos < s.length && isIdCh(s.charCodeAt(pos))) pos++;
      if (pos === st) return [];
      tokens.push({ kind: 'recursive', key: s.slice(st, pos) });
    } else if (s[pos] === '.') {
      pos += 1;
      const st = pos;
      while (pos < s.length && isIdCh(s.charCodeAt(pos))) pos++;
      if (pos === st) return [];
      const k = s.slice(st, pos);
      tokens.push(k === '*' ? { kind: 'wildcard' } : { kind: 'child', key: k });
    } else if (s[pos] === '[') {
      const endBr = s.indexOf(']', pos + 1);
      if (endBr === -1) return [];
      const inner = s.slice(pos + 1, endBr).trim();
      if (inner === '*') {
        tokens.push({ kind: 'wildcard' });
      } else if ((inner.startsWith('"') && inner.endsWith('"')) || (inner.startsWith("'") && inner.endsWith("'"))) {
        tokens.push({ kind: 'child', key: inner.slice(1, -1) });
      } else {
        const n = parseInt(inner, 10);
        if (Number.isNaN(n)) return [];
        tokens.push({ kind: 'index', index: n });
      }
      pos = endBr + 1;
    } else {
      return [];
    }
  }
  return tokens;
}

function walkJsonPathRec(node: unknown, targetKey: string, out: unknown[]): void {
  if (Array.isArray(node)) {
    for (let i = 0; i < node.length; i++) walkJsonPathRec(node[i], targetKey, out);
  } else if (node !== null && typeof node === 'object') {
    const rec = node as Record<string, unknown>;
    for (const k of Object.keys(rec)) {
      if (targetKey === '*' || k === targetKey) out.push(rec[k]);
      walkJsonPathRec(rec[k], targetKey, out);
    }
  }
}

export function evalJsonPath(data: unknown, expr: string): unknown[] {
  const tokens = tokenizeJsonPath(expr);
  if (!tokens.length && String(expr || '').trim() !== '$') return [];
  let current: unknown[] = [data];
  for (let t = 0; t < tokens.length; t++) {
    const tok = tokens[t];
    const nextVals: unknown[] = [];
    if (tok.kind === 'child') {
      for (const nd of current) {
        if (nd !== null && typeof nd === 'object' && !Array.isArray(nd) && Object.prototype.hasOwnProperty.call(nd, tok.key)) {
          nextVals.push((nd as Record<string, unknown>)[tok.key]);
        }
      }
    } else if (tok.kind === 'index') {
      for (const nd of current) {
        if (Array.isArray(nd)) {
          const idx = tok.index < 0 ? nd.length + tok.index : tok.index;
          if (idx >= 0 && idx < nd.length) nextVals.push(nd[idx]);
        }
      }
    } else if (tok.kind === 'wildcard') {
      for (const nd of current) {
        if (Array.isArray(nd)) nextVals.push(...nd);
        else if (nd !== null && typeof nd === 'object') {
          const rec = nd as Record<string, unknown>;
          for (const k of Object.keys(rec)) nextVals.push(rec[k]);
        }
      }
    } else if (tok.kind === 'recursive') {
      for (const nd of current) walkJsonPathRec(nd, tok.key, nextVals);
    }
    current = nextVals;
    if (!current.length) break;
  }
  return current;
}

export function jsonValuesMatch(haystack: unknown, needle: unknown, caseSensitive = false, depth = 0): boolean {
  if (depth > 8) return false;
  if (needle === haystack) return true;
  if (needle == null || haystack == null) return needle === haystack;
  if (typeof needle === 'string' && typeof haystack === 'string') {
    if (caseSensitive ? haystack === needle : haystack.toLowerCase() === needle.toLowerCase()) return true;
    const nh = parseNumLikeOuter(haystack);
    const nn = parseNumLikeOuter(needle);
    return !Number.isNaN(nh) && !Number.isNaN(nn) && nh === nn;
  }
  if (typeof needle !== 'object') {
    if (String(haystack) === String(needle)) return true;
    const nh = parseNumLikeOuter(haystack);
    const nn = parseNumLikeOuter(needle);
    return !Number.isNaN(nh) && !Number.isNaN(nn) && nh === nn;
  }
  if (typeof haystack !== 'object') {
    if (typeof haystack === 'string' && depth < 6) {
      const st = haystack.trim();
      if (st.length >= 2 && st.length <= 4000 && ((st[0] === '{' && st[st.length - 1] === '}') || (st[0] === '[' && st[st.length - 1] === ']'))) {
        try {
          return jsonValuesMatch(JSON.parse(st), needle, caseSensitive, depth + 1);
        } catch {
          return false;
        }
      }
    }
    return false;
  }
  if (Array.isArray(needle)) {
    if (!Array.isArray(haystack)) return false;
    return needle.every((nItem) => haystack.some((hItem) => jsonValuesMatch(hItem, nItem, caseSensitive, depth + 1)));
  }
  if (Array.isArray(haystack)) {
    return haystack.some((hItem) => jsonValuesMatch(hItem, needle, caseSensitive, depth + 1));
  }
  const nRec = needle as Record<string, unknown>;
  const hRec = haystack as Record<string, unknown>;
  const nKeys = Object.keys(nRec);
  let allDirectMatch = nKeys.length > 0;
  for (const k of nKeys) {
    const rk = resolveKey(hRec, k, caseSensitive);
    if (rk === undefined || !jsonValuesMatch(hRec[rk], nRec[k], caseSensitive, depth + 1)) {
      allDirectMatch = false;
      break;
    }
  }
  if (allDirectMatch) return true;
  for (const k of Object.keys(hRec)) {
    const v = hRec[k];
    if (v && typeof v === 'object' && jsonValuesMatch(v, needle, caseSensitive, depth + 1)) return true;
    if (typeof v === 'string' && depth < 6) {
      const st = v.trim();
      if (st.length >= 2 && st.length <= 4000 && ((st[0] === '{' && st[st.length - 1] === '}') || (st[0] === '[' && st[st.length - 1] === ']'))) {
        try {
          if (jsonValuesMatch(JSON.parse(st), needle, caseSensitive, depth + 1)) return true;
        } catch {
          // ignore
        }
      }
    }
  }
  return false;
}

export function parseTagList(rawInput: string): string[] {
  const raw = String(rawInput || '');
  const out: string[] = [];
  let cur = '';
  let braceDepth = 0;
  let bracketDepth = 0;
  let inQuote = '';
  let escaped = false;

  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (escaped) {
      cur += ch;
      escaped = false;
      continue;
    }
    if (ch === '\\' && inQuote) {
      cur += ch;
      escaped = true;
      continue;
    }
    if (inQuote) {
      if (ch === '\n' || ch === '\r') {
        inQuote = '';
        braceDepth = 0;
        bracketDepth = 0;
        const tBroken = cur.trim();
        if (tBroken) out.push(tBroken);
        cur = '';
        continue;
      }
      cur += ch;
      if (ch === inQuote) inQuote = '';
      continue;
    }
    if (ch === '"' || ch === "'") {
      inQuote = ch;
      cur += ch;
      continue;
    }
    if (ch === '{') braceDepth++;
    else if (ch === '}' && braceDepth > 0) braceDepth--;
    else if (ch === '[') bracketDepth++;
    else if (ch === ']' && bracketDepth > 0) bracketDepth--;

    if ((ch === ',' || ch === '\n' || ch === '\r') && braceDepth === 0 && bracketDepth === 0) {
      const t = cur.trim();
      if (t) out.push(t);
      cur = '';
      continue;
    }
    cur += ch;
  }
  const tail = cur.trim();
  if (tail) out.push(tail);
  return out;
}

export function compileTagEntry(
  id: string,
  label: string,
  pattern: string,
  mode: TagMatchMode,
  caseSensitive: boolean,
): CompiledTagEntry {
  const clean = pattern.replace(/,+\s*$/, '').trim();
  let tagJson: ExtractedJsonPayload | null =
    clean.startsWith('{') || clean.startsWith('[') || clean.includes('{') || clean.includes('[')
      ? extractJsonPayload(clean)
      : null;
  if (!tagJson && clean.includes(':') && mode !== 'regex' && !clean.includes('://')) {
    tagJson = extractJsonPayload(`{${clean}}`);
    if (!tagJson) {
      const normKey = clean
        .replace(/^(['"])([^'"]+)\1\s*:/, '"$2":')
        .replace(/^([a-zA-Z0-9_.-]+)\s*:/, '"$1":');
      tagJson = extractJsonPayload(`{${normKey}}`);
    }
  }
  const kvMatch = mode !== 'regex' ? clean.match(/^([\w.$\[\]]+)\s*(>=|<=|>|<|==|=)\s*(.+)$/) : null;
  const kv: KvCondition | null = kvMatch
    ? {
        path: kvMatch[1],
        op: kvMatch[2] as KvCondition['op'],
        expectedRaw: kvMatch[3],
      }
    : null;
  const unquoted =
    !clean.includes(':') &&
    ((clean.startsWith('"') && clean.endsWith('"')) || (clean.startsWith("'") && clean.endsWith("'"))) &&
    clean.length >= 4
      ? clean.slice(1, -1).trim()
      : '';
  const compactNoSpace = clean.replace(/\s+/g, '');
  let re: RegExp | null = null;
  if (mode === 'regex' && clean) {
    try {
      re = new RegExp(pattern, caseSensitive ? '' : 'i');
    } catch {
      re = null;
    }
  }

  return {
    id,
    label,
    raw: pattern,
    clean,
    mode,
    caseSensitive,
    needle: caseSensitive ? clean : clean.toLowerCase(),
    compactNoSpace: caseSensitive ? compactNoSpace : compactNoSpace.toLowerCase(),
    unquoted: caseSensitive ? unquoted : unquoted.toLowerCase(),
    tagJson,
    tagJsonCompact: tagJson ? (caseSensitive ? tagJson.compact : tagJson.compact.toLowerCase()) : '',
    kv,
    re,
  };
}

function isKvWordChar(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return (c >= 97 && c <= 122) || (c >= 65 && c <= 90) || (c >= 48 && c <= 57) || c === 95;
}

function evalKvComparison(val: unknown, op: KvCondition['op'], expectedRaw: string, caseSensitive: boolean): boolean {
  const numVal = parseNumLikeOuter(val);
  const numExp = parseNumLikeOuter(expectedRaw);
  if (op === '>=' && !Number.isNaN(numVal) && !Number.isNaN(numExp) && numVal >= numExp) return true;
  if (op === '<=' && !Number.isNaN(numVal) && !Number.isNaN(numExp) && numVal <= numExp) return true;
  if (op === '>' && !Number.isNaN(numVal) && !Number.isNaN(numExp) && numVal > numExp) return true;
  if (op === '<' && !Number.isNaN(numVal) && !Number.isNaN(numExp) && numVal < numExp) return true;
  if (op === '=' || op === '==') {
    const cleanExp = expectedRaw.replace(/^["']|["']$/g, '');
    if (caseSensitive ? String(val) === cleanExp : String(val).toLowerCase() === cleanExp.toLowerCase()) return true;
    if (!Number.isNaN(numVal) && !Number.isNaN(numExp) && numVal === numExp) return true;
  }
  return false;
}

function evalKvText(txt: string, path: string, op: KvCondition['op'], expectedRaw: string, caseSensitive: boolean): boolean {
  const pkRaw = path.split('.').pop() || path;
  const pk = caseSensitive ? pkRaw : pkRaw.toLowerCase();
  const s = String(txt || '');
  const lc = caseSensitive ? s : s.toLowerCase();
  let idx = lc.indexOf(pk);
  while (idx !== -1) {
    const after = idx + pk.length;
    const beforeCh = idx > 0 ? lc.charAt(idx - 1) : '';
    const c = lc.charAt(after);
    if (!isKvWordChar(beforeCh) && (c === '"' || c === "'" || c === ':' || c === '=' || c === ' ')) {
      const rest = s.slice(after, after + 48);
      let sepI = -1;
      for (let si = 0; si < rest.length; si++) {
        const ch = rest.charAt(si);
        if (ch === ':' || ch === '=') {
          sepI = si + 1;
          break;
        }
        if (ch !== '"' && ch !== "'" && ch !== ' ' && ch !== '\t') break;
      }
      if (sepI !== -1) {
        const valStr = rest.slice(sepI).trim();
        let endI = valStr.length;
        for (let vi = 0; vi < valStr.length; vi++) {
          const vc = valStr.charAt(vi);
          if (vc === ',' || vc === '}' || vc === ']' || vc === ' ' || vc === ';') {
            if (vi > 0) {
              endI = vi;
              break;
            }
          }
        }
        const tok = valStr.slice(0, endI).trim().replace(/^["']|["']$/g, '');
        if (tok && evalKvComparison(tok, op, expectedRaw, caseSensitive)) return true;
      }
    }
    idx = lc.indexOf(pk, idx + 1);
  }
  return false;
}

export interface PayloadMatchContext {
  rawText: string;
  lowerText: string;
  unescapedLower: string;
  compactLowerNoSpace: string;
  mayHaveJson: boolean;
  jsonInfo: ExtractedJsonPayload | null;
  compactJsonLower: string;
  compactJsonCS: string;
}

export function buildPayloadMatchContext(rawText: string): PayloadMatchContext {
  const lowerText = rawText.toLowerCase();
  const unescapedLower = lowerText.includes('\\"') ? lowerText.split('\\"').join('"') : '';
  const mayHaveJson = rawText.includes('{') || rawText.includes('[');
  const jsonInfo = mayHaveJson ? extractJsonPayload(rawText, false) : null;
  const compactJsonCS = jsonInfo ? jsonInfo.compact || JSON.stringify(jsonInfo.parsed) : '';
  return {
    rawText,
    lowerText,
    unescapedLower,
    compactLowerNoSpace: lowerText.replace(/\s+/g, ''),
    mayHaveJson,
    jsonInfo,
    compactJsonCS,
    compactJsonLower: compactJsonCS.toLowerCase(),
  };
}

export function testCompiledTagEntry(ent: CompiledTagEntry, ctx: PayloadMatchContext): boolean {
  if (!ent.clean) return false;

  // Support record-separator delimited frames (e.g. SignalR 0x1e)
  if (ctx.rawText.includes('\x1e')) {
    const parts = ctx.rawText.split('\x1e');
    for (const part of parts) {
      const pt = part.trim();
      if (pt && testCompiledTagEntry(ent, buildPayloadMatchContext(pt))) return true;
    }
    return false;
  }

  const cs = ent.caseSensitive;
  const hs = cs ? ctx.rawText : ctx.lowerText;
  const uHs = cs ? (ctx.rawText.includes('\\"') ? ctx.rawText.split('\\"').join('"') : '') : ctx.unescapedLower;
  const compactHs = cs ? ctx.compactJsonCS : ctx.compactJsonLower;
  const noSpaceHs = cs ? ctx.rawText.replace(/\s+/g, '') : ctx.compactLowerNoSpace;

  if (ent.mode === 'regex') {
    if (!ent.re) return false;
    return (
      ent.re.test(ctx.rawText) ||
      Boolean(ctx.jsonInfo && (ent.re.test(ctx.jsonInfo.jsonText) || ent.re.test(ctx.compactJsonCS)))
    );
  }

  if (ent.mode === 'exact') {
    const trimmedRaw = ctx.rawText.trim();
    const hTrim = hs.trim();
    if (trimmedRaw === ent.raw || trimmedRaw === ent.clean || hTrim === ent.needle) return true;
    if (ctx.jsonInfo && (ctx.jsonInfo.jsonText === ent.clean || (ent.tagJson && ctx.compactJsonCS === ent.tagJson.compact))) {
      return true;
    }
    if (ent.unquoted && hTrim === ent.unquoted) return true;
    return hs.split(/[\s,;"'{}[\]():=/]+/).some((tok) => tok === ent.needle);
  }

  // TriggerTap JSONPath support (e.g. $.round.status or $..status)
  if (ent.clean.startsWith('$.') || ent.clean.startsWith('$..') || ent.clean.startsWith('$[')) {
    if (ctx.jsonInfo) {
      return evalJsonPath(ctx.jsonInfo.parsed, ent.clean).length > 0;
    }
    return false;
  }

  // Key-value comparison support (e.g. status=ready, mult>=2.0)
  if (ent.kv) {
    let kvPathFound = false;
    if (ctx.jsonInfo) {
      const val = lookupJsonPath(ctx.jsonInfo.parsed, ent.kv.path, cs);
      if (val !== undefined) {
        kvPathFound = true;
        if (evalKvComparison(val, ent.kv.op, ent.kv.expectedRaw, cs)) return true;
      }
    }
    if (!kvPathFound && evalKvText(ctx.rawText, ent.kv.path, ent.kv.op, ent.kv.expectedRaw, cs)) {
      return true;
    }
  }

  // Deep JSON subset matching (e.g. {"status":"end"} or status:"end")
  if (ctx.jsonInfo && ent.tagJson) {
    if (jsonValuesMatch(ctx.jsonInfo.parsed, ent.tagJson.parsed, cs)) return true;
    if (ent.mode === 'json') return false;
  }

  // Fast substring, unescaped quote, compact-no-space, and compact JSON matching
  if (hs.includes(ent.needle)) return true;
  if (uHs && uHs.includes(ent.needle)) return true;
  if (ent.unquoted && (hs.includes(ent.unquoted) || (uHs && uHs.includes(ent.unquoted)))) return true;
  if (ent.compactNoSpace && noSpaceHs.includes(ent.compactNoSpace)) return true;
  if (ctx.jsonInfo) {
    if (compactHs.includes(ent.needle)) return true;
    if (ent.compactNoSpace && compactHs.includes(ent.compactNoSpace)) return true;
    if (ent.tagJsonCompact && compactHs.includes(ent.tagJsonCompact)) return true;
  }
  return false;
}

export function matchPayload(rawText: string, entries: CompiledTagEntry[]): CompiledTagEntry | null {
  if (!rawText || entries.length === 0) return null;
  const ctx = buildPayloadMatchContext(rawText);
  for (const ent of entries) {
    if (testCompiledTagEntry(ent, ctx)) return ent;
  }
  return null;
}

// --- Classifiers & Noise Filters (from TriggerTap v7.2.3) ---

export function isEndOfGameTagText(tag: string, sample = ''): boolean {
  const s = `${tag || ''} ${sample || ''}`.toLowerCase();
  if (!s.trim()) return false;
  return /\b(end\s*of\s*game|endofgame|end_of_game|game\s*over|gameover|game_over|round\s*over|roundover|round_over|finished\s*round|round\s*ended|round_end|roundend|game_end|gameend|round_finished|game_finished)\b/.test(s);
}

export function isWaitingOrBetPhaseTag(tag: string, src = ''): boolean {
  if (src === 'SMS/DOM') return true;
  const lt = String(tag || '').toLowerCase();
  if (!lt) return true;
  if (isEndOfGameTagText(lt)) return true;
  return (
    /\b(next game|waiting|waitgame|wait_game|startgame|start_game|newgame|new_game|new_round|round_start|game_start|onbetting|confirm bet|place bet|bets open|bets closed|betting|gametype|currency|balance|countdown|cancel|in play|total bets|betting_phase|bet_phase|waiting_phase)\b/.test(lt) ||
    lt.includes('"gametype"') ||
    lt.includes('"currency"') ||
    lt.includes('next game')
  );
}

export function isAnalyticsOrNoiseTag(tag: string, src = '', rawText = ''): boolean {
  const lt = String(tag || '').toLowerCase();
  if (!lt) return true;
  if (isEndOfGameTagText(lt)) return true;
  if (
    lt.includes('pointer') ||
    lt.includes('gecko') ||
    lt.includes('webkit') ||
    lt.includes('chromium') ||
    lt.includes('mozilla') ||
    lt.includes('android') ||
    lt.includes('iphone') ||
    lt.includes('windows') ||
    lt.includes('/collect') ||
    lt.includes('/analytics') ||
    lt.includes('/telemetry') ||
    lt.includes('/track') ||
    lt.includes('/metrics') ||
    lt.includes('/sentry') ||
    lt.includes('/gtag') ||
    lt.includes('/beacon') ||
    lt.includes('google-analytics') ||
    lt.includes('doubleclick') ||
    lt.includes('clarity.ms') ||
    lt.includes('hotjar')
  ) {
    return true;
  }
  if ((src === 'API-REQ' || src === 'NET-JS' || src === 'NET-CSS') && rawText) {
    const rl = String(rawText).toLowerCase();
    if (/(\/collect|\/analytics|\/telemetry|\/track|\/metrics|\/events|\/log|\/sentry|\/gtag|amplitude|mixpanel|fingerprint)/.test(rl.slice(0, 260))) {
      return true;
    }
  }
  return false;
}

export function isNetNoiseAssetUrl(url: string): boolean {
  const s = String(url || '').toLowerCase();
  if (!s || s.startsWith('data:') || s.startsWith('chrome-extension:') || s.startsWith('moz-extension:') || s.startsWith('about:')) {
    return true;
  }
  if (s.startsWith('blob:') && !/^blob:https?:\/\//.test(s)) return true;
  return /(google-analytics|googletagmanager|gtag\/js|doubleclick|facebook\.net|connect\.facebook|clarity\.ms|hotjar|sentry\.io|datadog|newrelic|amplitude|mixpanel|intercom|crisp\.chat|zendesk|favicon\.ico|manifest\.json|sw\.js|service-worker)/i.test(s);
}

export function isProofOrHashKey(key: string): boolean {
  const lk = String(key || '').trim().toLowerCase();
  if (!lk) return false;
  return (
    lk === 'hash' ||
    lk === 'roundhash' ||
    lk === 'round_hash' ||
    lk === 'serverhash' ||
    lk === 'server_hash' ||
    lk === 'clienthash' ||
    lk === 'client_hash' ||
    lk === 'gamehash' ||
    lk === 'game_hash' ||
    lk === 'txhash' ||
    lk === 'tx_hash' ||
    lk === 'blockhash' ||
    lk === 'block_hash' ||
    lk === 'seed' ||
    lk === 'serverseed' ||
    lk === 'server_seed' ||
    lk === 'clientseed' ||
    lk === 'client_seed' ||
    lk === 'nextseed' ||
    lk === 'salt' ||
    lk === 'signature' ||
    lk === 'sig' ||
    lk === 'proof' ||
    lk === 'digest' ||
    lk === 'checksum' ||
    lk === 'hmac' ||
    lk === 'merkle'
  );
}

export function isMultiplierOrVolatileKey(key: string): boolean {
  const lk = String(key || '').trim().toLowerCase();
  if (!lk) return true;
  return (
    lk === 'coef' ||
    lk === 'coeff' ||
    lk === 'coefficient' ||
    lk === 'curcoef' ||
    lk === 'currentcoef' ||
    lk === 'livecoef' ||
    lk === 'wincoef' ||
    lk === 'stopcoef' ||
    lk === 'stopcoeff' ||
    lk === 'stopcoefficient' ||
    lk === 'stop_coefficient' ||
    lk === 'multiplier' ||
    lk === 'mult' ||
    lk === 'multi' ||
    lk === 'mul' ||
    lk === 'curmultiplier' ||
    lk === 'currentmultiplier' ||
    lk === 'livemultiplier' ||
    lk === 'maxmultiplier' ||
    lk === 'payoutmultiplier' ||
    lk === 'winmultiplier' ||
    lk === 'cashoutmultiplier' ||
    lk === 'finalvalue' ||
    lk === 'crashpoint' ||
    lk === 'crash_point' ||
    lk === 'crashvalue' ||
    lk === 'crash_value' ||
    lk === 'crashcoef' ||
    lk === 'odds' ||
    lk === 'odd' ||
    lk === 'rate' ||
    lk === 'factor' ||
    lk === 'scale' ||
    lk === 'payout' ||
    lk === 'winamount' ||
    lk === 'amount' ||
    lk === 'betamount' ||
    lk === 'sum' ||
    lk === 'balance' ||
    lk === 'totalwin' ||
    lk === 'profit' ||
    lk === 'roundid' ||
    lk === 'round_id' ||
    lk === 'gameid' ||
    lk === 'game_id'
  );
}

export function isPureMultiplierTagText(tag: string): boolean {
  const s = String(tag || '').trim();
  if (!s) return true;
  return /^\d{1,5}(?:\.\d{1,4})?\s*[x×]?$/i.test(s);
}

export function isCrashLikeTagText(str: string): boolean {
  const rawLc = String(str || '').toLowerCase();
  if (!rawLc) return false;
  const lc = rawLc
    .replace(/\\*"identifier\\*"\s*:\s*"(?:\\.|[^"\\])*"/g, '')
    .replace(/\\*"channel\\*"\s*:\s*"(?:\\.|[^"\\])*"/g, '');
  return (
    /\b(finished|finishgame|finish_game|crash|crashed|oncrash|endgame|game_end|game_over|round_end|round_over|round_finish|round_settled|busted|bust|explode|flew|fly_away|flew_off|stopcoefficient|resulttime|gameresult|roundresult|cashouterror|cashoutclosed|decisionclosed|bettingclosed)\b/.test(lc) ||
    lc.includes('flew off') ||
    lc.includes('flew away') ||
    lc.includes('"gr":') ||
    lc.includes('"resulttime"') ||
    lc.includes('"status":"end"') ||
    lc.includes('"state":"end"') ||
    lc.includes('"status":"finish"') ||
    lc.includes('"newstateid":3') ||
    lc.includes('"state":3') ||
    lc.includes('"status":3') ||
    lc.includes('"won":false') ||
    lc.includes('"win":false')
  );
}

export function isPostCrashTagPattern(rawTags: string): boolean {
  const s = String(rawTags || '').toLowerCase();
  if (!s) return false;
  return /(crashx|newstateid\s*[:=]\s*3|stopcoefficient|stop_coefficient|stopcoeff|finishgame|finish_game|endgame|game_end|game_over|round_end|round_over|round_finish|roundfinish|game_finish|gamefinish|stopgame|stop_game|oncrash|onroundend|ongameend|onfinish|finalvalue|crashed|fly_away|flew_off|flew off|busted|resulttime|gameresult|roundresult|cashouterror|cashoutclosed|decisionclosed|bettingclosed|"gr"\s*:|\bgr\b\s*[:=])/.test(s);
}

export function isCashoutEventVerb(tag: string): boolean {
  const lt = String(tag || '').toLowerCase();
  return /\b(cashout|cash_out|take_win|takewin|claim_win|collect_win|my_cashout|player_cashout|bet_won|payout_success)\b/.test(lt);
}

export function normalizeStructuralPathTag(rawTag: string): string {
  let s = String(rawTag || '').trim();
  if (!s) return '';
  s = s.replace(/\s+/g, ' ');
  s = s.replace(/"([a-f0-9-]{20,})"/gi, '"<id>"');
  s = s.replace(/\b\d{10,16}\b/g, '');
  return s.trim();
}

export function sanitizeTargetLabel(v: string): string {
  const t = String(v || '').trim();
  if (!t) return '';
  const l = t.toLowerCase().replace(/\s+/g, ' ');
  if (
    l === 'bet' ||
    l === 'বাজি' ||
    l.startsWith('bet ') ||
    l.startsWith('place bet') ||
    l.includes('cancel') ||
    l.includes('বাতিল') ||
    l === 'wait' ||
    l.includes('waiting') ||
    l.includes('অপেক্ষা') ||
    l.includes('auto cash') ||
    l.includes('autocash') ||
    l.includes('auto-cash') ||
    l.includes('auto bet') ||
    l.includes('autobet') ||
    l.includes('অটো ক্যাশ')
  ) {
    return '';
  }
  return t;
}

export function extractCrashMultiplierFromPacket(rawText: string): number {
  try {
    if (rawText && (rawText.includes('{') || rawText.includes('['))) {
      const info = extractJsonPayload(rawText, true);
      if (info && info.parsed && typeof info.parsed === 'object') {
        const crashKeys = [
          'stopCoefficient',
          'stopCoeff',
          'stopCoef',
          'crashPoint',
          'crash_point',
          'crashMultiplier',
          'finalMultiplier',
          'bustPoint',
          'resultMultiplier',
        ];
        for (const k of crashKeys) {
          const v = findKeyDeep(info.parsed, k, false);
          const n = Number(v);
          if (Number.isFinite(n) && n >= 1.0 && n <= 100000) return Number(n.toFixed(2));
        }
      }
    }
    const s = String(rawText || '');
    const rx = s.match(/(?:stopCoefficient|stopCoeff|stopCoef|crashPoint|crash_point|crashMultiplier|bustPoint)["']?\s*[:=]\s*["']?(\d{1,5}(?:\.\d{1,4})?)/i);
    if (rx) {
      const n = Number(rx[1]);
      if (Number.isFinite(n) && n >= 1.0 && n <= 100000) return Number(n.toFixed(2));
    }
  } catch {
    // ignore
  }
  return 0;
}

export function computeRobustHistStats(arr: number[]): RobustHistStats {
  if (!Array.isArray(arr) || !arr.length) {
    return { median: 0, mean: 0, p10: 0, p90: 0, jitter: 0, mad: 0 };
  }
  const sorted = arr.filter((x) => typeof x === 'number' && Number.isFinite(x)).sort((a, b) => a - b);
  if (!sorted.length) {
    return { median: 0, mean: 0, p10: 0, p90: 0, jitter: 0, mad: 0 };
  }
  const mid = Math.floor(sorted.length / 2);
  const median = sorted.length % 2 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) * 0.5;
  const mean = sorted.reduce((a, b) => a + b, 0) / sorted.length;
  const p10 = sorted[Math.max(0, Math.floor((sorted.length - 1) * 0.1))];
  const p90 = sorted[Math.min(sorted.length - 1, Math.ceil((sorted.length - 1) * 0.9))];
  const absDevs = sorted.map((x) => Math.abs(x - median)).sort((a, b) => a - b);
  const madMid = Math.floor(absDevs.length / 2);
  const mad = absDevs.length % 2 ? absDevs[madMid] : (absDevs[madMid - 1] + absDevs[madMid]) * 0.5;
  const jitter = Math.round(mad > 0 ? mad * 1.4826 : (p90 - p10) * 0.5);
  return {
    median: Math.round(median),
    mean: Math.round(mean),
    p10: Math.round(p10),
    p90: Math.round(p90),
    jitter: Math.max(0, jitter),
    mad: Math.round(mad),
  };
}

export function computeHistConfidence(samples: number, jitterMs: number, maxTicks = 1): number {
  if (samples <= 0) return 0;
  const sampleScore = Math.min(45, samples * 10);
  const consistencyScore =
    jitterMs <= 80 ? 35 : jitterMs <= 200 ? 28 : jitterMs <= 450 ? 20 : jitterMs <= 900 ? 12 : 6;
  const singleTickBonus = maxTicks <= 1 ? 20 : 0;
  return Math.max(10, Math.min(99, Math.round(sampleScore + consistencyScore + singleTickBonus)));
}

// --- TriggerTap Crash File Analyzer (exact browser-local byte analysis) ---

export function analyzeCrashFileBytes(fileName: string, fileSize: number, bytes: Uint8Array): TriggerTapFileAnalysis {
  const sampleBytes = bytes.length > 512_000 ? bytes.subarray(0, 512_000) : bytes;
  const decoded = new TextDecoder('utf-8', { fatal: false }).decode(sampleBytes);
  const printable = decoded.replace(/\u0000/g, ' ').replace(/[^\x09\x0A\x0D\x20-\x7E\u00A0-\uFFFF]/g, ' ');
  const runs = printable.match(/[A-Za-z0-9_$./:+?=&%{}[\]"' -]{4,}/g) || [];
  const text = runs.join('\n');
  const lower = text.toLowerCase();
  const hasAnyTerm = (arr: string[]) => arr.filter((x) => lower.indexOf(x.toLowerCase()) !== -1);

  const certTerms = hasAnyTerm(['x.509', 'root ca', 'certificate', 'huawei cbg']);
  const crashTerms = hasAnyTerm([
    'crash',
    'multiplier',
    'cashout',
    'cash_out',
    'roundid',
    'round_id',
    'server_seed',
    'client_seed',
    'nonce',
    'payout',
    'game_result',
  ]);
  const jsonTerms = hasAnyTerm(['"result"', '"multiplier"', '"round"', '"payout"', '"crashpoint"']);
  const hashLike = (text.match(/\b[a-f0-9]{32,128}\b/gi) || []).filter((x) => /^[a-f0-9]+$/i.test(x));
  const multiplierMatches = Array.from(text.matchAll(/\b(?:\d{1,5}(?:\.\d{1,6})?)\s*[xX]\b/g)).map((m) =>
    m[0].replace(/\s+/g, ''),
  );
  const numberSamples = Array.from(new Set(text.match(/\b\d{1,5}\.\d{1,6}\b/g) || [])).slice(0, 30);

  let likelyJson = false;
  let jsonKeys: string[] = [];
  if (bytes.length <= 2 * 1024 * 1024) {
    try {
      const fullDecoded = bytes.length === sampleBytes.length ? decoded : new TextDecoder('utf-8', { fatal: false }).decode(bytes);
      const parsed = JSON.parse(fullDecoded);
      likelyJson = true;
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        jsonKeys = Object.keys(parsed).slice(0, 14);
      } else if (Array.isArray(parsed)) {
        jsonKeys = [`Array(${parsed.length})`];
      }
    } catch {
      likelyJson = false;
    }
  }

  let printableCount = 0;
  const pctLen = Math.min(bytes.length, 262_144);
  for (let bi = 0; bi < pctLen; bi++) {
    const b = bytes[bi];
    if (b === 9 || b === 10 || b === 13 || (b >= 32 && b <= 126)) printableCount += 1;
  }
  const percent = pctLen ? Math.round((printableCount / pctLen) * 1000) / 10 : 0;

  let verdict = '';
  if (certTerms.length && !crashTerms.length && !jsonTerms.length) {
    verdict = 'সার্টিফিকেট-সংক্রান্ত তথ্য পাওয়া গেছে; Crash result বা prediction-এর নির্ভরযোগ্য রেকর্ড শনাক্ত হয়নি।';
  } else if (crashTerms.length || jsonTerms.length || multiplierMatches.length) {
    verdict =
      'কিছু প্রাসঙ্গিক শব্দ/সংখ্যা পাওয়া গেছে। এগুলোকে Crash result বা prediction হিসেবে নিশ্চিত করার মতো প্রমাণ নয়; প্রেক্ষাপট যাচাই করুন।';
  } else {
    verdict = 'পরিচিত Crash record-এর স্পষ্ট চিহ্ন পাওয়া যায়নি। এটি অচেনা binary format-ও হতে পারে।';
  }

  const binDetect = decodeBytesSync(sampleBytes.subarray(0, Math.min(sampleBytes.length, 65_536)));
  const previewText = runs.join('\n');

  return {
    fileName: String(fileName || 'unknown'),
    fileSize: Number(fileSize || bytes.length || 0),
    percent,
    likelyJson,
    jsonKeys,
    lineCount: decoded ? decoded.split(/\r?\n/).length : 0,
    hashCount: new Set(hashLike).size,
    multCount: multiplierMatches.length,
    certTerms,
    crashTerms,
    jsonTerms,
    multipliers: Array.from(new Set(multiplierMatches)).slice(0, 60),
    numberSamples,
    verdict,
    preview: previewText.slice(0, 10000),
    truncated: bytes.length > sampleBytes.length || previewText.length > 10000,
    httpUrlCount: (decoded.match(/https?:\/\//gi) || []).length,
    authTokenCount: (decoded.match(/\b(token|bearer|auth|session|cookie|jwt)\b/gi) || []).length,
    errorTermCount: (decoded.match(/\b(error|failed|denied|timeout|exception)\b/gi) || []).length,
    jsonKeyCount: (decoded.match(/"[a-zA-Z0-9_-]+"\s*:/g) || []).length,
    detectedFormat: likelyJson ? 'JSON' : binDetect.kind,
  };
}
