import axios from 'axios'
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios'
import { ElMessage, ElNotification } from 'element-plus'
import { useUserStore } from '../store/user'
import router from '../router'
import { getHarmonyServerOrigin, isHarmonyRuntime, requestViaHarmony } from './harmony'
import {
  STEP_UP_HEADER,
  STEP_UP_REQUIRED_CODE,
  hasGlobalStepUpHandler,
  inferStepUpActionFromUrl,
  requestGlobalStepUpToken
} from './stepUpBus'

function flattenHeaders(rawHeaders: any): Record<string, string> {
  const out: Record<string, string> = {}
  if (!rawHeaders) return out
  const src = typeof rawHeaders.toJSON === 'function' ? rawHeaders.toJSON() : rawHeaders
  for (const [k, v] of Object.entries(src)) {
    if (v === undefined || v === null) continue
    out[k] = Array.isArray(v) ? v.join(', ') : String(v)
  }
  return out
}

const MAX_HARMONY_HTTP_PAYLOAD_BYTES = 16 * 1024 * 1024

function stripContentTypeHeaders(headers: Record<string, string>) {
  for (const key of Object.keys(headers)) {
    if (key.toLowerCase() === 'content-type') {
      delete headers[key]
    }
  }
}

function generateMultipartBoundary(): string {
  const rand = new Uint8Array(16)
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(rand)
  } else {
    for (let i = 0; i < rand.length; i += 1) {
      rand[i] = Math.floor(Math.random() * 256)
    }
  }
  const hex = Array.from(rand, b => b.toString(16).padStart(2, '0')).join('')
  return `----PacerHarmonyBoundary${hex}`
}

function buildFullHarmonyUrl(config: InternalAxiosRequestConfig): string {
  const origin = getHarmonyServerOrigin().replace(/\/+$/, '')
  let path = config.url || ''
  let fullUrl: string
  if (/^https?:\/\//i.test(path)) {
    fullUrl = path
  } else {
    const base = (config.baseURL || '/pacer/api').replace(/\/+$/, '')
    if (!path.startsWith('/')) {
      path = '/' + path
    }
    fullUrl = `${origin}${base}${path}`
  }
  if (config.params && typeof config.params === 'object') {
    const usp = new URLSearchParams()
    for (const [k, v] of Object.entries(config.params)) {
      if (v === undefined || v === null) continue
      if (Array.isArray(v)) {
        v.forEach(item => usp.append(k, String(item)))
      } else {
        usp.append(k, String(v))
      }
    }
    const qs = usp.toString()
    if (qs) {
      fullUrl += (fullUrl.includes('?') ? '&' : '?') + qs
    }
  }
  return fullUrl
}

