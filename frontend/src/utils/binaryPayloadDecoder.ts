/**
 * 大字段与序列化二进制载荷自动嗅探解码器
 * 支持 Hex / PG Bytea、Base64 / Base64URL、JWT (Header/Claims/过期状态)、
 * Gzip / Zlib 魔数识别与浏览器原生 DecompressionStream 解压、
 * MessagePack 完整反序列化与 Protobuf 线格式标签解码（支持自定义字段名映射）。
 */

export type BinaryPayloadKind =
  | 'JWT'
  | 'GZIP'
  | 'ZLIB'
  | 'ZSTD'
  | 'SNAPPY'
  | 'MSGPACK'
  | 'PROTOBUF'
  | 'BASE64_JSON'
  | 'BASE64_TEXT'
  | 'BASE64_BINARY'
  | 'IMAGE'
  | 'PDF'
  | 'HEX_BINARY'
  | 'PLAIN_TEXT'

export interface JwtDecodedInfo {
  header: Record<string, unknown>
  payload: Record<string, unknown>
  signature: string
  algorithm: string
  subject: string | null
  issuer: string | null
  issuedAtIso: string | null
  expiresAtIso: string | null
  notBeforeIso: string | null
  status: 'VALID' | 'EXPIRED' | 'NOT_YET_VALID' | 'NO_EXPIRY'
  statusMessage: string
}

export interface ProtobufDecodedField {
  fieldNumber: number
  fieldName: string
  wireType: number
  wireTypeLabel: string
  value: unknown
  nested?: ProtobufDecodedField[]
}

export interface BinaryPayloadInspection {
  detected: boolean
  kind: BinaryPayloadKind
  badgeLabel: string
  encodingSource: 'jwt' | 'hex' | 'pg_bytea' | 'base64' | 'base64url' | 'bytes' | 'raw_text'
  byteLength: number
  hexPreview: string
  summary: string
  decodedText: string | null
  decodedJson: unknown | null
  jwt: JwtDecodedInfo | null
  protobufFields: ProtobufDecodedField[] | null
  msgpackValue: unknown | null
  compression: {
    algorithm: 'gzip' | 'deflate' | 'zstd' | 'snappy'
    decompressedBytes: number | null
    decompressedText: string | null
    isJson: boolean
    note: string
  } | null
  mediaMime: string | null
  mediaDataUrl: string | null
  warnings: string[]
}

const JWT_RE = /^[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]*$/
const HEX_0X_RE = /^0x([0-9a-fA-F]{2})+$/
const PG_BYTEA_RE = /^\\x([0-9a-fA-F]{2})+$/
const BASE64_STD_RE = /^[A-Za-z0-9+/]{8,}={0,2}$/
const BASE64_URL_RE = /^[A-Za-z0-9_-]{8,}={0,2}$/

const textDecoderFatal = new TextDecoder('utf-8', { fatal: true })
const textDecoderLoose = new TextDecoder('utf-8', { fatal: false })

export function bytesToHex(bytes: Uint8Array, maxBytes = 64): string {
  const limit = Math.min(bytes.length, maxBytes)
  const parts: string[] = []
  for (let i = 0; i < limit; i += 1) {
    parts.push(bytes[i].toString(16).padStart(2, '0'))
  }
  return parts.join(' ') + (bytes.length > maxBytes ? ` … (+${bytes.length - maxBytes} B)` : '')
}

export function hexToBytes(hexInput: string): Uint8Array | null {
  const clean = hexInput.trim().replace(/^(?:0x|\\x)/i, '').replace(/\s+/g, '')
  if (clean.length < 2 || clean.length % 2 !== 0 || !/^[0-9a-fA-F]+$/.test(clean)) {
    return null
  }
  const out = new Uint8Array(clean.length / 2)
  for (let i = 0; i < out.length; i += 1) {
    out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16)
  }
  return out
}

const B64_ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'

export function decodeBase64ToBytes(input: string): Uint8Array | null {
  const trimmed = input.trim().replace(/\s+/g, '')
  if (trimmed.length < 4) return null
  const normalized = trimmed.replace(/-/g, '+').replace(/_/g, '/')
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(normalized)) return null
  const padLen = (4 - (normalized.length % 4)) % 4
  const padded = normalized + '='.repeat(padLen)
  try {
    if (typeof atob === 'function') {
      const bin = atob(padded)
      const out = new Uint8Array(bin.length)
      for (let i = 0; i < bin.length; i += 1) {
        out[i] = bin.charCodeAt(i) & 0xff
      }
      return out
    }
    const clean = padded.replace(/=+$/, '')
    const out: number[] = []
    let acc = 0
    let bits = 0
    for (let i = 0; i < clean.length; i += 1) {
      const idx = B64_ALPHABET.indexOf(clean[i])
      if (idx < 0) return null
      acc = (acc << 6) | idx
      bits += 6
      if (bits >= 8) {
        bits -= 8
        out.push((acc >>> bits) & 0xff)
      }
    }
    return new Uint8Array(out)
  } catch {
    return null
  }
}

