export const STEP_UP_HEADER = 'X-Pacer-Step-Up'
export const STEP_UP_REQUIRED_CODE = 'A0428'

export type StepUpActionCode =
  | 'PROD_INSTANCE_CHANGE'
  | 'SESSION_KILL'
  | 'DANGEROUS_DDL'
  | 'MASKING_RULE_CHANGE'
  | 'EXPORT_DOWNLOAD'
  | 'OPENAPI_KEY_MANAGE'
  | 'KMS_ROTATE'
  | 'TRIAD_CONFIG_CHANGE'

export interface StepUpActionDescriptor {
  actionCode: StepUpActionCode | string
  actionLabel: string
  targetRef: string
}

export interface StepUpRequestContext extends StepUpActionDescriptor {
  reason?: string
}

export type StepUpRequestPayload = StepUpRequestContext

export type GlobalStepUpHandler = (req: StepUpRequestContext) => Promise<string>

const ACTION_LABEL_MAP: Record<string, string> = {
  PROD_INSTANCE_CHANGE: '变更生产数据库实例配置',
  SESSION_KILL: '强杀数据库活跃会话',
  DANGEROUS_DDL: '高危结构变更 (DDL) 审批/执行',
  MASKING_RULE_CHANGE: '修改敏感数据脱敏规则',
  EXPORT_DOWNLOAD: '下载敏感数据导出归档',
  OPENAPI_KEY_MANAGE: '管理开放接口访问密钥',
  KMS_ROTATE: '全库密钥信封无感轮换',
  TRIAD_CONFIG_CHANGE: '修改三员分立与二次核验策略'
}

export function getStepUpActionLabel(actionCode: string): string {
  const norm = String(actionCode || '').trim().toUpperCase()
  return ACTION_LABEL_MAP[norm] || '高危操作二次身份核验'
}

function normalizeUrlPath(rawUrl: string): string {
  let path = String(rawUrl || '').trim()
  if (!path) return ''
  // Strip protocol + origin if full URL
  path = path.replace(/^https?:\/\/[^/]+/i, '')
  // Strip query string and hash
  const qIdx = path.indexOf('?')
  if (qIdx >= 0) path = path.slice(0, qIdx)
  const hIdx = path.indexOf('#')
  if (hIdx >= 0) path = path.slice(0, hIdx)
  // Normalize common API prefixes
  if (path.startsWith('/pacer/api/')) {
    path = path.slice('/pacer/api'.length)
  } else if (path.startsWith('/api/')) {
    path = path.slice('/api'.length)
  }
  if (!path.startsWith('/')) {
    path = '/' + path
  }
  return path.replace(/\/+$/, '') || '/'
}

/**
 * Infers the exact Step-Up MFA actionCode, Chinese display label, and targetRef
 * from a high-risk backend request URL and HTTP method so the issued X-Pacer-Step-Up
 * token matches server-side StepUpMfaService checks without mismatch.
 */
