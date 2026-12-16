import axios from 'axios'
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios'
import { ElMessage, ElNotification } from 'element-plus'
import { useUserStore } from '../store/user'
import router from '../router'
import { getHarmonyServerOrigin, isHarmonyRuntime, requestViaHarmony } from './harmony'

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

// 创建 axios 实例
const request = axios.create({
  baseURL: '/pacer/api',
  timeout: 30000 // 请求超时时间增加至 30 秒（适应 SQL 执行、AI 分析与多库探测）
})

// request 拦截器
request.interceptors.request.use(
  config => {
    if (isHarmonyRuntime()) {
      config.adapter = harmonyHttpAdapter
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

    // 注入多租户上下文，生产环境应从登录信息或域名解析中动态获取
    const tenantId = localStorage.getItem('tenantId') || 'public'
    config.headers['X-Tenant-Id'] = tenantId

    return config
  },
  error => {
    console.error('Request interceptor error:', error)
    return Promise.reject(error)
  }
)

// response 拦截器
request.interceptors.response.use(
  response => {
    const res = response.data
    const silentError = Boolean((response.config as any)?.silentError)

    if (res && typeof res === 'object') {
      // 如果返回的 code 是 A0220 或 A0200，说明登录失效
      if (res.code === 'A0220' || res.code === 'A0200') {
        const userStore = useUserStore()
        userStore.logout('unauthorized')
        const authError: any = new Error(res.message || '登录已过期')
        if (!silentError) {
          ElMessage.error(res.message || '登录身份已过期，请重新登录')
          authError.__toastShown = true
        }
        router.push('/login')
        return Promise.reject(authError)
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
  error => {
    console.error('Response interceptor error:', error)
    const silentError = Boolean((error?.config as any)?.silentError)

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
        message = '登录身份已失效或未登录，请重新登录'
        const userStore = useUserStore()
        userStore.logout('unauthorized')
        router.push('/login')
      } else if (status === 403) {
        const userStore = useUserStore()
        if (!userStore.isAuthenticated) {
          message = '未登录或登录已失效，请重新登录'
          userStore.logout('unauthorized')
          router.push('/login')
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
