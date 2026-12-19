import request from '../utils/request'
import type {
  DriverBindRequest,
  DriverOverviewDTO,
  DriverReloadResultDTO,
  DriverTestRequest,
  DriverTestResultDTO,
  DriverUploadResultDTO
} from '../utils/driverHelpers'

export * from '../utils/driverHelpers'

export interface UploadDriverParams {
  file: File
  dbType?: string
  driverClassName?: string
  onUploadProgress?: (percent: number) => void
}

function unwrap<T>(res: any): T {
  if (res && typeof res === 'object' && 'data' in res && res.data !== undefined) {
    return res.data as T
  }
  return res as T
}

/**
 * 获取全部数据库引擎驱动状态与已上传外置驱动包清单
 */
export async function getDriversOverview(options?: { silentError?: boolean }): Promise<DriverOverviewDTO> {
  const res: any = await request.get('/v1/drivers', {
    silentError: options?.silentError
  } as any)
  return unwrap<DriverOverviewDTO>(res)
}

/**
 * 上传新版驱动 .jar 并执行零重启热加载与连接池刷新
 */
export async function uploadDriverJar(params: UploadDriverParams): Promise<DriverUploadResultDTO> {
  const formData = new FormData()
  formData.append('file', params.file)
  if (params.dbType && params.dbType.trim()) {
    formData.append('dbType', params.dbType.trim())
  }
  if (params.driverClassName && params.driverClassName.trim()) {
    formData.append('driverClassName', params.driverClassName.trim())
  }
  const res: any = await request.post('/v1/drivers/upload', formData, {
    timeout: 120000,
    onUploadProgress: (evt: any) => {
      if (!params.onUploadProgress || !evt?.total) return
      const pct = Math.min(100, Math.round((evt.loaded * 100) / evt.total))
      params.onUploadProgress(pct)
    }
  })
  return unwrap<DriverUploadResultDTO>(res)
}

/**
 * 扫描服务端驱动目录并热重载全部外置驱动包
 */
export async function reloadDrivers(): Promise<DriverReloadResultDTO> {
  const res: any = await request.post('/v1/drivers/reload', null, {
    timeout: 60000
  })
  return unwrap<DriverReloadResultDTO>(res)
}

/**
 * 将指定数据库引擎绑定至已上传的外置驱动包；jarFileName 为空时恢复内置驱动
 */
export async function bindDriver(payload: DriverBindRequest): Promise<DriverOverviewDTO> {
  const res: any = await request.post('/v1/drivers/bind', {
    dbType: payload.dbType,
    jarFileName: payload.jarFileName ?? '',
    driverClassName: payload.driverClassName ?? ''
  })
  return unwrap<DriverOverviewDTO>(res)
}

/**
 * 删除指定已上传的外置驱动包并刷新受影响的连接池
 */
export async function deleteDriverJar(fileName: string): Promise<DriverOverviewDTO> {
  const res: any = await request.delete(`/v1/drivers/${encodeURIComponent(fileName)}`)
  return unwrap<DriverOverviewDTO>(res)
}

/**
 * 在线探测指定引擎驱动加载状态；提供连接参数时同步执行实时连通性测试
 */
export async function testDriver(payload: DriverTestRequest): Promise<DriverTestResultDTO> {
  const body: Record<string, string> = {
    dbType: payload.dbType
  }
  if (payload.jdbcUrl && payload.jdbcUrl.trim()) {
    body.jdbcUrl = payload.jdbcUrl.trim()
  }
  if (payload.username && payload.username.trim()) {
    body.username = payload.username.trim()
  }
  if (payload.password !== undefined && payload.password !== '') {
    body.password = payload.password
  }
  const res: any = await request.post('/v1/drivers/test', body, {
    timeout: 60000
  })
  return unwrap<DriverTestResultDTO>(res)
}