export function encodeBytesToBase64(bytes: Uint8Array): string {
  if (typeof btoa === 'function') {
    let bin = ''
    for (let i = 0; i < bytes.length; i += 1) {
      bin += String.fromCharCode(bytes[i])
    }
    return btoa(bin)
  }
  let out = ''
  for (let i = 0; i < bytes.length; i += 3) {
    const a = bytes[i]
    const b = i + 1 < bytes.length ? bytes[i + 1] : 0
    const c = i + 2 < bytes.length ? bytes[i + 2] : 0
    const n = (a << 16) | (b << 8) | c
    out += B64_ALPHABET[(n >>> 18) & 63]
    out += B64_ALPHABET[(n >>> 12) & 63]
    out += i + 1 < bytes.length ? B64_ALPHABET[(n >>> 6) & 63] : '='
    out += i + 2 < bytes.length ? B64_ALPHABET[n & 63] : '='
  }
  return out
}

function tryDecodePrintableUtf8(bytes: Uint8Array): string | null {
  if (bytes.length === 0) return ''
  try {
    const text = textDecoderFatal.decode(bytes)
    let badCtrl = 0
    for (let i = 0; i < text.length; i += 1) {
      const c = text.charCodeAt(i)
      if ((c < 0x20 && c !== 0x09 && c !== 0x0a && c !== 0x0d) || c === 0x7f) {
        badCtrl += 1
      }
    }
    if (badCtrl > Math.max(1, Math.floor(text.length * 0.03))) {
      return null
    }
    return text
  } catch {
    return null
  }
}

function tryParseJsonString(text: string): { ok: true; value: unknown; pretty: string } | { ok: false } {
  const t = text.trim()
  if (!t || (t[0] !== '{' && t[0] !== '[')) return { ok: false }
  try {
    const parsed = JSON.parse(t)
    return { ok: true, value: parsed, pretty: JSON.stringify(parsed, null, 2) }
  } catch {
    return { ok: false }
  }
}

// ==================== 1. JWT 令牌解析与过期检测 ====================

export function decodeJwtToken(token: string, nowEpochSec = Math.floor(Date.now() / 1000)): JwtDecodedInfo | null {
  const trimmed = token.trim()
  if (!JWT_RE.test(trimmed)) return null
  const parts = trimmed.split('.')
  if (parts.length !== 3) return null
  const hBytes = decodeBase64ToBytes(parts[0])
  const pBytes = decodeBase64ToBytes(parts[1])
  if (!hBytes || !pBytes) return null
  try {
    const header = JSON.parse(textDecoderFatal.decode(hBytes))
    const payload = JSON.parse(textDecoderFatal.decode(pBytes))
    if (!header || typeof header !== 'object' || Array.isArray(header)) return null
    if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return null
    if (!('alg' in header) && !('typ' in header)) return null

    const exp = typeof payload.exp === 'number' && Number.isFinite(payload.exp) ? payload.exp : null
    const iat = typeof payload.iat === 'number' && Number.isFinite(payload.iat) ? payload.iat : null
    const nbf = typeof payload.nbf === 'number' && Number.isFinite(payload.nbf) ? payload.nbf : null

    let status: JwtDecodedInfo['status'] = 'NO_EXPIRY'
    let statusMessage = '未声明过期时间 (exp)'
    if (nbf !== null && nowEpochSec < nbf) {
      status = 'NOT_YET_VALID'
      statusMessage = `尚未生效（距离生效还差 ${nbf - nowEpochSec} 秒）`
    } else if (exp !== null) {
      if (nowEpochSec >= exp) {
        status = 'EXPIRED'
        const ago = nowEpochSec - exp
        statusMessage = ago >= 3600 ? `已过期 ${Math.floor(ago / 3600)} 小时` : `已过期 ${ago} 秒`
      } else {
        status = 'VALID'
        const left = exp - nowEpochSec
        statusMessage = left >= 3600 ? `有效（剩余 ${Math.floor(left / 3600)} 小时）` : `有效（剩余 ${left} 秒）`
      }
    }

    return {
      header: header as Record<string, unknown>,
      payload: payload as Record<string, unknown>,
      signature: parts[2],
      algorithm: String(header.alg || 'none'),
      subject: payload.sub !== undefined ? String(payload.sub) : null,
      issuer: payload.iss !== undefined ? String(payload.iss) : null,
      issuedAtIso: iat !== null ? new Date(iat * 1000).toISOString() : null,
      expiresAtIso: exp !== null ? new Date(exp * 1000).toISOString() : null,
      notBeforeIso: nbf !== null ? new Date(nbf * 1000).toISOString() : null,
      status,
      statusMessage
    }
  } catch {
    return null
  }
}

