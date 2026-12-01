/**
 * 稳骥 PacerSQL · 华为鸿蒙 PC (HarmonyOS 5+ / API 12+ 2in1) ArkWeb 原生桥接层
 *
 * 运行在鸿蒙 PC 原生容器 (.hap/.app) 中时，宿主通过 javaScriptProxy 注入
 * `window.__PACER_HARMONY__`，提供：
 * - 隐私协议同意状态持久化与原生网络闸门（同意前零联网）
 * - `@kit.NetworkKit` 原生 HTTP 请求代理（彻底免除跨源 CORS 限制，支持官方节点与企业私有节点）
 * - `@kit.CoreFileKit` 原生 DocumentViewPicker 文件打开与导出保存
 * - 外部浏览器链接跳转、窗口控制、退出应用与 `.sql` 文件关联打开
 */

export interface PacerNativeHttpRequest {
  url: string
  method: string
  headers?: Record<string, string>
  body?: string
  bodyBase64?: string
  timeoutMs?: number
}

export interface PacerNativeHttpResponse {
  ok: boolean
  status: number
  headers?: Record<string, string>
  body?: string
  error?: string
}

export interface PacerOpenedLocalFile {
  ok?: boolean
  name?: string
  content?: string
  uri?: string
  error?: string
}

export interface PacerHarmonyBridgeApi {
  readonly platform?: 'harmonyos-pc'
  readonly appVersion?: string
  getPlatform?: () => string
  getAppVersion?: () => string
  readPrivacyAccepted?: () => boolean
  revokePrivacyConsent?: () => boolean
  readServerUrl?: () => string
  writeServerUrl?: (url: string) => boolean
  consumePendingOpenFile?: () => string
  probeServerHealth?: (origin: string) => Promise<string> | string
  httpRequest?: (requestJson: string) => Promise<string> | string
  saveFile?: (filename: string, contentBase64: string, mimeType: string) => Promise<string> | string
  openTextFile?: () => Promise<string> | string
  openExternalUrl?: (url: string) => Promise<boolean> | boolean
  windowAction?: (action: 'minimize' | 'toggleMaximize' | 'close') => Promise<void> | void
  exitApp?: () => Promise<void> | void
}

declare global {
  interface Window {
    __PACER_HARMONY__?: PacerHarmonyBridgeApi
  }
}

export const DEFAULT_HARMONY_SERVER_ORIGIN = 'https://fwpt.cn'
const SERVER_URL_STORAGE_KEY = 'pacer_harmony_server_origin'

export function getHarmonyBridge(): PacerHarmonyBridgeApi | null {
  if (typeof window === 'undefined') return null
  const bridge = window.__PACER_HARMONY__
  if (
    bridge &&
    (bridge.platform === 'harmonyos-pc' ||
      typeof bridge.httpRequest === 'function' ||
      (typeof bridge.getPlatform === 'function' && bridge.getPlatform() === 'harmonyos-pc'))
  ) {
    return bridge
  }
  return null
}

export function isHarmonyRuntime(): boolean {
  return getHarmonyBridge() !== null
}

export function isHarmonyBuildMode(): boolean {
  return import.meta.env.MODE === 'harmony' || isHarmonyRuntime()
}

export function getHarmonyAppVersion(): string {
  const bridge = getHarmonyBridge()
  try {
    const v = bridge?.getAppVersion?.() || bridge?.appVersion
    if (v && typeof v === 'string') return v
  } catch {
    // fallback
  }
  return '1.0.0'
}

const IPV4_PRIVATE_10_RE =
  /^10\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)$/
const IPV4_PRIVATE_192_RE =
  /^192\.168\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)$/
const IPV4_PRIVATE_172_RE =
  /^172\.(1[6-9]|2\d|3[0-1])\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)$/

const MAX_HARMONY_SAVE_BYTES = 20 * 1024 * 1024

