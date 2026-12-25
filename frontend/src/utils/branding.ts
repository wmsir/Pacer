import { reactive } from 'vue'
import request from './request'

export interface PublicBrandingConfig {
  productName: string
  desktopAppName: string
  companyName: string
  website: string
  supportEmail: string
  frontendBaseUrl: string
  icpRecord: string
  allowSelfRegister: boolean
  allowSelfDeleteAccount: boolean
  airGappedMode: boolean
  localWorkbenchRequireAuth: boolean
  allowLocalMcpManaged: boolean
  smsEnabled: boolean
  smsProvider: string
  emailEnabled: boolean
  loaded: boolean
  loadFailed: boolean
}

export const brandingState = reactive<PublicBrandingConfig>({
  productName: '稳骥 Pacer',
  desktopAppName: 'Pacer Studio',
  companyName: '稳骥 Pacer 企业数据库治理平台',
  website: '',
  supportEmail: '',
  frontendBaseUrl: '',
  icpRecord: '',
  allowSelfRegister: false,
  allowSelfDeleteAccount: false,
  airGappedMode: false,
  localWorkbenchRequireAuth: false,
  allowLocalMcpManaged: false,
  smsEnabled: false,
  smsProvider: 'NONE',
  emailEnabled: false,
  loaded: false,
  loadFailed: false
})

let inFlight: Promise<PublicBrandingConfig> | null = null

export function applyBrandingToDocument(cfg?: Partial<PublicBrandingConfig>) {
  const name = (cfg?.productName || brandingState.productName || '稳骥 Pacer').trim()
  if (typeof document !== 'undefined') {
    document.title = `${name} - 企业级数据库协同治理与安全变更平台`
  }
}

export async function loadPublicConfig(force = false): Promise<PublicBrandingConfig> {
  if (brandingState.loaded && !force) {
    return brandingState
  }
  if (inFlight && !force) {
    return inFlight
  }
  inFlight = (async () => {
    try {
      const res: any = await request.get('/v1/auth/public-config', { silentError: true } as any)
      const data = res?.data
      if (data && typeof data === 'object') {
        if (typeof data.productName === 'string' && data.productName.trim()) {
          brandingState.productName = data.productName.trim()
        }
        if (typeof data.desktopAppName === 'string' && data.desktopAppName.trim()) {
          brandingState.desktopAppName = data.desktopAppName.trim()
        }
        if (typeof data.companyName === 'string' && data.companyName.trim()) {
          brandingState.companyName = data.companyName.trim()
        }
        brandingState.website = typeof data.website === 'string' ? data.website.trim() : ''
        brandingState.supportEmail = typeof data.supportEmail === 'string' ? data.supportEmail.trim() : ''
        brandingState.icpRecord = typeof data.icpRecord === 'string' ? data.icpRecord.trim() : ''
        brandingState.allowSelfRegister = Boolean(data.allowSelfRegister)
        brandingState.allowSelfDeleteAccount = Boolean(data.allowSelfDeleteAccount)
        brandingState.airGappedMode = Boolean(data.airGappedMode)
        brandingState.localWorkbenchRequireAuth = Boolean(data.localWorkbenchRequireAuth)
        brandingState.allowLocalMcpManaged = Boolean(data.allowLocalMcpManaged)
        brandingState.smsEnabled = Boolean(data.smsEnabled)
        brandingState.smsProvider = typeof data.smsProvider === 'string' ? data.smsProvider : 'NONE'
        brandingState.emailEnabled = Boolean(data.emailEnabled)
        brandingState.loaded = true
        brandingState.loadFailed = false
        applyBrandingToDocument(brandingState)
      }
    } catch {
      // 接口超时或不可达时标记 loadFailed=true，供高敏路由执行 Fail-Closed 兜底
      brandingState.loadFailed = true
    } finally {
      inFlight = null
    }
    return brandingState
  })()
  return inFlight
}