export function inferStepUpActionFromUrl(
  url: string,
  method?: string
): StepUpActionDescriptor {
  const path = normalizeUrlPath(url)
  const verb = String(method || 'POST').trim().toUpperCase()

  // 1. Kill active DB session: POST /v1/instance/{id}/sessions/{pid}/kill
  const sessionKillMatch = path.match(/^\/v1\/instance\/([^/]+)\/sessions\/([^/]+)\/kill$/i)
  if (sessionKillMatch) {
    return {
      actionCode: 'SESSION_KILL',
      actionLabel: ACTION_LABEL_MAP.SESSION_KILL,
      targetRef: `${decodeURIComponent(sessionKillMatch[1])}:${decodeURIComponent(sessionKillMatch[2])}`
    }
  }

  // 2. KMS key ring rotation: POST /v1/compliance/kms/rotate
  if (/^\/v1\/compliance\/kms\/rotate$/i.test(path)) {
    return {
      actionCode: 'KMS_ROTATE',
      actionLabel: ACTION_LABEL_MAP.KMS_ROTATE,
      targetRef: 'kms-key-ring'
    }
  }

  // 3. Triad & Step-Up compliance config change: PUT /v1/compliance/triad/config
  if (/^\/v1\/compliance\/triad\/config$/i.test(path)) {
    return {
      actionCode: 'TRIAD_CONFIG_CHANGE',
      actionLabel: ACTION_LABEL_MAP.TRIAD_CONFIG_CHANGE,
      targetRef: ''
    }
  }

  // 4. Sensitive data export download: GET /v1/data-export/{id}/download
  const exportDownloadMatch = path.match(/^\/v1\/data-export\/([^/]+)\/download$/i)
  if (exportDownloadMatch) {
    return {
      actionCode: 'EXPORT_DOWNLOAD',
      actionLabel: ACTION_LABEL_MAP.EXPORT_DOWNLOAD,
      targetRef: decodeURIComponent(exportDownloadMatch[1])
    }
  }

  // 5. Data masking rule changes: /v1/masking-rule/save, /{id}, /{id}/toggle-status
  if (/^\/v1\/masking-rule\/save$/i.test(path)) {
    return {
      actionCode: 'MASKING_RULE_CHANGE',
      actionLabel: ACTION_LABEL_MAP.MASKING_RULE_CHANGE,
      targetRef: 'batch'
    }
  }
  const maskingIdMatch = path.match(/^\/v1\/masking-rule\/([^/]+)(?:\/toggle-status)?$/i)
  if (maskingIdMatch && (verb === 'DELETE' || verb === 'POST' || verb === 'PUT')) {
    return {
      actionCode: 'MASKING_RULE_CHANGE',
      actionLabel: ACTION_LABEL_MAP.MASKING_RULE_CHANGE,
      targetRef: decodeURIComponent(maskingIdMatch[1])
    }
  }

  // 6. OpenAPI key management: /v1/openapi-keys, /{id}, /{id}/rotate, /{id}/revoke
  if (/^\/v1\/openapi-keys$/i.test(path) && verb === 'POST') {
    return {
      actionCode: 'OPENAPI_KEY_MANAGE',
      actionLabel: ACTION_LABEL_MAP.OPENAPI_KEY_MANAGE,
      targetRef: 'create'
    }
  }
  const openApiIdMatch = path.match(/^\/v1\/openapi-keys\/([^/]+)(?:\/(?:rotate|revoke))?$/i)
  if (openApiIdMatch) {
    return {
      actionCode: 'OPENAPI_KEY_MANAGE',
      actionLabel: ACTION_LABEL_MAP.OPENAPI_KEY_MANAGE,
      targetRef: decodeURIComponent(openApiIdMatch[1])
    }
  }

  // 7. Dangerous DDL ticket approve / execute-now / resume: /v1/ticket/{id}/...
  const ticketMatch = path.match(
    /^\/v1\/ticket\/([^/]+)\/(?:approve|execute-now|resume|skip-and-resume)$/i
  )
  if (ticketMatch) {
    return {
      actionCode: 'DANGEROUS_DDL',
      actionLabel: ACTION_LABEL_MAP.DANGEROUS_DDL,
      targetRef: decodeURIComponent(ticketMatch[1])
    }
  }

  // 8. Production instance changes: /v1/instance/save, DELETE /v1/instance/{id}, /v1/instance/{id}/toggle-status
  if (/^\/v1\/instance\/save$/i.test(path)) {
    return {
      actionCode: 'PROD_INSTANCE_CHANGE',
      actionLabel: ACTION_LABEL_MAP.PROD_INSTANCE_CHANGE,
      targetRef: ''
    }
  }
  const instanceIdMatch = path.match(/^\/v1\/instance\/([^/]+)(?:\/toggle-status)?$/i)
  if (instanceIdMatch && (verb === 'DELETE' || verb === 'POST' || verb === 'PUT')) {
    return {
      actionCode: 'PROD_INSTANCE_CHANGE',
      actionLabel: ACTION_LABEL_MAP.PROD_INSTANCE_CHANGE,
      targetRef: decodeURIComponent(instanceIdMatch[1])
    }
  }

  // Heuristic fallback for any future endpoint returning A0428
  const lower = path.toLowerCase()
  if (lower.includes('session') && lower.includes('kill')) {
    return { actionCode: 'SESSION_KILL', actionLabel: ACTION_LABEL_MAP.SESSION_KILL, targetRef: '' }
  }
  if (lower.includes('kms')) {
    return { actionCode: 'KMS_ROTATE', actionLabel: ACTION_LABEL_MAP.KMS_ROTATE, targetRef: 'kms-key-ring' }
  }
  if (lower.includes('triad')) {
    return { actionCode: 'TRIAD_CONFIG_CHANGE', actionLabel: ACTION_LABEL_MAP.TRIAD_CONFIG_CHANGE, targetRef: '' }
  }
  if (lower.includes('masking')) {
    return { actionCode: 'MASKING_RULE_CHANGE', actionLabel: ACTION_LABEL_MAP.MASKING_RULE_CHANGE, targetRef: '' }
  }
  if (lower.includes('export') && lower.includes('download')) {
    return { actionCode: 'EXPORT_DOWNLOAD', actionLabel: ACTION_LABEL_MAP.EXPORT_DOWNLOAD, targetRef: '' }
  }
  if (lower.includes('openapi')) {
    return { actionCode: 'OPENAPI_KEY_MANAGE', actionLabel: ACTION_LABEL_MAP.OPENAPI_KEY_MANAGE, targetRef: '' }
  }
  if (lower.includes('ticket')) {
    return { actionCode: 'DANGEROUS_DDL', actionLabel: ACTION_LABEL_MAP.DANGEROUS_DDL, targetRef: '' }
  }

  return {
    actionCode: 'PROD_INSTANCE_CHANGE',
    actionLabel: ACTION_LABEL_MAP.PROD_INSTANCE_CHANGE,
    targetRef: ''
  }
}

