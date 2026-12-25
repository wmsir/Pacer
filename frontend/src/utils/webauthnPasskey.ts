export interface PasskeyCredentialSummary {
  id: number | string
  credentialId: string
  deviceName?: string
  name?: string
  algorithm?: string
  signCount?: number
  transports?: string | string[]
  lastUsedAt?: string | number | null
  createdAt?: string | number | null
}

export interface PasskeyListPayload {
  credentials: PasskeyCredentialSummary[]
  rpId?: string
  userId?: string
}

export interface PasskeyStepUpVerifyResult {
  stepUpToken: string
  expiresAt?: string
  ttlSeconds?: number
  actionCode?: string
  targetRef?: string
  verifyMethod?: string
}

export interface PasskeyHttpClient {
  get: (url: string, config?: any) => Promise<any>
  post: (url: string, data?: any, config?: any) => Promise<any>
  delete: (url: string, config?: any) => Promise<any>
}

export interface PasskeyCallOptions {
  httpClient?: PasskeyHttpClient
  apiBase?: string
}

const DEFAULT_API_BASE = '/pacer/api'
const BASE64URL_RE = /^[A-Za-z0-9_-]+$/

let activeAssertionAbortController: AbortController | null = null

/**
 * Validates that a string is strictly unpadded Base64URL per WebAuthn spec.
 */
export function isValidBase64Url(value: unknown): value is string {
  return (
    typeof value === 'string' &&
    value.length > 0 &&
    value.length % 4 !== 1 &&
    BASE64URL_RE.test(value)
  )
}

/**
 * Encodes an ArrayBuffer or TypedArray into an unpadded Base64URL string.
 * Works identically in browser and Node.js runtimes.
 */
