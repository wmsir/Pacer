// Pure TypeScript instant inspector for Base64, JWT, Gzip/Zlib/Zstd/Snappy,
// MessagePack, and Protobuf wire payloads with custom .proto field mapping.
// Zero external dependencies and zero relative runtime imports.

export interface InstantJwtInfo {
  header: Record<string, unknown>;
  payload: Record<string, unknown>;
  signature: string;
  algorithm: string;
  issuedAtIso: string | null;
  expiresAtIso: string | null;
  expired: boolean | null;
  expirySummary: string;
}

export interface InstantCompressionInfo {
  codec: 'gzip' | 'zlib' | 'zstd' | 'snappy';
  label: string;
  magicHex: string;
  byteLength: number;
}

export interface ProtobufWireField {
  fieldNumber: number;
  fieldName: string;
  wireType: number;
  wireTypeName: string;
  value: unknown;
  rawDisplay: string;
}

export interface InstantPayloadLayer {
  layer: string;
  format: string;
  summary: string;
  previewText: string;
  structuredJson?: unknown;
  byteLength: number;
}

export interface InstantBinaryDecodeResult {
  detectedChain: string[];
  layers: InstantPayloadLayer[];
  finalFormat: string;
  finalPreview: string;
  copyableJson: string | null;
  jwt: InstantJwtInfo | null;
  compression: InstantCompressionInfo | null;
  protobufFields: ProtobufWireField[];
  byteLength: number;
  warnings: string[];
}

function bytesToHexSpaced(bytes: Uint8Array, limit = 12): string {
  const out: string[] = [];
  const n = Math.min(bytes.length, limit);
  for (let i = 0; i < n; i += 1) {
    out.push(bytes[i].toString(16).padStart(2, '0'));
  }
  return out.join(' ');
}

function decodeBase64UrlToBytes(segment: string): Uint8Array | null {
  const cleaned = segment.replace(/\s+/g, '').replace(/-/g, '+').replace(/_/g, '/');
  if (!cleaned || !/^[A-Za-z0-9+/=]+$/.test(cleaned)) return null;
  const padLen = (4 - (cleaned.length % 4)) % 4;
  const padded = cleaned + '='.repeat(padLen);
  try {
    if (typeof atob === 'function') {
      const bin = atob(padded);
      const out = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
      return out;
    }
    const buf = (globalThis as { Buffer?: { from: (s: string, e: string) => Uint8Array } }).Buffer;
    if (buf) return new Uint8Array(buf.from(padded, 'base64'));
  } catch {
    return null;
  }
  return null;
}

function bytesToUtf8Strict(bytes: Uint8Array): string | null {
  try {
    const text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    let ctrlCount = 0;
    for (let i = 0; i < text.length; i += 1) {
      const code = text.charCodeAt(i);
      if (code < 0x20 && code !== 0x09 && code !== 0x0a && code !== 0x0d) {
        ctrlCount += 1;
      }
    }
    if (text.length > 0 && ctrlCount / text.length > 0.08) return null;
    return text;
  } catch {
    return null;
  }
}

/**
 * Parses custom Protobuf field-name map from JSON (`{"1":"user_id"}`),
 * `1=user_id` lines, or `.proto` message declarations (`string user_id = 1;`).
 */
export function parseProtoFieldMap(raw: string): Record<string, string> {
  const trimmed = String(raw ?? '').trim();
  if (!trimmed) return {};
  if (trimmed.startsWith('{')) {
    try {
      const obj = JSON.parse(trimmed) as Record<string, unknown>;
      const out: Record<string, string> = {};
      for (const [k, v] of Object.entries(obj)) {
        if (/^\d+$/.test(k.trim()) && typeof v === 'string' && v.trim()) {
          out[k.trim()] = v.trim();
        }
      }
      return out;
    } catch {
      // Fallback to line parsing
    }
  }
  const map: Record<string, string> = {};
  for (const rawLine of trimmed.split(/\r?\n/)) {
    const line = rawLine.replace(/\/\/.*$/, '').trim();
    if (!line) continue;
    // Pattern 1: "1=user_id" or "1: user_id"
    const kv = line.match(/^(\d+)\s*[:=]\s*([A-Za-z_][A-Za-z0-9_]*)$/);
    if (kv) {
      map[kv[1]] = kv[2];
      continue;
    }
    // Pattern 2: ".proto" field declaration e.g. "optional string user_name = 2 [packed = true];"
    const protoField = line.match(
      /^(?:(?:optional|required|repeated)\s+)?[A-Za-z0-9_.<>]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(\d+)\b/,
    );
    if (protoField) {
      map[protoField[2]] = protoField[1];
    }
  }
  return map;
}