interface QueuedStepUpEntry {
  key: string
  req: StepUpRequestContext
  waiters: Array<{
    resolve: (token: string) => void
    reject: (err: Error) => void
  }>
}

let activeHandler: GlobalStepUpHandler | null = null
let activeEntry: QueuedStepUpEntry | null = null
const pendingQueue: QueuedStepUpEntry[] = []

function buildDedupeKey(req: StepUpRequestContext): string {
  return `${String(req.actionCode || '').trim().toUpperCase()}::${String(req.targetRef || '').trim()}`
}

async function drainQueue(): Promise<void> {
  if (activeEntry || pendingQueue.length === 0) return

  const next = pendingQueue.shift()!
  const handler = activeHandler
  if (!handler) {
    const err = new Error('高危操作二次身份核验弹窗尚未就绪，请刷新页面后重试')
    next.waiters.forEach(w => w.reject(err))
    void drainQueue()
    return
  }

  activeEntry = next
  try {
    const token = await handler(next.req)
    const cleanToken = typeof token === 'string' ? token.trim() : ''
    if (!cleanToken) {
      throw new Error('二次身份核验未返回有效授权令牌')
    }
    next.waiters.forEach(w => w.resolve(cleanToken))
  } catch (err: any) {
    const normalizedErr =
      err instanceof Error ? err : new Error(String(err || '已取消高危操作二次身份核验'))
    next.waiters.forEach(w => w.reject(normalizedErr))
  } finally {
    activeEntry = null
    if (pendingQueue.length > 0) {
      void drainQueue()
    }
  }
}

/**
 * Registers the global UI handler (typically mounted in Layout.vue) responsible
 * for opening StepUpMfaDialog and resolving with the verified X-Pacer-Step-Up token.
 */
export function registerGlobalStepUpHandler(handler: GlobalStepUpHandler): void {
  activeHandler = handler
}

/**
 * Unregisters the global Step-Up MFA handler. If a specific handler reference is
 * supplied, only clears it when it is still the active handler to avoid unmount races.
 */
export function unregisterGlobalStepUpHandler(handler?: GlobalStepUpHandler): void {
  if (!handler || activeHandler === handler) {
    activeHandler = null
  }
}

export function hasGlobalStepUpHandler(): boolean {
  return activeHandler !== null
}

/**
 * Requests a verified X-Pacer-Step-Up token via the globally mounted StepUpMfaDialog.
 * - Deduplicates concurrent requests sharing the same (actionCode, targetRef).
 * - Serializes distinct high-risk requests so dialogs never overwrite each other.
 */
export function requestGlobalStepUpToken(req: StepUpRequestContext): Promise<string> {
  if (!activeHandler) {
    return Promise.reject(
      new Error('高危操作二次身份核验弹窗尚未就绪，请先前往个人安全设置或刷新页面后重试')
    )
  }

  const normalizedReq: StepUpRequestContext = {
    actionCode: String(req.actionCode || 'PROD_INSTANCE_CHANGE').trim().toUpperCase(),
    actionLabel: req.actionLabel || getStepUpActionLabel(req.actionCode),
    targetRef: String(req.targetRef || '').trim(),
    reason: req.reason
  }
  const key = buildDedupeKey(normalizedReq)

  if (activeEntry && activeEntry.key === key) {
    return new Promise<string>((resolve, reject) => {
      activeEntry!.waiters.push({ resolve, reject })
    })
  }

  const queuedSame = pendingQueue.find(item => item.key === key)
  if (queuedSame) {
    return new Promise<string>((resolve, reject) => {
      queuedSame.waiters.push({ resolve, reject })
    })
  }

  return new Promise<string>((resolve, reject) => {
    pendingQueue.push({
      key,
      req: normalizedReq,
      waiters: [{ resolve, reject }]
    })
    void drainQueue()
  })
}