export function bufferToBase64Url(input: ArrayBuffer | ArrayBufferView): string {
  const bytes =
    input instanceof ArrayBuffer
      ? new Uint8Array(input)
      : new Uint8Array(input.buffer, input.byteOffset, input.byteLength)

  if (bytes.byteLength === 0) return ''

  let binary = ''
  const chunkSize = 0x2000
  for (let i = 0; i < bytes.byteLength; i += chunkSize) {
    const slice = bytes.subarray(i, i + chunkSize)
    binary += String.fromCharCode(...slice)
  }

  let base64: string
  if (typeof btoa === 'function') {
    base64 = btoa(binary)
  } else if (typeof (globalThis as any).Buffer === 'function') {
    base64 = (globalThis as any).Buffer.from(bytes).toString('base64')
  } else {
    throw new Error('当前运行环境缺少 Base64 编码能力')
  }

  return base64.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

/**
 * Decodes an unpadded (or padded) Base64URL string into an ArrayBuffer.
 * Works identically in browser and Node.js runtimes.
 */
export function base64UrlToBuffer(base64Url: string): ArrayBuffer {
  const trimmed = String(base64Url || '').trim()
  if (!trimmed) {
    return new ArrayBuffer(0)
  }

  const normalized = trimmed.replace(/-/g, '+').replace(/_/g, '/')
  const padNeeded = (4 - (normalized.length % 4)) % 4
  const padded = normalized + '='.repeat(padNeeded)

  if (typeof atob === 'function') {
    const binary = atob(padded)
    const out = new Uint8Array(binary.length)
    for (let i = 0; i < binary.length; i += 1) {
      out[i] = binary.charCodeAt(i)
    }
    return out.buffer
  }

  if (typeof (globalThis as any).Buffer === 'function') {
    const buf = (globalThis as any).Buffer.from(padded, 'base64')
    const out = new Uint8Array(buf.length)
    out.set(buf)
    return out.buffer
  }

  throw new Error('当前运行环境缺少 Base64 解码能力')
}

/**
 * Checks whether the current browser runtime supports WebAuthn Passkeys
 * inside a Secure Context (HTTPS or localhost).
 */
export function isWebAuthnSupported(): boolean {
  if (typeof window === 'undefined' || typeof navigator === 'undefined') {
    return false
  }
  if (!window.isSecureContext) {
    return false
  }
  if (typeof window.PublicKeyCredential === 'undefined') {
    return false
  }
  return (
    Boolean(navigator.credentials) &&
    typeof navigator.credentials.create === 'function' &&
    typeof navigator.credentials.get === 'function'
  )
}

/**
 * Progressive capability check for platform Passkey / biometric authenticators.
 * Prefers PublicKeyCredential.getClientCapabilities() with safe fallback.
 */
export async function checkPasskeyPlatformCapability(): Promise<boolean> {
  if (!isWebAuthnSupported()) return false
  const pkc = window.PublicKeyCredential as any
  try {
    if (typeof pkc.getClientCapabilities === 'function') {
      const caps = await pkc.getClientCapabilities()
      if (caps && typeof caps.passkeyPlatformAuthenticator === 'boolean') {
        return caps.passkeyPlatformAuthenticator
      }
    }
    if (typeof pkc.isUserVerifyingPlatformAuthenticatorAvailable === 'function') {
      return Boolean(await pkc.isUserVerifyingPlatformAuthenticatorAvailable())
    }
  } catch {
    // Non-fatal: roaming hardware keys (USB/NFC) may still work
  }
  return true
}

function readCookieValue(name: string): string {
  if (typeof document === 'undefined' || !document.cookie) return ''
  const prefix = `${name}=`
  for (const part of document.cookie.split(';')) {
    const trimmed = part.trim()
    if (trimmed.startsWith(prefix)) {
      try {
        return decodeURIComponent(trimmed.slice(prefix.length))
      } catch {
        return trimmed.slice(prefix.length)
      }
    }
  }
  return ''
}

function readStoredBearerToken(): string {
  if (typeof localStorage === 'undefined') return ''
  try {
    return (
      localStorage.getItem('wmdb_token') ||
      localStorage.getItem('pacer_token') ||
      localStorage.getItem('fwpt_token') ||
      localStorage.getItem('fwpt_auth_token') ||
      ''
    )
  } catch {
    return ''
  }
}

async function apiRequest<T = any>(
  method: 'GET' | 'POST' | 'DELETE',
  path: string,
  body?: Record<string, any>,
  options?: PasskeyCallOptions
): Promise<{ data: T; status: number }> {
  if (options?.httpClient) {
    let res: any
    if (method === 'GET') {
      res = await options.httpClient.get(path, { silentError: true })
    } else if (method === 'DELETE') {
      res = await options.httpClient.delete(path, { silentError: true })
    } else {
      res = await options.httpClient.post(path, body ?? {}, { silentError: true })
    }
    const unwrapped = res && typeof res === 'object' && 'data' in res ? res.data : res
    return { data: unwrapped as T, status: 200 }
  }

  const base = (options?.apiBase || DEFAULT_API_BASE).replace(/\/+$/, '')
  const url = `${base}${path.startsWith('/') ? path : '/' + path}`
  const headers: Record<string, string> = {
    Accept: 'application/json'
  }
  const token = readStoredBearerToken()
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }
  if (method !== 'GET') {
    headers['Content-Type'] = 'application/json'
    const csrf = readCookieValue('PACER_CSRF_TOKEN')
    if (csrf) {
      headers['X-Pacer-CSRF'] = csrf
    }
  }

  const resp = await fetch(url, {
    method,
    credentials: 'include',
    headers,
    body: method === 'POST' ? JSON.stringify(body ?? {}) : undefined
  })

  let parsed: any = null
  const text = await resp.text()
  if (text) {
    try {
      parsed = JSON.parse(text)
    } catch {
      parsed = { message: text }
    }
  }

  if (!resp.ok) {
    const err: any = new Error(parsed?.message || `请求失败 (HTTP ${resp.status})`)
    err.status = resp.status
    err.code = parsed?.code
    throw err
  }

  if (parsed && typeof parsed === 'object' && parsed.code && parsed.code !== 200 && parsed.code !== '00000') {
    const err: any = new Error(parsed.message || '安全密钥校验服务返回异常')
    err.status = resp.status
    err.code = parsed.code
    throw err
  }

  const payload = parsed && typeof parsed === 'object' && 'data' in parsed ? parsed.data : parsed
  return { data: payload as T, status: resp.status }
}

function mapCoseAlgToName(alg?: number | null): string {
  if (alg === -7) return 'ES256'
  if (alg === -257) return 'RS256'
  if (alg === -8) return 'EdDSA'
  if (alg === -35) return 'ES384'
  if (alg === -36) return 'ES512'
  return 'ES256'
}

function mapWebAuthnError(err: any, action: 'register' | 'verify'): Error {
  const name = String(err?.name || '')
  if (name === 'InvalidStateError') {
    return new Error('该设备或安全密钥已绑定到当前账号，无需重复绑定')
  }
  if (name === 'NotAllowedError') {
    return new Error(
      action === 'register'
        ? '已取消安全密钥 / 生物识别绑定，或操作等待超时'
        : '已取消指纹 / 面容 / 安全密钥验证，可重试或改用 6 位动态口令'
    )
  }
  if (name === 'AbortError') {
    return new Error('当前安全密钥验证已中断，请重新发起')
  }
  if (name === 'SecurityError') {
    return new Error('当前访问域名或 HTTPS 安全上下文与安全密钥策略不匹配')
  }
  if (err instanceof Error) return err
  return new Error(String(err || '安全密钥操作失败'))
}