/**
 * Instant JWT decoder with header, payload, and expiry status calculation.
 */
export function decodeJwtInstant(
  rawValue: string,
  nowEpochSec: number = Math.floor(Date.now() / 1000),
): InstantJwtInfo | null {
  const text = String(rawValue ?? '').trim().replace(/^Bearer\s+/i, '');
  const parts = text.split('.');
  if (parts.length !== 3 || parts.some((p) => p.length < 2)) return null;

  const hBytes = decodeBase64UrlToBytes(parts[0]);
  const pBytes = decodeBase64UrlToBytes(parts[1]);
  if (!hBytes || !pBytes) return null;

  try {
    const header = JSON.parse(new TextDecoder().decode(hBytes)) as Record<string, unknown>;
    const payload = JSON.parse(new TextDecoder().decode(pBytes)) as Record<string, unknown>;
    if (!header || typeof header !== 'object' || Array.isArray(header)) return null;
    if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return null;
    if (typeof header.alg !== 'string' && typeof header.typ !== 'string') return null;

    const expNum = typeof payload.exp === 'number' ? payload.exp : null;
    const iatNum = typeof payload.iat === 'number' ? payload.iat : null;
    const expiresAtIso = expNum !== null ? new Date(expNum * 1000).toISOString() : null;
    const issuedAtIso = iatNum !== null ? new Date(iatNum * 1000).toISOString() : null;
    let expired: boolean | null = null;
    let expirySummary = '未设置 exp 过期时间';
    if (expNum !== null) {
      const diff = expNum - nowEpochSec;
      expired = diff <= 0;
      const absSec = Math.abs(diff);
      const mins = Math.floor(absSec / 60);
      const hrs = Math.floor(mins / 60);
      const days = Math.floor(hrs / 24);
      const span =
        days > 0
          ? `${days} 天 ${hrs % 24} 小时`
          : hrs > 0
            ? `${hrs} 小时 ${mins % 60} 分钟`
            : `${mins} 分钟`;
      expirySummary = expired ? `已过期 (${span}前)` : `有效（剩余 ${span}）`;
    }
    return {
      header,
      payload,
      signature: parts[2],
      algorithm: typeof header.alg === 'string' ? header.alg : 'unknown',
      issuedAtIso,
      expiresAtIso,
      expired,
      expirySummary,
    };
  } catch {
    return null;
  }
}

/**
 * Extracts raw bytes from Hex (`0x...`, `\x...`), Base64, or Base64URL strings.
 */
