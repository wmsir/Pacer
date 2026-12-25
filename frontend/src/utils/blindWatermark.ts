export const WATERMARK_BIT_ZERO = '\u200B'
export const WATERMARK_BIT_ONE = '\u200C'
export const WATERMARK_START_SENTINEL = '\u200D\uFEFF'
export const WATERMARK_END_SENTINEL = '\uFEFF\u200D'

const WATERMARK_BLOCK_RE = /\u200D\uFEFF[\u200B\u200C]*\uFEFF\u200D/g
const WATERMARK_VERSION = 'v1'

export interface BlindWatermarkMeta {
  username: string
  tenantId?: string | number
  epochSec?: number
  sourceTag?: string
}

export interface DecodedBlindWatermark {
  version: string
  username: string
  tenantId: string
  epochSec: number
  sourceTag: string
  crc8: string
  valid: boolean
  rawPayload: string
}

export interface BlindWatermarkInspection {
  found: boolean
  valid: boolean
  tampered: boolean
  payload: DecodedBlindWatermark | null
}

function sanitizeField(value: string | number | undefined, fallback: string): string {
  const raw = value === undefined || value === null ? '' : String(value).trim()
  if (!raw) return fallback
  const cleaned = raw.replace(/\|/g, '_').replace(/[\r\n]+/g, '')
  return cleaned || fallback
}

/**
 * CRC-8 (polynomial 0x07, init 0x00, MSB-first) over UTF-8 bytes.
 * Matches backend BlindWatermarkCodec checksum calculation.
 */
export function computeCrc8Hex(input: string): string {
  const bytes = new TextEncoder().encode(input)
  let crc = 0
  for (let i = 0; i < bytes.length; i += 1) {
    crc ^= bytes[i]
    for (let bit = 0; bit < 8; bit += 1) {
      if ((crc & 0x80) !== 0) {
        crc = ((crc << 1) ^ 0x07) & 0xff
      } else {
        crc = (crc << 1) & 0xff
      }
    }
  }
  return crc.toString(16).padStart(2, '0')
}

function encodeBytesToZeroWidth(bytes: Uint8Array): string {
  const chars: string[] = []
  for (let i = 0; i < bytes.length; i += 1) {
    const byte = bytes[i]
    for (let bit = 7; bit >= 0; bit -= 1) {
      chars.push(((byte >> bit) & 1) === 1 ? WATERMARK_BIT_ONE : WATERMARK_BIT_ZERO)
    }
  }
  return `${WATERMARK_START_SENTINEL}${chars.join('')}${WATERMARK_END_SENTINEL}`
}

function decodeZeroWidthToBytes(bitChars: string): Uint8Array | null {
  if (!bitChars || bitChars.length % 8 !== 0) {
    return null
  }
  const byteLen = bitChars.length / 8
  const bytes = new Uint8Array(byteLen)
  for (let i = 0; i < byteLen; i += 1) {
    let value = 0
    for (let bit = 0; bit < 8; bit += 1) {
      const ch = bitChars[i * 8 + bit]
      if (ch === WATERMARK_BIT_ONE) {
        value = (value << 1) | 1
      } else if (ch === WATERMARK_BIT_ZERO) {
        value = value << 1
      } else {
        return null
      }
    }
    bytes[i] = value
  }
  return bytes
}

export function encodeBlindWatermark(meta: BlindWatermarkMeta): string
export function encodeBlindWatermark(
  username: string,
  tenantId?: string | number,
  epochSec?: number,
  sourceTag?: string
): string
export function encodeBlindWatermark(
  metaOrUsername: BlindWatermarkMeta | string,
  tenantIdArg?: string | number,
  epochSecArg?: number,
  sourceTagArg?: string
): string {
  const meta: BlindWatermarkMeta =
    typeof metaOrUsername === 'string'
      ? {
          username: metaOrUsername,
          tenantId: tenantIdArg,
          epochSec: epochSecArg,
          sourceTag: sourceTagArg
        }
      : metaOrUsername

  const username = sanitizeField(meta.username, 'anonymous')
  const tenantId = sanitizeField(meta.tenantId, '1')
  const epochSec =
    typeof meta.epochSec === 'number' && Number.isFinite(meta.epochSec)
      ? Math.floor(meta.epochSec)
      : Math.floor(Date.now() / 1000)
  const sourceTag = sanitizeField(meta.sourceTag, 'web')

  const body = `${WATERMARK_VERSION}|${username}|${tenantId}|${epochSec}|${sourceTag}`
  const checksum = computeCrc8Hex(body)
  const payload = `${body}|${checksum}`
  const bytes = new TextEncoder().encode(payload)
  return encodeBytesToZeroWidth(bytes)
}