// ==================== 2. 魔数嗅探（Gzip / Zlib / Zstd / Snappy / 图片 / PDF） ====================

function detectCompressionMagic(bytes: Uint8Array): 'gzip' | 'deflate' | 'zstd' | 'snappy' | null {
  if (bytes.length < 4) return null
  // Gzip: 1f 8b 08
  if (bytes[0] === 0x1f && bytes[1] === 0x8b && bytes[2] === 0x08) return 'gzip'
  // Zlib: CMF=0x78, (CMF*256 + FLG) % 31 === 0
  if (bytes[0] === 0x78 && ((bytes[0] << 8) | bytes[1]) % 31 === 0) {
    if (bytes[1] === 0x01 || bytes[1] === 0x5e || bytes[1] === 0x9c || bytes[1] === 0xda) {
      return 'deflate'
    }
  }
  // Zstd: 28 b5 2f fd
  if (bytes[0] === 0x28 && bytes[1] === 0xb5 && bytes[2] === 0x2f && bytes[3] === 0xfd) return 'zstd'
  // Snappy framing: ff 06 00 00 73 4e 61 50 70 59
  if (
    bytes.length >= 10 &&
    bytes[0] === 0xff &&
    bytes[1] === 0x06 &&
    bytes[2] === 0x00 &&
    bytes[3] === 0x00 &&
    bytes[4] === 0x73 &&
    bytes[5] === 0x4e &&
    bytes[6] === 0x61 &&
    bytes[7] === 0x50
  ) {
    return 'snappy'
  }
  return null
}

function detectMediaMagic(bytes: Uint8Array): { kind: 'IMAGE' | 'PDF'; mime: string } | null {
  if (bytes.length < 4) return null
  if (bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
    return { kind: 'IMAGE', mime: 'image/png' }
  }
  if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return { kind: 'IMAGE', mime: 'image/jpeg' }
  }
  if (bytes[0] === 0x47 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x38) {
    return { kind: 'IMAGE', mime: 'image/gif' }
  }
  if (
    bytes.length >= 12 &&
    bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 &&
    bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50
  ) {
    return { kind: 'IMAGE', mime: 'image/webp' }
  }
  if (bytes[0] === 0x25 && bytes[1] === 0x50 && bytes[2] === 0x44 && bytes[3] === 0x46) {
    return { kind: 'PDF', mime: 'application/pdf' }
  }
  return null
}

export async function decompressWithStream(
  bytes: Uint8Array,
  format: 'gzip' | 'deflate'
): Promise<Uint8Array | null> {
  if (typeof DecompressionStream === 'undefined') return null
  try {
    const ds = new DecompressionStream(format)
    const writer = ds.writable.getWriter()
    const writePromise = writer.write(bytes as unknown as BufferSource).then(() => writer.close())
    const reader = ds.readable.getReader()
    const chunks: Uint8Array[] = []
    let total = 0
    const MAX_OUT = 2 * 1024 * 1024 // 2 MB 防炸弹保护
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      if (value) {
        total += value.byteLength
        if (total > MAX_OUT) {
          await reader.cancel()
          throw new Error('解压体积超过 2MB 安全预览上限')
        }
        chunks.push(value)
      }
    }
    await writePromise.catch(() => {})
    const merged = new Uint8Array(total)
    let offset = 0
    for (const c of chunks) {
      merged.set(c, offset)
      offset += c.byteLength
    }
    return merged
  } catch {
    return null
  }
}

// ==================== 3. MessagePack 纯 TS 解码器 ====================

interface MsgPackCursor {
  offset: number
  depth: number
}