export function extractPayloadBytes(
  rawValue: string,
): { encoding: 'hex' | 'pg_bytea' | 'base64' | 'utf8'; bytes: Uint8Array } | null {
  const s = String(rawValue ?? '').trim();
  if (!s) return null;

  // 0x... or \x... hex
  if (/^(?:0x|\\x)[0-9a-fA-F]{2,}$/.test(s) && (s.length - 2) % 2 === 0) {
    const encoding = s.startsWith('\\x') ? 'pg_bytea' : 'hex';
    const hex = s.slice(2);
    const out = new Uint8Array(hex.length / 2);
    for (let i = 0; i < out.length; i += 1) {
      out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
    }
    return { encoding, bytes: out };
  }

  // Pure hex string (even length >= 8, contains at least one a-f or leading compression/wire magic)
  if (/^[0-9a-fA-F]{8,}$/.test(s) && s.length % 2 === 0 && /[a-fA-F]/.test(s)) {
    const out = new Uint8Array(s.length / 2);
    for (let i = 0; i < out.length; i += 1) {
      out[i] = parseInt(s.slice(i * 2, i * 2 + 2), 16);
    }
    return { encoding: 'hex', bytes: out };
  }

  // Base64 / Base64URL (length >= 4, avoid matching plain words unless padded or containing + / _ - or multi-block)
  const compact = s.replace(/\s+/g, '');
  const looksBase64 =
    compact.length >= 4 &&
    /^[A-Za-z0-9+/_-]+={0,2}$/.test(compact) &&
    (compact.endsWith('=') ||
      /[+/_-]/.test(compact) ||
      (compact.length % 4 === 0 && compact.length >= 8));
  if (looksBase64) {
    const decoded = decodeBase64UrlToBytes(compact);
    if (decoded && decoded.length > 0) {
      return { encoding: 'base64', bytes: decoded };
    }
  }

  return { encoding: 'utf8', bytes: new TextEncoder().encode(s) };
}

/**
 * Magic-byte detector for Gzip, Zlib, Zstd, and Snappy streams.
 */
export function detectCompressionMagic(bytes: Uint8Array): InstantCompressionInfo | null {
  if (bytes.length < 2) return null;
  // Gzip: 1f 8b
  if (bytes[0] === 0x1f && bytes[1] === 0x8b) {
    return {
      codec: 'gzip',
      label: 'Gzip 压缩流',
      magicHex: bytesToHexSpaced(bytes, 6),
      byteLength: bytes.length,
    };
  }
  // Zlib: 78 01 / 78 5e / 78 9c / 78 da
  if (
    bytes[0] === 0x78 &&
    (bytes[1] === 0x01 || bytes[1] === 0x5e || bytes[1] === 0x9c || bytes[1] === 0xda)
  ) {
    return {
      codec: 'zlib',
      label: 'Zlib (Deflate) 压缩流',
      magicHex: bytesToHexSpaced(bytes, 6),
      byteLength: bytes.length,
    };
  }
  // Zstd: 28 b5 2f fd
  if (
    bytes.length >= 4 &&
    bytes[0] === 0x28 &&
    bytes[1] === 0xb5 &&
    bytes[2] === 0x2f &&
    bytes[3] === 0xfd
  ) {
    return {
      codec: 'zstd',
      label: 'Zstandard (Zstd) 压缩帧',
      magicHex: bytesToHexSpaced(bytes, 6),
      byteLength: bytes.length,
    };
  }
  // Snappy framed stream: ff 06 00 00 73 4e 61 50 70 59 ("sNaPpY")
  if (
    bytes.length >= 10 &&
    bytes[0] === 0xff &&
    bytes[1] === 0x06 &&
    bytes[2] === 0x00 &&
    bytes[3] === 0x00 &&
    bytes[4] === 0x73 &&
    bytes[5] === 0x4e &&
    bytes[6] === 0x61 &&
    bytes[7] === 0x50 &&
    bytes[8] === 0x70 &&
    bytes[9] === 0x59
  ) {
    return {
      codec: 'snappy',
      label: 'Snappy 帧压缩流',
      magicHex: bytesToHexSpaced(bytes, 10),
      byteLength: bytes.length,
    };
  }
  return null;
}

/**
 * Pure TypeScript MessagePack decoder (maps, arrays, strings, ints, floats, booleans, bin).
 */