export function normalizeServerOrigin(raw: string): { ok: true; origin: string } | { ok: false; message: string } {
  const trimmed = String(raw || '').trim().replace(/\/+$/, '')
  if (!trimmed) {
    return { ok: true, origin: DEFAULT_HARMONY_SERVER_ORIGIN }
  }
  if (/[\u0000-\u001f\u007f\\]/.test(trimmed)) {
    return { ok: false, message: '服务端地址包含非法控制字符或反斜杠，请重新输入' }
  }
  let parsed: URL
  try {
    parsed = new URL(trimmed)
  } catch {
    return { ok: false, message: '服务端地址格式无效，请输入完整地址（例如 https://fwpt.cn）' }
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    return { ok: false, message: '仅支持 HTTPS 或局域网 HTTP 协议地址' }
  }
  if (parsed.username || parsed.password) {
    return { ok: false, message: '服务端地址不允许包含内嵌账号或密码凭据' }
  }
  const host = parsed.hostname.toLowerCase()
  if (!host || host === '0.0.0.0' || host.startsWith('169.254.')) {
    return { ok: false, message: '禁止使用链路本地地址（169.254.*）或通配地址（0.0.0.0）作为服务端节点' }
  }
  const isPrivateOrLocal =
    host === 'localhost' ||
    host === '127.0.0.1' ||
    host === '[::1]' ||
    host === '::1' ||
    IPV4_PRIVATE_10_RE.test(host) ||
    IPV4_PRIVATE_192_RE.test(host) ||
    IPV4_PRIVATE_172_RE.test(host)
  if (parsed.protocol === 'http:' && !isPrivateOrLocal) {
    return { ok: false, message: '公网服务端地址必须使用 HTTPS 加密协议以保障数据安全' }
  }
  // 去掉尾部可能误填的 /pacer 或 /pacer/api，只保留规范源地址
  const origin = `${parsed.protocol}//${parsed.host.toLowerCase()}`
  return { ok: true, origin }
}

export function getHarmonyServerOrigin(): string {
  const bridge = getHarmonyBridge()
  if (bridge?.readServerUrl) {
    try {
      const fromNative = bridge.readServerUrl()
      if (fromNative && typeof fromNative === 'string') {
        const res = normalizeServerOrigin(fromNative)
        if (res.ok) return res.origin
      }
    } catch {
      // fallback to localStorage
    }
  }
  try {
    const stored = localStorage.getItem(SERVER_URL_STORAGE_KEY)
    if (stored) {
      const res = normalizeServerOrigin(stored)
      if (res.ok) return res.origin
    }
  } catch {
    // ignore
  }
  return DEFAULT_HARMONY_SERVER_ORIGIN
}

export function setHarmonyServerOrigin(raw: string): { ok: true; origin: string } | { ok: false; message: string } {
  const checked = normalizeServerOrigin(raw)
  if (!checked.ok) return checked
  const bridge = getHarmonyBridge()
  try {
    bridge?.writeServerUrl?.(checked.origin)
  } catch {
    // ignore native persist error
  }
  try {
    localStorage.setItem(SERVER_URL_STORAGE_KEY, checked.origin)
  } catch {
    // ignore storage quota
  }
  return checked
}

function bytesToBase64(bytes: Uint8Array): string {
  if (bytes.byteLength > MAX_HARMONY_SAVE_BYTES) {
    throw new Error('保存的文件体积超过单次安全上限（20 MB），请缩小导出范围后重试')
  }
  let bin = ''
  const chunk = 0x2000
  for (let i = 0; i < bytes.length; i += chunk) {
    const slice = bytes.subarray(i, i + chunk)
    bin += String.fromCharCode(...slice)
  }
  return btoa(bin)
}

export async function saveFileViaHarmony(
  filename: string,
  data: string | Uint8Array,
  mimeType = 'application/octet-stream'
): Promise<string | null> {
  const bridge = getHarmonyBridge()
  if (!bridge?.saveFile) return null
  const bytes = typeof data === 'string' ? new TextEncoder().encode(data) : data
  const b64 = bytesToBase64(bytes)
  const res = await bridge.saveFile(filename, b64, mimeType)
  return typeof res === 'string' && res.length > 0 ? res : null
}