function readMsgPackValue(bytes: Uint8Array, view: DataView, cur: MsgPackCursor): unknown {
  if (cur.offset >= bytes.length || cur.depth > 16) {
    throw new Error('unexpected EOF or depth overflow')
  }
  const tag = bytes[cur.offset++]
  // positive fixint 0x00..0x7f
  if (tag <= 0x7f) return tag
  // fixmap 0x80..0x8f
  if (tag >= 0x80 && tag <= 0x8f) return readMsgPackMap(bytes, view, cur, tag & 0x0f)
  // fixarray 0x90..0x9f
  if (tag >= 0x90 && tag <= 0x9f) return readMsgPackArray(bytes, view, cur, tag & 0x0f)
  // fixstr 0xa0..0xbf
  if (tag >= 0xa0 && tag <= 0xbf) return readMsgPackStr(bytes, cur, tag & 0x1f)
  // negative fixint 0xe0..0xff
  if (tag >= 0xe0) return tag - 256

  switch (tag) {
    case 0xc0: return null
    case 0xc2: return false
    case 0xc3: return true
    case 0xc4: return readMsgPackBin(bytes, cur, readU8(bytes, cur))
    case 0xc5: return readMsgPackBin(bytes, cur, readU16(bytes, view, cur))
    case 0xc6: return readMsgPackBin(bytes, cur, readU32(bytes, view, cur))
    case 0xca: {
      ensureAvail(bytes, cur, 4)
      const v = view.getFloat32(cur.offset, false)
      cur.offset += 4
      return Math.round(v * 1e6) / 1e6
    }
    case 0xcb: {
      ensureAvail(bytes, cur, 8)
      const v = view.getFloat64(cur.offset, false)
      cur.offset += 8
      return v
    }
    case 0xcc: return readU8(bytes, cur)
    case 0xcd: return readU16(bytes, view, cur)
    case 0xce: return readU32(bytes, view, cur)
    case 0xcf: {
      ensureAvail(bytes, cur, 8)
      const hi = view.getUint32(cur.offset, false)
      const lo = view.getUint32(cur.offset + 4, false)
      cur.offset += 8
      const big = (BigInt(hi) << 32n) | BigInt(lo)
      return big <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(big) : big.toString()
    }
    case 0xd0: {
      ensureAvail(bytes, cur, 1)
      return view.getInt8(cur.offset++)
    }
    case 0xd1: {
      ensureAvail(bytes, cur, 2)
      const v = view.getInt16(cur.offset, false)
      cur.offset += 2
      return v
    }
    case 0xd2: {
      ensureAvail(bytes, cur, 4)
      const v = view.getInt32(cur.offset, false)
      cur.offset += 4
      return v
    }
    case 0xd3: {
      ensureAvail(bytes, cur, 8)
      const v = view.getBigInt64(cur.offset, false)
      cur.offset += 8
      return v >= BigInt(-Number.MAX_SAFE_INTEGER) && v <= BigInt(Number.MAX_SAFE_INTEGER)
        ? Number(v)
        : v.toString()
    }
    case 0xd9: return readMsgPackStr(bytes, cur, readU8(bytes, cur))
    case 0xda: return readMsgPackStr(bytes, cur, readU16(bytes, view, cur))
    case 0xdb: return readMsgPackStr(bytes, cur, readU32(bytes, view, cur))
    case 0xdc: return readMsgPackArray(bytes, view, cur, readU16(bytes, view, cur))
    case 0xdd: return readMsgPackArray(bytes, view, cur, readU32(bytes, view, cur))
    case 0xde: return readMsgPackMap(bytes, view, cur, readU16(bytes, view, cur))
    case 0xdf: return readMsgPackMap(bytes, view, cur, readU32(bytes, view, cur))
    default:
      throw new Error(`unsupported msgpack tag 0x${tag.toString(16)}`)
  }
}

function ensureAvail(bytes: Uint8Array, cur: MsgPackCursor, n: number) {
  if (cur.offset + n > bytes.length) throw new Error('truncated msgpack buffer')
}

function readU8(bytes: Uint8Array, cur: MsgPackCursor): number {
  ensureAvail(bytes, cur, 1)
  return bytes[cur.offset++]
}

function readU16(bytes: Uint8Array, view: DataView, cur: MsgPackCursor): number {
  ensureAvail(bytes, cur, 2)
  const v = view.getUint16(cur.offset, false)
  cur.offset += 2
  return v
}

function readU32(bytes: Uint8Array, view: DataView, cur: MsgPackCursor): number {
  ensureAvail(bytes, cur, 4)
  const v = view.getUint32(cur.offset, false)
  cur.offset += 4
  return v
}

function readMsgPackStr(bytes: Uint8Array, cur: MsgPackCursor, len: number): string {
  ensureAvail(bytes, cur, len)
  const slice = bytes.subarray(cur.offset, cur.offset + len)
  cur.offset += len
  return textDecoderFatal.decode(slice)
}

function readMsgPackBin(bytes: Uint8Array, cur: MsgPackCursor, len: number): string {
  ensureAvail(bytes, cur, len)
  const slice = bytes.subarray(cur.offset, cur.offset + len)
  cur.offset += len
  return `0x${bytesToHex(slice, 32).replace(/\s+/g, '')}`
}

function readMsgPackArray(bytes: Uint8Array, view: DataView, cur: MsgPackCursor, len: number): unknown[] {
  if (len > 4096) throw new Error('msgpack array too large')
  cur.depth += 1
  const arr: unknown[] = []
  for (let i = 0; i < len; i += 1) {
    arr.push(readMsgPackValue(bytes, view, cur))
  }
  cur.depth -= 1
  return arr
}

function readMsgPackMap(bytes: Uint8Array, view: DataView, cur: MsgPackCursor, len: number): Record<string, unknown> {
  if (len > 2048) throw new Error('msgpack map too large')
  cur.depth += 1
  const obj: Record<string, unknown> = {}
  for (let i = 0; i < len; i += 1) {
    const key = readMsgPackValue(bytes, view, cur)
    const val = readMsgPackValue(bytes, view, cur)
    obj[String(key)] = val
  }
  cur.depth -= 1
  return obj
}