export function decodeMessagePackInstant(
  bytes: Uint8Array,
): { ok: boolean; value?: unknown; consumed?: number; error?: string } {
  if (bytes.length === 0) return { ok: false, error: '空字节流' };
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let pos = 0;

  const readStr = (len: number): string => {
    if (pos + len > bytes.length) throw new Error('MessagePack 字符串截断');
    const slice = bytes.subarray(pos, pos + len);
    pos += len;
    return new TextDecoder('utf-8', { fatal: true }).decode(slice);
  };

  const readBin = (len: number): string => {
    if (pos + len > bytes.length) throw new Error('MessagePack 二进制块截断');
    const slice = bytes.subarray(pos, pos + len);
    pos += len;
    return `0x${bytesToHexSpaced(slice, len).replace(/\s+/g, '')}`;
  };

  const decodeValue = (depth: number): unknown => {
    if (depth > 16) throw new Error('嵌套层级过深');
    if (pos >= bytes.length) throw new Error('提前到达流末尾');
    const b = bytes[pos++];
    // positive fixint
    if (b <= 0x7f) return b;
    // fixmap
    if ((b & 0xf0) === 0x80) {
      const len = b & 0x0f;
      const obj: Record<string, unknown> = {};
      for (let i = 0; i < len; i += 1) {
        const k = String(decodeValue(depth + 1));
        obj[k] = decodeValue(depth + 1);
      }
      return obj;
    }
    // fixarray
    if ((b & 0xf0) === 0x90) {
      const len = b & 0x0f;
      const arr: unknown[] = [];
      for (let i = 0; i < len; i += 1) arr.push(decodeValue(depth + 1));
      return arr;
    }
    // fixstr
    if ((b & 0xe0) === 0xa0) {
      return readStr(b & 0x1f);
    }
    // negative fixint
    if (b >= 0xe0) return b - 256;

    switch (b) {
      case 0xc0:
        return null;
      case 0xc2:
        return false;
      case 0xc3:
        return true;
      case 0xc4: {
        const len = bytes[pos++];
        return readBin(len);
      }
      case 0xc5: {
        const len = view.getUint16(pos);
        pos += 2;
        return readBin(len);
      }
      case 0xca: {
        const v = view.getFloat32(pos);
        pos += 4;
        return Number(v.toPrecision(7));
      }
      case 0xcb: {
        const v = view.getFloat64(pos);
        pos += 8;
        return v;
      }
      case 0xcc:
        return bytes[pos++];
      case 0xcd: {
        const v = view.getUint16(pos);
        pos += 2;
        return v;
      }
      case 0xce: {
        const v = view.getUint32(pos);
        pos += 4;
        return v;
      }
      case 0xd0: {
        const v = view.getInt8(pos);
        pos += 1;
        return v;
      }
      case 0xd1: {
        const v = view.getInt16(pos);
        pos += 2;
        return v;
      }
      case 0xd2: {
        const v = view.getInt32(pos);
        pos += 4;
        return v;
      }
      case 0xd9: {
        const len = bytes[pos++];
        return readStr(len);
      }
      case 0xda: {
        const len = view.getUint16(pos);
        pos += 2;
        return readStr(len);
      }
      case 0xdc: {
        const len = view.getUint16(pos);
        pos += 2;
        const arr: unknown[] = [];
        for (let i = 0; i < len; i += 1) arr.push(decodeValue(depth + 1));
        return arr;
      }
      case 0xde: {
        const len = view.getUint16(pos);
        pos += 2;
        const obj: Record<string, unknown> = {};
        for (let i = 0; i < len; i += 1) {
          const k = String(decodeValue(depth + 1));
          obj[k] = decodeValue(depth + 1);
        }
        return obj;
      }
      default:
        throw new Error(`不支持的 MessagePack 标记 0x${b.toString(16)}`);
    }
  };

  try {
    // Only treat structured MessagePack (map/array) as high-confidence automatic hit
    const lead = bytes[0];
    const isContainer =
      (lead & 0xf0) === 0x80 ||
      (lead & 0xf0) === 0x90 ||
      lead === 0xdc ||
      lead === 0xde;
    if (!isContainer) {
      return { ok: false, error: '首字节不是 MessagePack 容器类型' };
    }
    const value = decodeValue(0);
    if (pos !== bytes.length) {
      return { ok: false, error: '存在未消费尾字节' };
    }
    return { ok: true, value, consumed: pos };
  } catch (err) {
    return { ok: false, error: err instanceof Error ? err.message : String(err) };
  }
}