async function encodeBodyForHarmony(
  data: any,
  headers: Record<string, string>
): Promise<{ body?: string; bodyBase64?: string }> {
  if (data === undefined || data === null) return {}
  const enc = new TextEncoder()
  if (typeof FormData !== 'undefined' && data instanceof FormData) {
    const boundary = generateMultipartBoundary()
    const chunks: Uint8Array[] = []
    let total = 0
    const pushChunk = (chunk: Uint8Array) => {
      total += chunk.byteLength
      if (total > MAX_HARMONY_HTTP_PAYLOAD_BYTES) {
        throw new Error('上传内容超过单次安全传输上限（16 MB）')
      }
      chunks.push(chunk)
    }
    for (const [key, val] of data.entries()) {
      const safeKey = key.replace(/[\r\n"]/g, '_')
      if (typeof val === 'string') {
        pushChunk(
          enc.encode(`--${boundary}\r\nContent-Disposition: form-data; name="${safeKey}"\r\n\r\n${val}\r\n`)
        )
      } else if (val instanceof Blob) {
        const fname = ((val as File).name || 'upload.bin').replace(/[\r\n]/g, '')
        const safeFname = fname.replace(/["\\]/g, '_')
        const mime = (val.type || 'application/octet-stream').replace(/[\r\n]/g, '')
        if (val.size > MAX_HARMONY_HTTP_PAYLOAD_BYTES) {
          throw new Error('上传内容超过单次安全传输上限（16 MB）')
        }
        const ab = await val.arrayBuffer()
        pushChunk(
          enc.encode(
            `--${boundary}\r\nContent-Disposition: form-data; name="${safeKey}"; filename="${safeFname}"; filename*=UTF-8''${encodeURIComponent(fname)}\r\nContent-Type: ${mime}\r\n\r\n`
          )
        )
        pushChunk(new Uint8Array(ab))
        pushChunk(enc.encode('\r\n'))
      }
    }
    pushChunk(enc.encode(`--${boundary}--\r\n`))
    const merged = new Uint8Array(total)
    let offset = 0
    for (const c of chunks) {
      merged.set(c, offset)
      offset += c.byteLength
    }
    let bin = ''
    for (let i = 0; i < merged.length; i += 0x2000) {
      bin += String.fromCharCode(...merged.subarray(i, i + 0x2000))
    }
    stripContentTypeHeaders(headers)
    headers['Content-Type'] = `multipart/form-data; boundary=${boundary}`
    return { bodyBase64: btoa(bin) }
  }
  if (typeof URLSearchParams !== 'undefined' && data instanceof URLSearchParams) {
    const bodyStr = data.toString()
    if (enc.encode(bodyStr).byteLength > MAX_HARMONY_HTTP_PAYLOAD_BYTES) {
      throw new Error('请求体超过单次安全传输上限（16 MB）')
    }
    if (!Object.keys(headers).some(k => k.toLowerCase() === 'content-type')) {
      headers['Content-Type'] = 'application/x-www-form-urlencoded;charset=utf-8'
    }
    return { body: bodyStr }
  }
  if (typeof data === 'string') {
    if (enc.encode(data).byteLength > MAX_HARMONY_HTTP_PAYLOAD_BYTES) {
      throw new Error('请求体超过单次安全传输上限（16 MB）')
    }
    return { body: data }
  }
  const serialized = JSON.stringify(data)
  if (enc.encode(serialized).byteLength > MAX_HARMONY_HTTP_PAYLOAD_BYTES) {
    throw new Error('请求体超过单次安全传输上限（16 MB）')
  }
  if (!Object.keys(headers).some(k => k.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = 'application/json;charset=utf-8'
  }
  return { body: serialized }
}

const harmonyHttpAdapter: AxiosAdapter = async (config) => {
  const url = buildFullHarmonyUrl(config)
  const method = (config.method || 'GET').toUpperCase()
  const headers = flattenHeaders(config.headers)
  const encoded = await encodeBodyForHarmony(config.data, headers)
  const nativeRes = await requestViaHarmony({
    url,
    method,
    headers,
    body: encoded.body,
    bodyBase64: encoded.bodyBase64,
    timeoutMs: config.timeout || 30000
  })

  if (!nativeRes.ok && nativeRes.status === 0) {
    const err: any = new Error(nativeRes.error || '网络连接失败，请检查网络或服务端地址')
    err.config = config
    err.isAxiosError = true
    if (nativeRes.error && /timeout|超时/i.test(nativeRes.error)) {
      err.code = 'ECONNABORTED'
    }
    return Promise.reject(err)
  }

  let parsedData: any = nativeRes.body ?? ''
  const respHeaders = nativeRes.headers || {}
  const contentTypeHeader =
    Object.entries(respHeaders).find(([k]) => k.toLowerCase() === 'content-type')?.[1] || ''
  const isJsonContentType = contentTypeHeader.toLowerCase().includes('application/json')
  const shouldParseJson =
    config.responseType !== 'text' || nativeRes.status >= 400 || isJsonContentType

  if (shouldParseJson && typeof parsedData === 'string' && parsedData.trim().length > 0) {
    const trimmed = parsedData.trim()
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
      try {
        parsedData = JSON.parse(trimmed)
      } catch {
        // keep plain string
      }
    }
  }

  const responseObj: any = {
    data: parsedData,
    status: nativeRes.status,
    statusText: String(nativeRes.status),
    headers: respHeaders,
    config
  }

  if (nativeRes.status >= 200 && nativeRes.status < 300) {
    return responseObj
  }

  const err: any = new Error(`Request failed with status code ${nativeRes.status}`)
  err.config = config
  err.response = responseObj
  err.isAxiosError = true
  return Promise.reject(err)
}

function readBrowserCookie(name: string): string {
  if (typeof document === 'undefined' || !document.cookie) return ''
  const prefix = `${name}=`
  for (const part of document.cookie.split(';')) {
    const trimmed = part.trim()
    if (trimmed.startsWith(prefix)) {
      try {
        return decodeURIComponent(trimmed.substring(prefix.length))
      } catch {
        return trimmed.substring(prefix.length)
      }
    }
  }
  return ''
}

function isAuthLifecycleUrl(url?: string): boolean {
  const norm = (url || '').toLowerCase()
  return (
    norm.includes('/v1/auth/login') ||
    norm.includes('/v1/auth/refresh') ||
    norm.includes('/v1/auth/logout') ||
    norm.includes('/v1/auth/register') ||
    norm.includes('/v1/auth/reset-password') ||
    norm.includes('/v1/auth/send-code') ||
    norm.includes('/v1/auth/send-email-code')
  )
}

// 创建 axios 实例（开启 withCredentials 以携带 HttpOnly Refresh Token Cookie）
const request = axios.create({
  baseURL: '/pacer/api',
  timeout: 30000, // 请求超时时间增加至 30 秒（适应 SQL 执行、AI 分析与多库探测）
  withCredentials: true
})

// 单飞 Refresh Token 续期队列：并发 401/A0220 请求仅触发一次 /v1/auth/refresh，其余挂起复用新令牌自动重放
let refreshInFlightPromise: Promise<string | null> | null = null

export async function refreshAccessTokenSingleFlight(): Promise<string | null> {
  if (refreshInFlightPromise) {
    return refreshInFlightPromise
  }
  refreshInFlightPromise = (async () => {
    try {
      const csrf = readBrowserCookie('PACER_CSRF_TOKEN')
      const headers: Record<string, string> = {}
      if (csrf) {
        headers['X-Pacer-CSRF'] = csrf
      }
      const userStore = useUserStore()
      const payload = userStore.fallbackRefreshToken
        ? { refreshToken: userStore.fallbackRefreshToken }
        : {}
      const res: any = await axios.post('/pacer/api/v1/auth/refresh', payload, {
        withCredentials: true,
        timeout: 15000,
        headers,
        adapter: isHarmonyRuntime() ? harmonyHttpAdapter : undefined
      })
      const body = res?.data
      const newToken: string | undefined = body?.data?.token || body?.token
      const nextFallbackRefresh: string | undefined = body?.data?.refreshToken || body?.refreshToken
      if (newToken && typeof newToken === 'string' && newToken.trim().length > 0) {
        userStore.applyRefreshedToken(newToken.trim(), nextFallbackRefresh)
        return newToken.trim()
      }
      return null
    } catch {
      return null
    } finally {
      refreshInFlightPromise = null
    }
  })()
  return refreshInFlightPromise
}

function redirectToLoginOnSessionExpired(message: string, silentError: boolean): Error {
  const userStore = useUserStore()
  userStore.logout('unauthorized')
  const authError: any = new Error(message || '登录已过期')
  if (!silentError) {
    ElMessage.error({
      message: message || '登录身份已过期，请重新登录',
      grouping: true
    })
    authError.__toastShown = true
  }
  const currentPath = router.currentRoute.value?.fullPath || ''
  if (router.currentRoute.value?.name !== 'Login') {
    router.push({
      path: '/login',
      query: currentPath && currentPath !== '/' && currentPath !== '/login' ? { redirect: currentPath } : undefined
    })
  }
  return authError
}

// request 拦截器
request.interceptors.request.use(
  config => {
    if (isHarmonyRuntime()) {
      config.adapter = harmonyHttpAdapter
      config.headers['X-Pacer-Client'] = 'harmony'
    }
    const userStore = useUserStore()
    if (userStore.token) {
      config.headers['Authorization'] = `Bearer ${userStore.token}` // 让每个请求携带自定义 token
    }

    // 规范化 URL，防止重复添加前缀导致 404
    if (config.url && config.url.startsWith('/pacer/api/')) {
      config.url = config.url.substring(10)
    } else if (config.url && config.url.startsWith('/api/')) {
      config.url = config.url.substring(4)
    }

    // 长耗时 SQL 接口（预执行校验 / 在线查询 / 执行计划 / 立即执行）自动放宽超时至 120 秒
    const normalizedUrl = config.url || ''
    const isLongRunningSqlEndpoint = ['/dry-run', '/query', '/explain', '/execute'].some(seg =>
      normalizedUrl.includes(seg)
    )
    if (isLongRunningSqlEndpoint && (!config.timeout || config.timeout === 30000)) {
      config.timeout = 120000
    }

    // 附带双重提交 CSRF 校验头（与 HttpOnly Refresh Token Cookie 协同防跨站请求伪造）
    const method = (config.method || 'GET').toUpperCase()
    if (['POST', 'PUT', 'PATCH', 'DELETE'].includes(method)) {
      const csrf = readBrowserCookie('PACER_CSRF_TOKEN')
      if (csrf && !config.headers['X-Pacer-CSRF']) {
        config.headers['X-Pacer-CSRF'] = csrf
      }
    }

    // P0 安全基线：不再从 localStorage 读取/透传客户端 X-Tenant-Id，租户隔离完全由后端从验签后 JWT 提取
    return config
  },
  error => {
    console.error('Request interceptor error:', error)
    return Promise.reject(error)
  }
)

// response 拦截器
request.interceptors.response.use(
  async response => {
    const res = response.data
    const origConfig: any = response.config || {}
    const silentError = Boolean(origConfig?.silentError)

    if (res && typeof res === 'object') {
      // 如果返回的 code 是 A0220 或 A0200，优先走单飞 HttpOnly Refresh Token 续期队列并重放原请求
      if (res.code === 'A0220' || res.code === 'A0200') {
        if (!origConfig._retryAfterRefresh && !isAuthLifecycleUrl(origConfig.url)) {
          const newToken = await refreshAccessTokenSingleFlight()
          if (newToken) {
            origConfig._retryAfterRefresh = true
            origConfig.headers = origConfig.headers || {}
            origConfig.headers['Authorization'] = `Bearer ${newToken}`
            return request(origConfig)
          }
        }
        return Promise.reject(
          redirectToLoginOnSessionExpired(res.message || '登录身份已过期，请重新登录', silentError)
        )
      }

      // P4: 高危操作触发 A0428 (Step-Up MFA) 时自动拉起全局二次核验弹窗并透明重放原请求
      if (
        res.code === STEP_UP_REQUIRED_CODE &&
        !origConfig._retryAfterStepUp &&
        hasGlobalStepUpHandler()
      ) {
        const meta = inferStepUpActionFromUrl(origConfig.url || '', origConfig.method)
        const token = await requestGlobalStepUpToken(meta)
        origConfig._retryAfterStepUp = true
        origConfig.headers = origConfig.headers || {}
        origConfig.headers[STEP_UP_HEADER] = token
        return request(origConfig)
      }

      // 如果返回的 code 不是 00000 或 200，说明业务接口有异常
      if (res.code && res.code !== 200 && res.code !== '00000') {
        const bizError: any = new Error(res.message || 'Error')
        if (!silentError) {
          ElMessage({
            message: res.message || 'Error',
            type: 'error',
            duration: 5 * 1000
          })
          bizError.__toastShown = true
        }
        return Promise.reject(bizError)
      }

      // 成功则直接返回内部 data（处理统一 Response Result 的解包）
      return res.data !== undefined ? res : response
    }

    return response
  },
  async error => {
    const origConfig: any = error?.config || {}
    const silentError = Boolean(origConfig?.silentError)

    // HTTP 401：优先尝试单飞无感 Refresh Token 续期并自动重放，避免编写长 SQL / 填写工单中途掉线丢稿
    if (
      error?.response?.status === 401 &&
      !origConfig._retryAfterRefresh &&
      !isAuthLifecycleUrl(origConfig.url)
    ) {
      const newToken = await refreshAccessTokenSingleFlight()
      if (newToken) {
        origConfig._retryAfterRefresh = true
        origConfig.headers = origConfig.headers || {}
        origConfig.headers['Authorization'] = `Bearer ${newToken}`
        return request(origConfig)
      }
      return Promise.reject(
        redirectToLoginOnSessionExpired(
          error.response?.data?.message || '登录身份已失效或未登录，请重新登录',
          silentError
        )
      )
    }

    // P4: 兼容以 HTTP 428/403/400 状态码返回业务码 A0428 的高危二次核验拦截，自动弹窗核验并重放
    const errBizCode = error?.response?.data?.code
    if (
      (errBizCode === STEP_UP_REQUIRED_CODE || error?.response?.status === 428) &&
      !origConfig._retryAfterStepUp &&
      hasGlobalStepUpHandler()
    ) {
      const meta = inferStepUpActionFromUrl(origConfig.url || '', origConfig.method)
      const token = await requestGlobalStepUpToken(meta)
      origConfig._retryAfterStepUp = true
      origConfig.headers = origConfig.headers || {}
      origConfig.headers[STEP_UP_HEADER] = token
      return request(origConfig)
    }

    console.error('Response interceptor error:', error)

    let message = error.message
    if (error.code === 'ECONNABORTED' || (error.message && error.message.includes('timeout'))) {
      const timeoutSec = Math.max(1, Math.round(((error.config?.timeout as number) || 30000) / 1000))
      message = `网络请求超时（>${timeoutSec}s），请检查后端服务运行状态或目标数据库连通性`
    } else if (error.response) {
      const status = error.response.status
      if (error.response.data && error.response.data.message) {
        message = error.response.data.message
      }

      if (status === 401) {
        return Promise.reject(
          redirectToLoginOnSessionExpired('登录身份已失效或未登录，请重新登录', silentError)
        )
      } else if (status === 403) {
        const userStore = useUserStore()
        if (!userStore.isAuthenticated) {
          return Promise.reject(
            redirectToLoginOnSessionExpired('未登录或登录已失效，请重新登录', silentError)
          )
        } else {
          message = error.response.data?.message || '当前账号权限不足，拒绝访问'
        }
      } else if (status === 402) {
        // 当前授权版本未包含该功能或配额已满：给出升级入口，不弹通用错误
        message = error.response.data?.message || '当前授权版本不包含该功能'
        if (!silentError) {
          ElNotification({
            title: '需要升级授权',
            message: `${message}（点击查看授权管理）`,
            type: 'warning',
            duration: 8000,
            onClick: () => {
              router.push('/license')
            }
          })
          ;(error as any).__toastShown = true
        }
        return Promise.reject(error)
      } else if (status === 500) {
        message = error.response.data?.message || '系统内部异常'
      } else if (status === 400) {
        message = error.response.data?.message || '请求参数有误或操作被拦截'
      }
    }

    if (!silentError) {
      ElMessage({
        message: message,
        type: 'error',
        duration: 4 * 1000
      })
      ;(error as any).__toastShown = true
    }
    return Promise.reject(error)
  }
)

export default request