function parseCreationOptions(raw: any): PublicKeyCredentialCreationOptions {
  const pkc = window.PublicKeyCredential as any
  if (typeof pkc?.parseCreationOptionsFromJSON === 'function') {
    try {
      return pkc.parseCreationOptionsFromJSON(raw)
    } catch {
      // Fall back to explicit Base64URL conversion for partial server payloads
    }
  }

  const excludeCredentials: PublicKeyCredentialDescriptor[] = Array.isArray(raw.excludeCredentials)
    ? raw.excludeCredentials.map((cred: any) => ({
        type: cred.type || 'public-key',
        id: typeof cred.id === 'string' ? base64UrlToBuffer(cred.id) : cred.id,
        transports: Array.isArray(cred.transports) ? cred.transports : undefined
      }))
    : []

  const pubKeyCredParams: PublicKeyCredentialParameters[] =
    Array.isArray(raw.pubKeyCredParams) && raw.pubKeyCredParams.length > 0
      ? raw.pubKeyCredParams
      : [
          { type: 'public-key', alg: -7 },
          { type: 'public-key', alg: -257 }
        ]

  return {
    challenge: typeof raw.challenge === 'string' ? base64UrlToBuffer(raw.challenge) : raw.challenge,
    rp: raw.rp,
    user: {
      id: typeof raw.user?.id === 'string' ? base64UrlToBuffer(raw.user.id) : raw.user?.id,
      name: raw.user?.name || '',
      displayName: raw.user?.displayName || raw.user?.name || ''
    },
    pubKeyCredParams,
    timeout: Number(raw.timeout || 60000),
    attestation: raw.attestation || 'none',
    excludeCredentials,
    authenticatorSelection: raw.authenticatorSelection || {
      residentKey: 'preferred',
      userVerification: 'preferred'
    }
  }
}

function parseRequestOptions(raw: any): PublicKeyCredentialRequestOptions {
  const pkc = window.PublicKeyCredential as any
  if (typeof pkc?.parseRequestOptionsFromJSON === 'function') {
    try {
      return pkc.parseRequestOptionsFromJSON(raw)
    } catch {
      // Fall back to explicit Base64URL conversion
    }
  }

  const allowCredentials: PublicKeyCredentialDescriptor[] = Array.isArray(raw.allowCredentials)
    ? raw.allowCredentials.map((cred: any) => ({
        type: cred.type || 'public-key',
        id: typeof cred.id === 'string' ? base64UrlToBuffer(cred.id) : cred.id,
        transports: Array.isArray(cred.transports) ? cred.transports : undefined
      }))
    : []

  return {
    challenge: typeof raw.challenge === 'string' ? base64UrlToBuffer(raw.challenge) : raw.challenge,
    rpId: raw.rpId,
    timeout: Number(raw.timeout || 60000),
    userVerification: raw.userVerification || 'preferred',
    allowCredentials
  }
}

async function signalUnknownCredentialSafe(rpId: string | undefined, credentialId: string): Promise<void> {
  if (typeof window === 'undefined') return
  const pkc = window.PublicKeyCredential as any
  if (!pkc || typeof pkc.signalUnknownCredential !== 'function') return
  if (!rpId || !isValidBase64Url(credentialId)) return
  try {
    await pkc.signalUnknownCredential({ rpId, credentialId })
  } catch (err) {
    console.warn('Passkey signalUnknownCredential sync skipped:', err)
  }
}

/**
 * Progressively synchronizes accepted credential IDs with the user's password manager.
 * Requires server-provided rpId and unpadded Base64URL userId/credentialIds.
 */
export async function syncAcceptedPasskeyCredentials(
  rpId: string | undefined,
  userId: string | undefined,
  credentialIds: string[]
): Promise<void> {
  if (typeof window === 'undefined') return
  const pkc = window.PublicKeyCredential as any
  if (!pkc || typeof pkc.signalAllAcceptedCredentials !== 'function') return
  if (!rpId || !isValidBase64Url(userId) || !credentialIds.every(isValidBase64Url)) {
    return
  }
  try {
    await pkc.signalAllAcceptedCredentials({
      rpId,
      userId,
      allAcceptedCredentialIds: credentialIds
    })
  } catch (err) {
    console.warn('Passkey signalAllAcceptedCredentials sync warning:', err)
  }
}