/**
 * Embeds an invisible blind watermark cleanly into visible text without breaking
 * leading characters or UTF-16 surrogate pairs.
 */
export function embedBlindWatermark(visibleText: string, meta: BlindWatermarkMeta): string {
  const cleanText = stripBlindWatermark(visibleText || '')
  const watermark = encodeBlindWatermark(meta)
  if (!cleanText) {
    return watermark
  }
  const startIdx = cleanText.charCodeAt(0) === 0xfeff ? 1 : 0
  if (startIdx >= cleanText.length) {
    return `${cleanText}${watermark}`
  }
  const firstCodePoint = cleanText.codePointAt(startIdx)
  const insertOffset = startIdx + (firstCodePoint !== undefined && firstCodePoint > 0xffff ? 2 : 1)
  return `${cleanText.slice(0, insertOffset)}${watermark}${cleanText.slice(insertOffset)}`
}

function parseDecodedPayload(rawPayload: string): DecodedBlindWatermark | null {
  const parts = rawPayload.split('|')
  if (parts.length !== 6) return null
  const [version, username, tenantId, epochRaw, sourceTag, crc8] = parts
  if (version !== WATERMARK_VERSION) return null
  if (!/^\d+$/.test(epochRaw)) return null
  if (!/^[0-9a-fA-F]{2}$/.test(crc8)) return null

  const body = `${version}|${username}|${tenantId}|${epochRaw}|${sourceTag}`
  const expected = computeCrc8Hex(body)
  const valid = expected === crc8.toLowerCase()
  return {
    version,
    username,
    tenantId,
    epochSec: Number(epochRaw),
    sourceTag,
    crc8: crc8.toLowerCase(),
    valid,
    rawPayload
  }
}

/**
 * Inspects suspect text for zero-width blind watermarks, distinguishing between
 * absent, valid, and tampered watermarks.
 */
export function inspectBlindWatermark(text: string): BlindWatermarkInspection {
  if (!text) {
    return { found: false, valid: false, tampered: false, payload: null }
  }
  let searchFrom = 0
  let sawCandidate = false

  while (searchFrom < text.length) {
    const startIdx = text.indexOf(WATERMARK_START_SENTINEL, searchFrom)
    if (startIdx === -1) break
    const payloadStart = startIdx + WATERMARK_START_SENTINEL.length
    const endIdx = text.indexOf(WATERMARK_END_SENTINEL, payloadStart)
    if (endIdx === -1) {
      sawCandidate = true
      break
    }
    const nestedStart = text.indexOf(WATERMARK_START_SENTINEL, payloadStart)
    if (nestedStart !== -1 && nestedStart < endIdx) {
      sawCandidate = true
      searchFrom = nestedStart
      continue
    }
    sawCandidate = true
    const bitSlice = text.slice(payloadStart, endIdx)
    const bytes = decodeZeroWidthToBytes(bitSlice)
    if (bytes) {
      try {
        const rawPayload = new TextDecoder('utf-8', { fatal: true }).decode(bytes)
        const parsed = parseDecodedPayload(rawPayload)
        if (parsed && parsed.valid) {
          return { found: true, valid: true, tampered: false, payload: parsed }
        }
      } catch {
        // Invalid UTF-8 sequence indicates tampering; continue checking remaining blocks
      }
    }
    searchFrom = endIdx + WATERMARK_END_SENTINEL.length
  }

  return {
    found: sawCandidate,
    valid: false,
    tampered: sawCandidate,
    payload: null
  }
}

/**
 * Decodes and validates an invisible blind watermark embedded in text.
 * Returns null when no watermark is present or when CRC-8 integrity verification fails.
 */
export function decodeBlindWatermark(text: string): DecodedBlindWatermark | null {
  const result = inspectBlindWatermark(text)
  return result.valid ? result.payload : null
}

/**
 * Removes all invisible blind watermark blocks from text, restoring the clean visible string.
 */
export function stripBlindWatermark(text: string): string {
  if (!text) return ''
  return text.replace(WATERMARK_BLOCK_RE, '')
}
