import { defineStore } from 'pinia'
import { jwtDecode } from 'jwt-decode'
import request, { refreshAccessTokenSingleFlight } from '../utils/request'
import { clearScopedSqlStorage, clearSqlCompletionCache } from '../utils/sqlCompletionCache'

export const EXPLICIT_LOGOUT_KEY = 'pacer_explicit_logout'

const ALL_AUTH_STORAGE_KEYS = [
  'wmdb_token',
  'fwpt_token',
  'pacer_token',
  'fwpt_auth_token',
  'fwpt_user',
  'wmdb_role',
  'wmdb_permissions',
] as const

export const isJwtTokenNotExpired = (token: string | null | undefined): boolean => {
  if (!token || typeof token !== 'string') return false
  try {
    const decoded: any = jwtDecode(token)
    if (!decoded || typeof decoded !== 'object') return false
    if (typeof decoded.exp !== 'number' || decoded.exp * 1000 <= Date.now()) {
      return false
    }
    return true
  } catch {
    return false
  }
}

export const consumeSsoTokenFromUrl = (): string | null => {
  try {
    const url = new URL(window.location.href)
    let sso = url.searchParams.get('sso_token')
    let dirty = false
    if (sso !== null) {
      url.searchParams.delete('sso_token')
      dirty = true
    }
    if (url.hash && url.hash.includes('?')) {
      const qIdx = url.hash.indexOf('?')
      const hashPath = url.hash.slice(0, qIdx)
      const hashParams = new URLSearchParams(url.hash.slice(qIdx + 1))
      const hashSso = hashParams.get('sso_token')
      if (hashSso !== null) {
        if (!sso) sso = hashSso
        hashParams.delete('sso_token')
        const nextHashQuery = hashParams.toString()
        url.hash = nextHashQuery ? `${hashPath}?${nextHashQuery}` : hashPath
        dirty = true
      }
    }
    if (dirty) {
      window.history.replaceState(window.history.state, document.title, url.toString())
    }
    return sso && sso.trim() ? sso.trim() : null
  } catch {
    return null
  }
}

const getInitialToken = () => {
  try {
    const sso = consumeSsoTokenFromUrl()
    if (sso && isJwtTokenNotExpired(sso)) {
      try { sessionStorage.removeItem(EXPLICIT_LOGOUT_KEY) } catch {}
      localStorage.setItem('wmdb_token', sso)
      return sso
    }
  } catch {}

  try {
    if (sessionStorage.getItem(EXPLICIT_LOGOUT_KEY)) {
      return ''
    }
  } catch {}

  const candidate =
    localStorage.getItem('wmdb_token') ||
    localStorage.getItem('fwpt_token') ||
    localStorage.getItem('pacer_token') ||
    ''
  if (candidate && isJwtTokenNotExpired(candidate)) {
    return candidate
  }
  return ''
}

const readStoredPermissions = (): string[] => {
  try {
    const parsed = JSON.parse(localStorage.getItem('wmdb_permissions') || '[]')
    return Array.isArray(parsed) ? parsed : []
  } catch (e) {
    return []
  }
}

export const useUserStore = defineStore('user', {
  state: () => ({
    token: getInitialToken(),
    // 仅在无法使用浏览器 HttpOnly Cookie 的容器（如鸿蒙原生桥接）内保存内存态回退刷新令牌，不写入 localStorage
    fallbackRefreshToken: '' as string,
    // 默认按最小权限处理：以前缺省值是 ADMIN + 全部权限，新登录 / SSO 进来、还没拿到 user-info 时界面会按超级管理员渲染
    userRole: localStorage.getItem('wmdb_role') || 'DEV',
    permissions: readStoredPermissions(),
    userInfo: null as any,
    // 本次页面加载是否已经请求过 user-info（失败也只请求一次，避免每次切页都等待超时）
    userInfoAttempted: false
  }),
  getters: {
    isAuthenticated: (state) => {
      if (!state.token) return false
      try {
        const decoded: any = jwtDecode(state.token)
        if (decoded.exp && decoded.exp * 1000 < Date.now()) {
          return false
        }
        return true
      } catch (e) {
        return false
      }
    },
    realName: (state) => {
      if (state.userInfo?.realName) {
        return state.userInfo.realName
      }
      if (!state.token) return ''
      try {
        const decoded: any = jwtDecode(state.token)
        return decoded.realName || decoded.sub || ''
      } catch (e) {
        return ''
      }
    },
    isAdmin: (state) => {
      // 后端的 role 可能是多个角色用逗号拼接（如 "ADMIN, DBA"），并且会直接给出 isAdmin
      if (state.userInfo?.isAdmin === true) return true
      const roles = String(state.userRole || '').toUpperCase().split(/[\s,]+/)
      return roles.includes('ADMIN') || roles.includes('ROLE_ADMIN') || state.permissions.includes('*')
    }
  },
  actions: {
    setToken(token: string, fallbackRefreshToken?: string) {
      try { sessionStorage.removeItem(EXPLICIT_LOGOUT_KEY) } catch {}
      this.token = token
      if (fallbackRefreshToken && typeof fallbackRefreshToken === 'string') {
        this.fallbackRefreshToken = fallbackRefreshToken
      }
      this.userInfoAttempted = false
      localStorage.setItem('wmdb_token', token)
      this.fetchUserInfo()
    },
    /** 无感刷新成功后仅原地替换 Access Token，不丢失页面表单/编辑器状态 */
    applyRefreshedToken(token: string, fallbackRefreshToken?: string) {
      try { sessionStorage.removeItem(EXPLICIT_LOGOUT_KEY) } catch {}
      this.token = token
      if (fallbackRefreshToken && typeof fallbackRefreshToken === 'string') {
        this.fallbackRefreshToken = fallbackRefreshToken
      }
      localStorage.setItem('wmdb_token', token)
    },
    async trySilentRefresh(): Promise<boolean> {
      try {
        if (sessionStorage.getItem(EXPLICIT_LOGOUT_KEY)) {
          return false
        }
      } catch {}
      const refreshed = await refreshAccessTokenSingleFlight()
      return Boolean(refreshed)
    },
    logout(reason: 'explicit' | 'unauthorized' = 'explicit') {
      this.token = ''
      this.fallbackRefreshToken = ''
      this.userRole = 'DEV'
      this.permissions = []
      this.userInfo = null
      this.userInfoAttempted = false
      for (const key of ALL_AUTH_STORAGE_KEYS) {
        try { localStorage.removeItem(key) } catch {}
      }
      try { localStorage.removeItem('pacer.localWorkbench.tabs.v1') } catch {}
      try { sessionStorage.removeItem('pacer.localWorkbench.tabs.enc.v1') } catch {}
      clearSqlCompletionCache()
      clearScopedSqlStorage()
      try {
        sessionStorage.setItem(EXPLICIT_LOGOUT_KEY, reason === 'unauthorized' ? '401' : '1')
      } catch {}
    },
    async fetchUserInfo() {
      if (!this.token) return
      this.userInfoAttempted = true
      try {
        const res: any = await request.get('/v1/auth/user-info')
        if (res.data) {
          this.userInfo = res.data
          this.userRole = res.data.role || 'DEV'
          this.permissions = Array.isArray(res.data.permissions) ? res.data.permissions : []
          localStorage.setItem('wmdb_role', this.userRole)
          localStorage.setItem('wmdb_permissions', JSON.stringify(this.permissions))
        }
      } catch (e) {
        // fallback
      }
    },
    hasPermission(path: string): boolean {
      if (this.isAdmin) return true
      if (this.permissions.includes('*')) return true
      return this.permissions.includes(path)
    }
  }
})