/**
 * Pure TypeScript Protobuf wire-format decoder with optional `.proto` field-number -> name mapping.
 */
export function decodeProtobufWireInstant(
  bytes: Uint8Array,
  fieldMap: Record<string, string> = {},
  depth = 0,
): { ok: boolean; fields: ProtobufWireField[]; namedObject: Record<string, unknown> } {
  if (bytes.length < 2 || depth > 5) {
    return { ok: false, fields: [], namedObject: {} };
  }

  let pos = 0;
  const readVarint = (): bigint | null => {
    let result = 0n;
    let shift = 0n;
    while (pos < bytes.length && shift <= 63n) {
      const b = bytes[pos++];
      result |= BigInt(b & 0x7f) << shift;
      if ((b & 0x80) === 0) return result;
      shift += 7n;
    }
    return null;
  };

  const fields: ProtobufWireField[] = [];
  const namedObject: Record<string, unknown> = {};
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);

  while (pos < bytes.length && fields.length < 128) {
    const tag = readVarint();
    if (tag === null || tag === 0n) return { ok: false, fields: [], namedObject: {} };
    const wireType = Number(tag & 7n);
    const fieldNumber = Number(tag >> 3n);
    if (fieldNumber <= 0 || fieldNumber > 536870911) {
      return { ok: false, fields: [], namedObject: {} };
    }
    const fieldName = fieldMap[String(fieldNumber)] || `field_${fieldNumber}`;

    let value: unknown;
    let wireTypeName = '';
    let rawDisplay = '';

    if (wireType === 0) {
      wireTypeName = 'varint';
      const v = readVarint();
      if (v === null) return { ok: false, fields: [], namedObject: {} };
      const num = v <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(v) : v.toString();
      value = num;
      rawDisplay = String(num);
    } else if (wireType === 1) {
      wireTypeName = 'fixed64';
      if (pos + 8 > bytes.length) return { ok: false, fields: [], namedObject: {} };
      const f64 = view.getFloat64(pos, true);
      const u64 = view.getBigUint64(pos, true);
      pos += 8;
      value = Number.isFinite(f64) && Math.abs(f64) > 1e-12 && Math.abs(f64) < 1e15 ? f64 : u64.toString();
      rawDisplay = `${u64.toString()} (f64=${f64})`;
    } else if (wireType === 2) {
      wireTypeName = 'length-delimited';
      const lenBig = readVarint();
      if (lenBig === null || lenBig > BigInt(bytes.length - pos)) {
        return { ok: false, fields: [], namedObject: {} };
      }
      const len = Number(lenBig);
      const slice = bytes.subarray(pos, pos + len);
      pos += len;
      const utf8 = bytesToUtf8Strict(slice);
      if (utf8 !== null) {
        value = utf8;
        rawDisplay = JSON.stringify(utf8);
      } else {
        const nested = decodeProtobufWireInstant(slice, {}, depth + 1);
        if (nested.ok && nested.fields.length > 0) {
          value = nested.namedObject;
          rawDisplay = JSON.stringify(nested.namedObject);
        } else {
          const hex = `0x${bytesToHexSpaced(slice, Math.min(slice.length, 32)).replace(/\s+/g, '')}`;
          value = hex;
          rawDisplay = hex;
        }
      }
    } else if (wireType === 5) {
      wireTypeName = 'fixed32';
      if (pos + 4 > bytes.length) return { ok: false, fields: [], namedObject: {} };
      const f32 = view.getFloat32(pos, true);
      const u32 = view.getUint32(pos, true);
      pos += 4;
      value = Number.isFinite(f32) && Math.abs(f32) > 1e-6 && Math.abs(f32) < 1e12 ? Number(f32.toPrecision(7)) : u32;
      rawDisplay = `${u32} (f32=${f32})`;
    } else {
      return { ok: false, fields: [], namedObject: {} };
    }

    fields.push({ fieldNumber, fieldName, wireType, wireTypeName, value, rawDisplay });
    if (Object.prototype.hasOwnProperty.call(namedObject, fieldName)) {
      const prev = namedObject[fieldName];
      namedObject[fieldName] = Array.isArray(prev) ? [...prev, value] : [prev, value];
    } else {
      namedObject[fieldName] = value;
    }
  }

  if (pos !== bytes.length || fields.length === 0) {
    return { ok: false, fields: [], namedObject: {} };
  }
  return { ok: true, fields, namedObject };
}