function parseOpenedLocalFile(raw: unknown): PacerOpenedLocalFile | null {
  if (!raw || typeof raw !== 'string') return null
  try {
    const parsed = JSON.parse(raw) as PacerOpenedLocalFile
    if (!parsed || typeof parsed !== 'object') return null
    if (parsed.ok === false || (typeof parsed.error === 'string' && parsed.error.length > 0)) {
      return {
        ok: false,
        error: parsed.error || '读取本地文件失败'
      }
    }
    if (typeof parsed.content === 'string') {
      return {
        ok: true,
        name: typeof parsed.name === 'string' && parsed.name.trim() ? parsed.name : 'script.sql',
        content: parsed.content,
        uri: typeof parsed.uri === 'string' ? parsed.uri : undefined
      }
    }
  } catch {
    // user cancelled or parse error
  }
  return null
}

export async function openTextFileViaHarmony(): Promise<PacerOpenedLocalFile | null> {
  const bridge = getHarmonyBridge()
  if (!bridge?.openTextFile) return null
  try {
    const raw = await bridge.openTextFile()
    return parseOpenedLocalFile(raw)
  } catch (err: any) {
    return {
      ok: false,
      error: err?.message || '打开系统文件选择器失败'
    }
  }
}

export function consumePendingOpenFileViaHarmony(): PacerOpenedLocalFile | null {
  const bridge = getHarmonyBridge()
  if (!bridge?.consumePendingOpenFile) return null
  try {
    const raw = bridge.consumePendingOpenFile()
    return parseOpenedLocalFile(raw)
  } catch {
    return null
  }
}

export async function openExternalViaHarmony(url: string): Promise<boolean> {
  const bridge = getHarmonyBridge()
  if (!bridge?.openExternalUrl) return false
  try {
    return Boolean(await bridge.openExternalUrl(url))
  } catch {
    return false
  }
}

export function revokeHarmonyPrivacyConsent(): boolean {
  const bridge = getHarmonyBridge()
  if (!bridge?.revokePrivacyConsent) return false
  try {
    return Boolean(bridge.revokePrivacyConsent())
  } catch {
    return false
  }
}

export async function exitAppViaHarmony(): Promise<boolean> {
  const bridge = getHarmonyBridge()
  if (bridge?.exitApp) {
    try {
      await bridge.exitApp()
      return true
    } catch {
      // fall through
    }
  }
  if (bridge?.windowAction) {
    try {
      await bridge.windowAction('close')
      return true
    } catch {
      return false
    }
  }
  return false
}

export async function probeServerHealthViaHarmony(origin: string): Promise<PacerNativeHttpResponse> {
  const bridge = getHarmonyBridge()
  if (!bridge?.probeServerHealth) {
    return { ok: false, status: 0, error: '当前运行环境不支持鸿蒙原生节点健康探测' }
  }
  try {
    const raw = await bridge.probeServerHealth(origin)
    if (!raw || typeof raw !== 'string') {
      return { ok: false, status: 0, error: '节点健康探测未返回有效响应' }
    }
    return JSON.parse(raw) as PacerNativeHttpResponse
  } catch (err: any) {
    return {
      ok: false,
      status: 0,
      error: err?.message || '鸿蒙原生节点健康探测失败，请检查网络连接或服务端地址'
    }
  }
}

export async function requestViaHarmony(payload: PacerNativeHttpRequest): Promise<PacerNativeHttpResponse> {
  const bridge = getHarmonyBridge()
  if (!bridge?.httpRequest) {
    return { ok: false, status: 0, error: '当前运行环境不支持鸿蒙原生网络桥接' }
  }
  try {
    const raw = await bridge.httpRequest(JSON.stringify(payload))
    if (!raw || typeof raw !== 'string') {
      return { ok: false, status: 0, error: '网络请求未返回有效响应' }
    }
    return JSON.parse(raw) as PacerNativeHttpResponse
  } catch (err: any) {
    return {
      ok: false,
      status: 0,
      error: err?.message || '鸿蒙原生网络请求失败，请检查网络连接或服务端地址'
    }
  }
}