export function decodeMessagePack(bytes: Uint8Array): { ok: true; value: unknown } | { ok: false } {
  if (bytes.length < 2) return { ok: false }
  const first = bytes[0]
  // Require container root (map or array) for auto-sniffing to avoid false positives on random bytes
  const isContainer =
    (first >= 0x80 && first <= 0x9f) ||
    first === 0xdc || first === 0xdd || first === 0xde || first === 0xdf
  if (!isContainer) return { ok: false }
  try {
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
    const cur: MsgPackCursor = { offset: 0, depth: 0 }
    const val = readMsgPackValue(bytes, view, cur)
    if (cur.offset !== bytes.length) return { ok: false }
    if (val && typeof val === 'object') {
      return { ok: true, value: val }
    }
    return { ok: false }
  } catch {
    return { ok: false }
  }
}

// ==================== 4. Protobuf 线格式标签解码器 ====================

function readProtobufVarint(bytes: Uint8Array, start: number): { value: bigint; next: number } | null {
  let result = 0n
  let shift = 0n
  let i = start
  while (i < bytes.length && i < start + 10) {
    const b = bytes[i++]
    result |= BigInt(b & 0x7f) << shift
    if ((b & 0x80) === 0) {
      return { value: result, next: i }
    }
    shift += 7n
  }
  return null
}

const WIRE_TYPE_LABELS: Record<number, string> = {
  0: 'Varint',
  1: 'Fixed64',
  2: 'Length-Delimited',
  5: 'Fixed32'
}

export function decodeProtobufWire(
  bytes: Uint8Array,
  fieldNameMap: Record<number, string> = {},
  depth = 0
): ProtobufDecodedField[] | null {
  if (bytes.length < 2 || depth > 5) return null
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const fields: ProtobufDecodedField[] = []
  let offset = 0
  let safety = 0

  while (offset < bytes.length && safety < 512) {
    safety += 1
    const tagRes = readProtobufVarint(bytes, offset)
    if (!tagRes) return null
    offset = tagRes.next
    const tagNum = Number(tagRes.value)
    if (!Number.isFinite(tagNum) || tagNum <= 0) return null
    const wireType = tagNum & 0x07
    const fieldNumber = tagNum >>> 3
    if (fieldNumber <= 0 || fieldNumber > 536870911) return null

    const fieldName = fieldNameMap[fieldNumber] || `field_${fieldNumber}`

    if (wireType === 0) {
      const valRes = readProtobufVarint(bytes, offset)
      if (!valRes) return null
      offset = valRes.next
      const big = valRes.value
      fields.push({
        fieldNumber,
        fieldName,
        wireType,
        wireTypeLabel: WIRE_TYPE_LABELS[0],
        value: big <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(big) : big.toString()
      })
    } else if (wireType === 1) {
      if (offset + 8 > bytes.length) return null
      const f64 = view.getFloat64(offset, true)
      const u64 = view.getBigUint64(offset, true)
      offset += 8
      fields.push({
        fieldNumber,
        fieldName,
        wireType,
        wireTypeLabel: WIRE_TYPE_LABELS[1],
        value: Number.isFinite(f64) && Math.abs(f64) > 1e-12 && Math.abs(f64) < 1e15
          ? f64
          : u64.toString()
      })
    } else if (wireType === 2) {
      const lenRes = readProtobufVarint(bytes, offset)
      if (!lenRes) return null
      const len = Number(lenRes.value)
      offset = lenRes.next
      if (len < 0 || offset + len > bytes.length) return null
      const slice = bytes.subarray(offset, offset + len)
      offset += len
      const printable = tryDecodePrintableUtf8(slice)
      let nested: ProtobufDecodedField[] | undefined
      if (printable === null && slice.length >= 2) {
        const sub = decodeProtobufWire(slice, {}, depth + 1)
        if (sub && sub.length > 0) nested = sub
      }
      fields.push({
        fieldNumber,
        fieldName,
        wireType,
        wireTypeLabel: WIRE_TYPE_LABELS[2],
        value: nested ? `<embedded message (${nested.length} fields)>` : (printable !== null ? printable : `0x${bytesToHex(slice, 32).replace(/\s+/g, '')}`),
        ...(nested ? { nested } : {})
      })
    } else if (wireType === 5) {
      if (offset + 4 > bytes.length) return null
      const f32 = view.getFloat32(offset, true)
      const u32 = view.getUint32(offset, true)
      offset += 4
      fields.push({
        fieldNumber,
        fieldName,
        wireType,
        wireTypeLabel: WIRE_TYPE_LABELS[5],
        value: Number.isFinite(f32) && Math.abs(f32) > 1e-7 && Math.abs(f32) < 1e12
          ? Math.round(f32 * 1e6) / 1e6
          : u32
      })
    } else {
      // wireType 3, 4 (deprecated groups), 6, 7 -> reject for strict sniffing
      return null
    }
  }

  if (offset !== bytes.length || fields.length === 0) return null
  return fields
}