/**
 * Full synchronous instant inspection pipeline for Base64 / JWT / Compression / MessagePack / Protobuf.
 */
export function inspectEncodedPayloadInstant(
  rawValue: string,
  protoFieldMap: Record<string, string> = {},
  nowEpochSec: number = Math.floor(Date.now() / 1000),
): InstantBinaryDecodeResult {
  const text = String(rawValue ?? '').trim();
  const chain: string[] = [];
  const layers: InstantPayloadLayer[] = [];
  const warnings: string[] = [];

  if (!text) {
    return {
      detectedChain: ['empty'],
      layers: [],
      finalFormat: 'empty',
      finalPreview: '',
      copyableJson: null,
      jwt: null,
      compression: null,
      protobufFields: [],
      byteLength: 0,
      warnings: [],
    };
  }

  // 1. JWT Detection
  const jwt = decodeJwtInstant(text, nowEpochSec);
  if (jwt) {
    const combined = {
      header: jwt.header,
      payload: jwt.payload,
      status: {
        algorithm: jwt.algorithm,
        issuedAt: jwt.issuedAtIso,
        expiresAt: jwt.expiresAtIso,
        expired: jwt.expired,
        summary: jwt.expirySummary,
      },
    };
    const pretty = JSON.stringify(combined, null, 2);
    chain.push('jwt');
    layers.push({
      layer: 'JWT Token',
      format: 'jwt',
      summary: `alg=${jwt.algorithm} · ${jwt.expirySummary}`,
      previewText: pretty,
      structuredJson: combined,
      byteLength: text.length,
    });
    return {
      detectedChain: chain,
      layers,
      finalFormat: 'jwt',
      finalPreview: pretty,
      copyableJson: pretty,
      jwt,
      compression: null,
      protobufFields: [],
      byteLength: text.length,
      warnings,
    };
  }

  // 2. Unwrap outer Hex / PG Bytea / Base64 encoding
  const extracted = extractPayloadBytes(text);
  const bytes = extracted?.bytes ?? new TextEncoder().encode(text);
  if (extracted && extracted.encoding !== 'utf8') {
    chain.push(extracted.encoding);
    layers.push({
      layer: extracted.encoding === 'base64' ? 'Base64 解码' : '十六进制字节解码',
      format: extracted.encoding,
      summary: `还原 ${bytes.length} 字节（头字节 ${bytesToHexSpaced(bytes, 8)}）`,
      previewText: bytesToHexSpaced(bytes, 64),
      byteLength: bytes.length,
    });
  }

  // 3. Compression Magic Detection (Gzip / Zlib / Zstd / Snappy)
  const compression = detectCompressionMagic(bytes);
  if (compression) {
    chain.push(compression.codec);
    layers.push({
      layer: compression.label,
      format: compression.codec,
      summary: `检测到 ${compression.label}（Magic: ${compression.magicHex} · ${compression.byteLength} B）`,
      previewText: `压缩载荷 (${compression.label})，点击「深度解码」调用原生流解压并继续解析内层格式`,
      byteLength: compression.byteLength,
    });
    return {
      detectedChain: chain,
      layers,
      finalFormat: compression.codec,
      finalPreview: layers[layers.length - 1].previewText,
      copyableJson: null,
      jwt: null,
      compression,
      protobufFields: [],
      byteLength: bytes.length,
      warnings,
    };
  }

  // 4. Plain JSON (either raw or unwrapped from Base64/Hex)
  const utf8 = bytesToUtf8Strict(bytes);
  if (utf8 !== null) {
    const trimmedUtf8 = utf8.trim();
    if (
      (trimmedUtf8.startsWith('{') && trimmedUtf8.endsWith('}')) ||
      (trimmedUtf8.startsWith('[') && trimmedUtf8.endsWith(']'))
    ) {
      try {
        const parsed = JSON.parse(trimmedUtf8);
        const pretty = JSON.stringify(parsed, null, 2);
        chain.push('json');
        layers.push({
          layer: 'JSON 文档',
          format: 'json',
          summary: `结构化 JSON（${pretty.length} 字符）`,
          previewText: pretty,
          structuredJson: parsed,
          byteLength: bytes.length,
        });
        return {
          detectedChain: chain,
          layers,
          finalFormat: 'json',
          finalPreview: pretty,
          copyableJson: pretty,
          jwt: null,
          compression: null,
          protobufFields: [],
          byteLength: bytes.length,
          warnings,
        };
      } catch {
        // Continue to binary serialization decoders
      }
    }
  }

  // 5. MessagePack
  const msgpack = decodeMessagePackInstant(bytes);
  if (msgpack.ok) {
    const pretty = JSON.stringify(msgpack.value, null, 2);
    chain.push('msgpack');
    layers.push({
      layer: 'MessagePack 反序列化',
      format: 'msgpack',
      summary: `成功解析 ${bytes.length} B MessagePack 载荷`,
      previewText: pretty,
      structuredJson: msgpack.value,
      byteLength: bytes.length,
    });
    return {
      detectedChain: chain,
      layers,
      finalFormat: 'msgpack',
      finalPreview: pretty,
      copyableJson: pretty,
      jwt: null,
      compression: null,
      protobufFields: [],
      byteLength: bytes.length,
      warnings,
    };
  }

  // 6. Protobuf Wire-Format (when outer encoding was binary or explicit protoFieldMap provided)
  if ((extracted && extracted.encoding !== 'utf8') || Object.keys(protoFieldMap).length > 0) {
    const pb = decodeProtobufWireInstant(bytes, protoFieldMap);
    if (pb.ok && pb.fields.length > 0) {
      const pretty = JSON.stringify(pb.namedObject, null, 2);
      chain.push('protobuf');
      layers.push({
        layer: 'Protobuf Wire 标签解析',
        format: 'protobuf',
        summary: `解析出 ${pb.fields.length} 个字段${Object.keys(protoFieldMap).length > 0 ? '（已应用 .proto 字段映射）' : ''}`,
        previewText: pretty,
        structuredJson: pb.namedObject,
        byteLength: bytes.length,
      });
      return {
        detectedChain: chain,
        layers,
        finalFormat: 'protobuf',
        finalPreview: pretty,
        copyableJson: pretty,
        jwt: null,
        compression: null,
        protobufFields: pb.fields,
        byteLength: bytes.length,
        warnings,
      };
    }
  }

  // 7. Fallback UTF-8 decoded from Base64/Hex or raw text
  if (utf8 !== null) {
    chain.push('utf8');
    layers.push({
      layer: extracted && extracted.encoding !== 'utf8' ? 'UTF-8 解码文本' : '原始文本',
      format: 'utf8',
      summary: `${utf8.length} 字符`,
      previewText: utf8,
      byteLength: bytes.length,
    });
    return {
      detectedChain: chain,
      layers,
      finalFormat: 'utf8',
      finalPreview: utf8,
      copyableJson: null,
      jwt: null,
      compression: null,
      protobufFields: [],
      byteLength: bytes.length,
      warnings,
    };
  }

  chain.push('binary');
  const hexDump = bytesToHexSpaced(bytes, 128);
  layers.push({
    layer: '原始二进制字节',
    format: 'binary',
    summary: `${bytes.length} B 未识别二进制载荷`,
    previewText: hexDump,
    byteLength: bytes.length,
  });
  return {
    detectedChain: chain,
    layers,
    finalFormat: 'binary',
    finalPreview: hexDump,
    copyableJson: null,
    jwt: null,
    compression: null,
    protobufFields: [],
    byteLength: bytes.length,
    warnings,
  };
}