/**
 * Lists registered Passkeys for the currently authenticated user.
 */
export async function listMyPasskeys(options?: PasskeyCallOptions): Promise<PasskeyListPayload> {
  const { data } = await apiRequest<any>('GET', '/v1/compliance/passkey/credentials', undefined, options)
  if (Array.isArray(data)) {
    return { credentials: data }
  }
  const list = Array.isArray(data?.credentials)
    ? data.credentials
    : Array.isArray(data?.items)
      ? data.items
      : []
  return {
    credentials: list,
    rpId: typeof data?.rpId === 'string' ? data.rpId : undefined,
    userId: typeof data?.userId === 'string' ? data.userId : undefined
  }
}

/**
 * Deletes a registered Passkey credential owned by the authenticated user.
 */
export async function deleteMyPasskey(
  id: number | string,
  options?: PasskeyCallOptions
): Promise<void> {
  await apiRequest('DELETE', `/v1/compliance/passkey/credentials/${encodeURIComponent(String(id))}`, undefined, options)
}

async function apiPostWithFallback<T = any>(
  primaryPath: string,
  fallbackPath: string,
  body?: Record<string, any>,
  options?: PasskeyCallOptions
): Promise<{ data: T; status: number }> {
  try {
    return await apiRequest<T>('POST', primaryPath, body, options)
  } catch (err: any) {
    const status = err?.status ?? err?.response?.status
    if (status === 404 && fallbackPath && fallbackPath !== primaryPath) {
      return await apiRequest<T>('POST', fallbackPath, body, options)
    }
    throw err
  }
}

/**
 * Registers a new platform biometric or roaming FIDO2 security key (Passkey)
 * for the signed-in user:
 *   1. POST /v1/compliance/passkey/register/options (with /register/begin alias fallback)
 *   2. navigator.credentials.create(...)
 *   3. Extract SPKI public key via response.getPublicKey()
 *   4. POST /v1/compliance/passkey/register/verify (with /register/finish alias fallback)
 */
export async function registerBrowserPasskey(
  deviceName?: string,
  options?: PasskeyCallOptions
): Promise<PasskeyCredentialSummary> {
  if (!isWebAuthnSupported()) {
    throw new Error('当前浏览器环境不支持安全密钥 / Passkey，请通过 HTTPS 或本地安全地址访问')
  }

  const { data: rawOptions } = await apiPostWithFallback<any>(
    '/v1/compliance/passkey/register/options',
    '/v1/compliance/passkey/register/begin',
    { deviceName: deviceName?.trim() || undefined },
    options
  )

  const publicKeyOptions = parseCreationOptions(rawOptions?.publicKey ?? rawOptions)
  const serverRpId =
    publicKeyOptions.rp?.id || rawOptions?.publicKey?.rp?.id || rawOptions?.rp?.id || undefined

  let credential: Credential | null = null
  try {
    credential = await navigator.credentials.create({ publicKey: publicKeyOptions })
  } catch (err) {
    throw mapWebAuthnError(err, 'register')
  }

  if (!credential || credential.type !== 'public-key') {
    throw new Error('未获取到有效的安全密钥凭据，请重试')
  }

  const pkCred = credential as PublicKeyCredential
  const attestation = pkCred.response as AuthenticatorAttestationResponse
  const credentialId = pkCred.id || bufferToBase64Url(pkCred.rawId)

  const spkiBuffer = typeof attestation.getPublicKey === 'function' ? attestation.getPublicKey() : null
  if (!spkiBuffer) {
    throw new Error('当前浏览器版本无法导出标准 SPKI 公钥，请升级浏览器版本或改用 6 位动态口令')
  }
  const publicKeySpkiB64 = bufferToBase64Url(spkiBuffer)
  const algorithm = mapCoseAlgToName(
    typeof attestation.getPublicKeyAlgorithm === 'function'
      ? attestation.getPublicKeyAlgorithm()
      : -7
  )
  const authDataBuf =
    typeof attestation.getAuthenticatorData === 'function' ? attestation.getAuthenticatorData() : null
  const authenticatorDataB64 = authDataBuf ? bufferToBase64Url(authDataBuf) : ''
  const clientDataJsonB64 = bufferToBase64Url(attestation.clientDataJSON)
  const transportsList =
    typeof attestation.getTransports === 'function' ? attestation.getTransports() : []
  const transports = Array.isArray(transportsList) ? transportsList.join(',') : ''

  const verifyPayload = {
    credentialId,
    publicKeySpki: publicKeySpkiB64,
    publicKeySpkiB64,
    algorithm,
    clientDataJson: clientDataJsonB64,
    clientDataJsonB64,
    authenticatorData: authenticatorDataB64,
    authenticatorDataB64,
    attestationObject: bufferToBase64Url(attestation.attestationObject),
    deviceName: (deviceName || '').trim() || '本机安全密钥 / 生物识别',
    transports
  }

  try {
    const { data: saved } = await apiPostWithFallback<PasskeyCredentialSummary>(
      '/v1/compliance/passkey/register/verify',
      '/v1/compliance/passkey/register/finish',
      verifyPayload,
      options
    )
    return saved
  } catch (serverErr) {
    await signalUnknownCredentialSafe(serverRpId, credentialId)
    throw serverErr
  }
}

