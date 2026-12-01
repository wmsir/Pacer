import { sm2 } from 'sm-crypto'
import request from './request'

export interface AuthCryptoConfig {
  sm2Enabled: boolean
  publicKey: string
  loaded: boolean
}

let cachedCryptoConfig: AuthCryptoConfig | null = null

export function resetAuthCryptoConfigCache(): void {
  cachedCryptoConfig = null
}

/**
 * 动态从当前服务端节点获取 SM2 密码传输加密配置（sm2Enabled + publicKey）。
 * 生产环境严禁回退任何硬编码开发测试 SM2 公钥。
 */
export async function fetchAuthCryptoConfig(forceRefresh = false): Promise<AuthCryptoConfig> {
  if (!forceRefresh && cachedCryptoConfig?.loaded) {
    return cachedCryptoConfig
  }
  try {
    const res: any = await request.get('/v1/auth/crypto-config', {
      // @ts-expect-error custom flag supported by request interceptor
      silentError: true,
    })
    const data = res?.data ?? res
    const sm2Enabled = Boolean(data?.sm2Enabled)
    const publicKey = typeof data?.publicKey === 'string' ? data.publicKey.trim() : ''
    cachedCryptoConfig = { sm2Enabled, publicKey, loaded: true }
    return cachedCryptoConfig
  } catch {
    // 兼容仅配置了显式环境变量的部署；生产环境绝不回退硬编码 dev 公钥
    const envDisabled = import.meta.env.VITE_SM2_ENCRYPTION_ENABLED === 'false'
    const envKey = String(import.meta.env.VITE_SM2_PUBLIC_KEY || '').trim()
    if (!envDisabled && envKey) {
      return { sm2Enabled: true, publicKey: envKey, loaded: false }
    }
    return { sm2Enabled: false, publicKey: '', loaded: false }
  }
}

export function encryptPasswordWithConfig(plainPassword: string, config: AuthCryptoConfig): string {
  if (!config.sm2Enabled) {
    return plainPassword
  }
  const rawKey = (config.publicKey || '').trim()
  if (!rawKey) {
    throw new Error('服务端已启用 SM2 加密但未返回有效公钥，已拒绝明文提交密码')
  }
  const pk = rawKey.startsWith('04') ? rawKey.substring(2) : rawKey
  const cipher = sm2.doEncrypt(plainPassword, pk, 1)
  if (!cipher) {
    throw new Error('密码安全加密失败，已中止提交（禁止明文回退），请刷新页面重试')
  }
  return cipher.startsWith('04') ? cipher : '04' + cipher
}

export async function encryptPasswordForSubmit(
  plainPassword: string,
  forceRefresh = false,
): Promise<string> {
  const cfg = await fetchAuthCryptoConfig(forceRefresh)
  return encryptPasswordWithConfig(plainPassword, cfg)
}