export function protobufFieldsToObject(fields: ProtobufDecodedField[]): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  for (const f of fields) {
    const val = f.nested ? protobufFieldsToObject(f.nested) : f.value
    if (f.fieldName in out) {
      const existing = out[f.fieldName]
      out[f.fieldName] = Array.isArray(existing) ? [...existing, val] : [existing, val]
    } else {
      out[f.fieldName] = val
    }
  }
  return out
}

export function parseCustomProtoFieldMap(text: string): Record<number, string> {
  const map: Record<number, string> = {}
  if (!text.trim()) return map
  // Support "1=user_id, 2=email" or JSON {"1":"user_id"} or proto syntax "string email = 2;"
  const trimmed = text.trim()
  if (trimmed.startsWith('{')) {
    try {
      const obj = JSON.parse(trimmed)
      for (const [k, v] of Object.entries(obj)) {
        const num = Number(k)
        if (Number.isInteger(num) && num > 0 && typeof v === 'string' && v.trim()) {
          map[num] = v.trim()
        }
      }
      return map
    } catch {
      // fall through
    }
  }
  for (const line of trimmed.split(/[\r\n,;]+/)) {
    const s = line.trim()
    if (!s) continue
    const eqPair = /^(\d+)\s*[:=]\s*([A-Za-z_][A-Za-z0-9_]*)$/.exec(s)
    if (eqPair) {
      map[Number(eqPair[1])] = eqPair[2]
      continue
    }
    const protoLine = /([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(\d+)/.exec(s)
    if (protoLine) {
      map[Number(protoLine[2])] = protoLine[1]
    }
  }
  return map
}

// ==================== 5. 统一自动嗅探与解码入口 ====================

function extractRawBytes(raw: unknown): {
  bytes: Uint8Array | null
  source: BinaryPayloadInspection['encodingSource']
} {
  if (raw instanceof Uint8Array) {
    return { bytes: raw, source: 'bytes' }
  }
  if (Array.isArray(raw) && raw.length > 0 && raw.every((n) => typeof n === 'number' && n >= 0 && n <= 255)) {
    return { bytes: new Uint8Array(raw), source: 'bytes' }
  }
  if (typeof raw !== 'string') {
    return { bytes: null, source: 'raw_text' }
  }
  const s = raw.trim()
  if (!s) return { bytes: null, source: 'raw_text' }

  if (HEX_0X_RE.test(s)) {
    return { bytes: hexToBytes(s), source: 'hex' }
  }
  if (PG_BYTEA_RE.test(s)) {
    return { bytes: hexToBytes(s), source: 'pg_bytea' }
  }
  if (BASE64_STD_RE.test(s) && s.length % 4 === 0) {
    const bytes = decodeBase64ToBytes(s)
    if (bytes && bytes.length >= 2) {
      return { bytes, source: 'base64' }
    }
  }
  if (BASE64_URL_RE.test(s) && (s.includes('-') || s.includes('_'))) {
    const bytes = decodeBase64ToBytes(s)
    if (bytes && bytes.length >= 2) {
      return { bytes, source: 'base64url' }
    }
  }
  return { bytes: null, source: 'raw_text' }
}

function buildEmptyInspection(raw: unknown): BinaryPayloadInspection {
  const txt = raw === null || raw === undefined ? '' : String(raw)
  return {
    detected: false,
    kind: 'PLAIN_TEXT',
    badgeLabel: '常规文本',
    encodingSource: 'raw_text',
    byteLength: txt.length,
    hexPreview: '',
    summary: '未命中常见二进制 / 压缩 / 序列化封装特征',
    decodedText: null,
    decodedJson: null,
    jwt: null,
    protobufFields: null,
    msgpackValue: null,
    compression: null,
    mediaMime: null,
    mediaDataUrl: null,
    warnings: []
  }
}

export function inspectBinaryPayloadSync(
  raw: unknown,
  protoFieldMap: Record<number, string> = {},
  nowEpochSec = Math.floor(Date.now() / 1000)
): BinaryPayloadInspection {
  // 1) JWT 优先识别
  if (typeof raw === 'string') {
    const jwt = decodeJwtToken(raw, nowEpochSec)
    if (jwt) {
      const combined = { header: jwt.header, payload: jwt.payload }
      return {
        detected: true,
        kind: 'JWT',
        badgeLabel: `JWT (${jwt.algorithm})`,
        encodingSource: 'jwt',
        byteLength: raw.trim().length,
        hexPreview: '',
        summary: `JWT 令牌 · 算法 ${jwt.algorithm} · ${jwt.statusMessage}`,
        decodedText: JSON.stringify(combined, null, 2),
        decodedJson: combined,
        jwt,
        protobufFields: null,
        msgpackValue: null,
        compression: null,
        mediaMime: null,
        mediaDataUrl: null,
        warnings: jwt.status === 'EXPIRED' ? ['当前 JWT 令牌已过期'] : []
      }
    }
  }

  const { bytes, source } = extractRawBytes(raw)
  if (!bytes || bytes.length === 0) {
    return buildEmptyInspection(raw)
  }

  const hexPreview = bytesToHex(bytes, 64)

  // 2) 压缩魔数识别 (Gzip / Zlib / Zstd / Snappy)
  const compAlgo = detectCompressionMagic(bytes)
  if (compAlgo) {
    const kindMap: Record<typeof compAlgo, BinaryPayloadKind> = {
      gzip: 'GZIP',
      deflate: 'ZLIB',
      zstd: 'ZSTD',
      snappy: 'SNAPPY'
    }
    const labelMap: Record<typeof compAlgo, string> = {
      gzip: 'Gzip 压缩流',
      deflate: 'Zlib 压缩流',
      zstd: 'Zstd 压缩流',
      snappy: 'Snappy 压缩流'
    }
    return {
      detected: true,
      kind: kindMap[compAlgo],
      badgeLabel: labelMap[compAlgo],
      encodingSource: source,
      byteLength: bytes.length,
      hexPreview,
      summary: `命中 ${labelMap[compAlgo]} 魔数头（压缩体积 ${bytes.length} B）`,
      decodedText: null,
      decodedJson: null,
      jwt: null,
      protobufFields: null,
      msgpackValue: null,
      compression: {
        algorithm: compAlgo,
        decompressedBytes: null,
        decompressedText: null,
        isJson: false,
        note: compAlgo === 'gzip' || compAlgo === 'deflate' ? '支持在线流式解压预览' : '检测到高速压缩帧头，请导出原始二进制文件查看'
      },
      mediaMime: null,
      mediaDataUrl: null,
      warnings: []
    }
  }

  // 3) 图片 / PDF 魔数识别
  const media = detectMediaMagic(bytes)
  if (media) {
    const dataUrl = media.kind === 'IMAGE' ? `data:${media.mime};base64,${encodeBytesToBase64(bytes)}` : null
    return {
      detected: true,
      kind: media.kind,
      badgeLabel: media.mime,
      encodingSource: source,
      byteLength: bytes.length,
      hexPreview,
      summary: `检测到 ${media.mime} 二进制内容（${bytes.length} B）`,
      decodedText: null,
      decodedJson: null,
      jwt: null,
      protobufFields: null,
      msgpackValue: null,
      compression: null,
      mediaMime: media.mime,
      mediaDataUrl: dataUrl,
      warnings: []
    }
  }

  // 4) 若为 Base64 解码得到可读 JSON 或 UTF-8 文本，优先展示文本/JSON（避免被误判为 Protobuf）
  const printable = tryDecodePrintableUtf8(bytes)
  if (printable !== null && (source === 'base64' || source === 'base64url')) {
    const jsonCheck = tryParseJsonString(printable)
    if (jsonCheck.ok) {
      return {
        detected: true,
        kind: 'BASE64_JSON',
        badgeLabel: 'Base64 → JSON',
        encodingSource: source,
        byteLength: bytes.length,
        hexPreview,
        summary: `Base64 编码的 JSON 对象（${bytes.length} B）`,
        decodedText: jsonCheck.pretty,
        decodedJson: jsonCheck.value,
        jwt: null,
        protobufFields: null,
        msgpackValue: null,
        compression: null,
        mediaMime: null,
        mediaDataUrl: null,
        warnings: []
      }
    }
    // 普通英文单词恰巧是 4 的倍数时避免误报为 Base64：要求原串含 = 或 +/ 或数字混合且解码结果仍可打印
    const rawStr = typeof raw === 'string' ? raw.trim() : ''
    const strongBase64Signal =
      rawStr.endsWith('=') ||
      rawStr.includes('+') ||
      rawStr.includes('/') ||
      rawStr.includes('_') ||
      rawStr.includes('-') ||
      (/\d/.test(rawStr) && /[A-Z]/.test(rawStr) && /[a-z]/.test(rawStr) && rawStr.length >= 12)
    if (strongBase64Signal) {
      return {
        detected: true,
        kind: 'BASE64_TEXT',
        badgeLabel: 'Base64 → UTF-8',
        encodingSource: source,
        byteLength: bytes.length,
        hexPreview,
        summary: `Base64 编码文本（解码后 ${bytes.length} B）`,
        decodedText: printable,
        decodedJson: null,
        jwt: null,
        protobufFields: null,
        msgpackValue: null,
        compression: null,
        mediaMime: null,
        mediaDataUrl: null,
        warnings: []
      }
    }
  }

  // 5) MessagePack 反序列化嗅探
  const mp = decodeMessagePack(bytes)
  if (mp.ok) {
    return {
      detected: true,
      kind: 'MSGPACK',
      badgeLabel: 'MessagePack',
      encodingSource: source,
      byteLength: bytes.length,
      hexPreview,
      summary: `MessagePack 序列化载荷（${bytes.length} B）`,
      decodedText: JSON.stringify(mp.value, null, 2),
      decodedJson: mp.value,
      jwt: null,
      protobufFields: null,
      msgpackValue: mp.value,
      compression: null,
      mediaMime: null,
      mediaDataUrl: null,
      warnings: []
    }
  }

  // 6) Protobuf 线格式标签解码
  const hasExplicitBinarySource = source === 'hex' || source === 'pg_bytea' || source === 'bytes' ||
    (typeof raw === 'string' && (raw.includes('=') || raw.includes('+') || raw.includes('/') || raw.length >= 12))
  if (hasExplicitBinarySource) {
    const pbFields = decodeProtobufWire(bytes, protoFieldMap)
    if (pbFields && pbFields.length > 0) {
      const pbObj = protobufFieldsToObject(pbFields)
      return {
        detected: true,
        kind: 'PROTOBUF',
        badgeLabel: `Protobuf (${pbFields.length} 字段)`,
        encodingSource: source,
        byteLength: bytes.length,
        hexPreview,
        summary: `Protobuf 线格式编码（共解码 ${pbFields.length} 个字段，${bytes.length} B）`,
        decodedText: JSON.stringify(pbObj, null, 2),
        decodedJson: pbObj,
        jwt: null,
        protobufFields: pbFields,
        msgpackValue: null,
        compression: null,
        mediaMime: null,
        mediaDataUrl: null,
        warnings: []
      }
    }
  }

  // 7) 兜底：若来源明确为 Hex / PG Bytea / 字节数组，则给出可读 Hex/UTF-8 诊断
  if (source === 'hex' || source === 'pg_bytea' || source === 'bytes') {
    const jsonCheck = printable ? tryParseJsonString(printable) : { ok: false as const }
    return {
      detected: true,
      kind: 'HEX_BINARY',
      badgeLabel: source === 'pg_bytea' ? 'PG Bytea 二进制' : 'Hex 二进制',
      encodingSource: source,
      byteLength: bytes.length,
      hexPreview,
      summary: `原始二进制载荷（${bytes.length} B）`,
      decodedText: jsonCheck.ok ? jsonCheck.pretty : (printable ?? textDecoderLoose.decode(bytes)),
      decodedJson: jsonCheck.ok ? jsonCheck.value : null,
      jwt: null,
      protobufFields: null,
      msgpackValue: null,
      compression: null,
      mediaMime: null,
      mediaDataUrl: null,
      warnings: []
    }
  }

  return buildEmptyInspection(raw)
}

export async function inspectBinaryPayload(
  raw: unknown,
  protoFieldMap: Record<number, string> = {},
  nowEpochSec = Math.floor(Date.now() / 1000)
): Promise<BinaryPayloadInspection> {
  const syncResult = inspectBinaryPayloadSync(raw, protoFieldMap, nowEpochSec)
  if (!syncResult.compression) return syncResult
  if (syncResult.compression.algorithm !== 'gzip' && syncResult.compression.algorithm !== 'deflate') {
    return syncResult
  }

  const { bytes } = extractRawBytes(raw)
  if (!bytes) return syncResult

  const unzipped = await decompressWithStream(bytes, syncResult.compression.algorithm)
  if (!unzipped) {
    return {
      ...syncResult,
      warnings: [...syncResult.warnings, '当前浏览器环境不支持在线流式解压或压缩数据不完整']
    }
  }

  const text = tryDecodePrintableUtf8(unzipped) ?? textDecoderLoose.decode(unzipped)
  const jsonCheck = tryParseJsonString(text)
  return {
    ...syncResult,
    summary: `${syncResult.badgeLabel} 解压成功：${bytes.length} B → ${unzipped.length} B`,
    decodedText: jsonCheck.ok ? jsonCheck.pretty : text,
    decodedJson: jsonCheck.ok ? jsonCheck.value : null,
    compression: {
      ...syncResult.compression,
      decompressedBytes: unzipped.length,
      decompressedText: jsonCheck.ok ? jsonCheck.pretty : text,
      isJson: jsonCheck.ok,
      note: `已完成在线流式解压（压缩率 ${bytes.length > 0 ? Math.round((1 - bytes.length / Math.max(1, unzipped.length)) * 100) : 0}%）`
    }
  }
}