/**
 * Verifies a registered Passkey for Step-Up MFA reauthentication:
 *   1. POST /v1/compliance/passkey/step-up/options
 *   2. navigator.credentials.get(...)
 *   3. POST /v1/compliance/passkey/step-up/verify
 * Returns `{ stepUpToken, ... }` compatible with the `X-Pacer-Step-Up` header.
 */
export async function verifyPasskeyForStepUp(
  actionCode: string,
  targetRef?: string,
  options?: PasskeyCallOptions
): Promise<PasskeyStepUpVerifyResult> {
  if (!isWebAuthnSupported()) {
    throw new Error('当前浏览器环境不支持安全密钥 / Passkey 验证')
  }

  // Cancel any stale pending assertion prompt before initiating a new one
  if (activeAssertionAbortController) {
    activeAssertionAbortController.abort()
  }
  const abortController = new AbortController()
  activeAssertionAbortController = abortController

  const { data: rawOptions } = await apiPostWithFallback<any>(
    '/v1/compliance/passkey/step-up/options',
    '/v1/compliance/passkey/step-up/begin',
    {
      actionCode,
      targetRef: targetRef || undefined
    },
    options
  )

  const publicKeyOptions = parseRequestOptions(rawOptions?.publicKey ?? rawOptions)
  const serverRpId =
    publicKeyOptions.rpId || rawOptions?.publicKey?.rpId || rawOptions?.rpId || undefined

  let credential: Credential | null = null
  try {
    credential = await navigator.credentials.get({
      publicKey: publicKeyOptions,
      signal: abortController.signal
    })
  } catch (err) {
    throw mapWebAuthnError(err, 'verify')
  } finally {
    if (activeAssertionAbortController === abortController) {
      activeAssertionAbortController = null
    }
  }

  if (!credential || credential.type !== 'public-key') {
    throw new Error('未获取到有效的安全密钥签名响应')
  }

  const pkCred = credential as PublicKeyCredential
  const assertion = pkCred.response as AuthenticatorAssertionResponse
  const credentialId = pkCred.id || bufferToBase64Url(pkCred.rawId)
  const clientDataJsonB64 = bufferToBase64Url(assertion.clientDataJSON)
  const authenticatorDataB64 = bufferToBase64Url(assertion.authenticatorData)
  const signatureB64 = bufferToBase64Url(assertion.signature)

  try {
    const { data: verified } = await apiRequest<any>(
      'POST',
      '/v1/compliance/passkey/step-up/verify',
      {
        actionCode,
        targetRef: targetRef || undefined,
        credentialId,
        clientDataJson: clientDataJsonB64,
        clientDataJsonB64,
        authenticatorData: authenticatorDataB64,
        authenticatorDataB64,
        signature: signatureB64,
        signatureB64,
        userHandle: assertion.userHandle ? bufferToBase64Url(assertion.userHandle) : undefined
      },
      options
    )

    const token = String(verified?.stepUpToken || verified?.token || '').trim()
    if (!token) {
      throw new Error('安全密钥核验服务未返回有效授权令牌')
    }
    return {
      stepUpToken: token,
      expiresAt: verified?.expiresAt,
      ttlSeconds: verified?.ttlSeconds,
      actionCode: verified?.actionCode || actionCode,
      targetRef: verified?.targetRef ?? targetRef,
      verifyMethod: verified?.verifyMethod || 'PASSKEY'
    }
  } catch (serverErr: any) {
    if (serverErr?.status === 404) {
      await signalUnknownCredentialSafe(serverRpId, credentialId)
    }
    throw serverErr
  }
}
