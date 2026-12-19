export type DriverStatus = 'ACTIVE' | 'MISSING'
export type DriverSource = 'EXTERNAL_HOT' | 'BUILTIN' | 'NONE'

export interface DriverEngineItem {
  dbType: string
  displayName: string
  category?: string
  status: DriverStatus | string
  source: DriverSource | string
  driverClassName?: string | null
  driverVersion?: string | null
  jarFileName?: string | null
  jarSizeBytes?: number | null
  jarSha256?: string | null
  loadedAt?: string | null
  hotSwappable: boolean
  notes?: string | null
}

export interface DetectedDriverItem {
  className: string
  version?: string
}

export interface ExternalJarItem {
  fileName: string
  sizeBytes: number
  sha256?: string
  uploadedAt?: string | null
  boundDbTypes?: string[]
  detectedDrivers?: DetectedDriverItem[]
}

export interface DriverOverviewDTO {
  driversDir: string
  hotSwapSupported: boolean
  canManage: boolean
  lastReloadAt?: string | null
  engines: DriverEngineItem[]
  externalJars: ExternalJarItem[]
}

export interface DriverUploadResultDTO {
  overview: DriverOverviewDTO
  uploadedJar: ExternalJarItem
  evictedPools: number
}

export interface DriverReloadResultDTO {
  overview: DriverOverviewDTO
  evictedPools: number
  reloadedJars: number | string[]
}

export interface DriverBindRequest {
  dbType: string
  jarFileName?: string | null
  driverClassName?: string | null
}

export interface DriverTestRequest {
  dbType: string
  jdbcUrl?: string
  username?: string
  password?: string
}

export interface DriverTestResultDTO {
  success: boolean
  dbType: string
  driverClassName?: string | null
  driverVersion?: string | null
  source?: DriverSource | string | null
  databaseProductName?: string | null
  databaseProductVersion?: string | null
  latencyMs: number
  message?: string | null
}

export interface DbEngineOption {
  value: string
  label: string
  shortLabel: string
  defaultPort: number
  sampleJdbcUrl: string
  hotSwappable: boolean
}

export const DRIVER_MAX_FILE_BYTES = 64 * 1024 * 1024

export const DB_ENGINE_OPTIONS: DbEngineOption[] = [
  {
    value: 'mysql',
    label: 'MySQL (5.7 / 8.x / 9.x / RDS)',
    shortLabel: 'MySQL',
    defaultPort: 3306,
    sampleJdbcUrl: 'jdbc:mysql://127.0.0.1:3306/app_db?useSSL=false&serverTimezone=UTC',
    hotSwappable: true
  },
  {
    value: 'mariadb',
    label: 'MariaDB (10.x / 11.x)',
    shortLabel: 'MariaDB',
    defaultPort: 3306,
    sampleJdbcUrl: 'jdbc:mariadb://127.0.0.1:3306/app_db',
    hotSwappable: true
  },
  {
    value: 'tidb',
    label: 'TiDB (分布式数据库)',
    shortLabel: 'TiDB',
    defaultPort: 4000,
    sampleJdbcUrl: 'jdbc:mysql://127.0.0.1:4000/test?useSSL=false',
    hotSwappable: true
  },
  {
    value: 'oceanbase',
    label: 'OceanBase (MySQL 模式)',
    shortLabel: 'OceanBase',
    defaultPort: 2881,
    sampleJdbcUrl: 'jdbc:mysql://127.0.0.1:2881/test?useSSL=false',
    hotSwappable: true
  },
  {
    value: 'postgresql',
    label: 'PostgreSQL (12+ / 16+)',
    shortLabel: 'PostgreSQL',
    defaultPort: 5432,
    sampleJdbcUrl: 'jdbc:postgresql://127.0.0.1:5432/postgres?ssl=false',
    hotSwappable: true
  },
  {
    value: 'opengauss',
    label: '华为 openGauss',
    shortLabel: 'openGauss',
    defaultPort: 5432,
    sampleJdbcUrl: 'jdbc:opengauss://127.0.0.1:5432/postgres?ssl=false',
    hotSwappable: true
  },
  {
    value: 'kingbase',
    label: '人大金仓 (KingbaseES)',
    shortLabel: '人大金仓',
    defaultPort: 54321,
    sampleJdbcUrl: 'jdbc:kingbase8://127.0.0.1:54321/SYSTEM',
    hotSwappable: true
  },
  {
    value: 'oracle',
    label: 'Oracle (11g / 19c / 21c)',
    shortLabel: 'Oracle',
    defaultPort: 1521,
    sampleJdbcUrl: 'jdbc:oracle:thin:@127.0.0.1:1521:ORCL',
    hotSwappable: true
  },
  {
    value: 'dameng',
    label: '达梦数据库 (DM8)',
    shortLabel: '达梦 DM8',
    defaultPort: 5236,
    sampleJdbcUrl: 'jdbc:dm://127.0.0.1:5236?schema=SYSDBA',
    hotSwappable: true
  },
  {
    value: 'sqlserver',
    label: 'Microsoft SQL Server',
    shortLabel: 'SQL Server',
    defaultPort: 1433,
    sampleJdbcUrl: 'jdbc:sqlserver://127.0.0.1:1433;databaseName=master;encrypt=false;trustServerCertificate=true',
    hotSwappable: true
  },
  {
    value: 'clickhouse',
    label: 'ClickHouse (分析型数据库)',
    shortLabel: 'ClickHouse',
    defaultPort: 8123,
    sampleJdbcUrl: 'http://127.0.0.1:8123/default',
    hotSwappable: true
  },
  {
    value: 'mongodb',
    label: 'MongoDB (文档库只读查询)',
    shortLabel: 'MongoDB',
    defaultPort: 27017,
    sampleJdbcUrl: 'mongodb://127.0.0.1:27017/admin',
    hotSwappable: false
  },
  {
    value: 'redis',
    label: 'Redis (键值库只读查询)',
    shortLabel: 'Redis',
    defaultPort: 6379,
    sampleJdbcUrl: 'redis://127.0.0.1:6379/0',
    hotSwappable: false
  }
]

const ENGINE_SHORT_LABEL_MAP: Record<string, string> = Object.fromEntries(
  DB_ENGINE_OPTIONS.map((item) => [item.value, item.shortLabel])
)

const ENGINE_SAMPLE_URL_MAP: Record<string, string> = Object.fromEntries(
  DB_ENGINE_OPTIONS.map((item) => [item.value, item.sampleJdbcUrl])
)

export function formatDbEngineName(dbType?: string | null): string {
  const key = (dbType || '').trim().toLowerCase()
  if (!key) return 'MySQL'
  if (key === 'postgres') return 'PostgreSQL'
  return ENGINE_SHORT_LABEL_MAP[key] || dbType || 'MySQL'
}

export function getSampleJdbcUrl(dbType?: string | null): string {
  const key = (dbType || '').trim().toLowerCase()
  return ENGINE_SAMPLE_URL_MAP[key] || ENGINE_SAMPLE_URL_MAP.mysql
}

export interface DriverStatusMeta {
  label: string
  tone: 'hot' | 'builtin' | 'missing'
}

export function getDriverStatusMeta(
  engine?: Pick<DriverEngineItem, 'status' | 'source'> | null
): DriverStatusMeta {
  if (!engine) {
    return { label: '未知状态', tone: 'missing' }
  }
  const status = String(engine.status || '').toUpperCase()
  const source = String(engine.source || '').toUpperCase()
  if (status === 'ACTIVE' && source === 'EXTERNAL_HOT') {
    return { label: '热加载外置', tone: 'hot' }
  }
  if (status === 'ACTIVE') {
    return { label: '内置就绪', tone: 'builtin' }
  }
  return { label: '待上传驱动', tone: 'missing' }
}

export function formatDriverSourceLabel(source?: string | null): string {
  const s = String(source || '').toUpperCase()
  if (s === 'EXTERNAL_HOT') return '热加载外置驱动'
  if (s === 'BUILTIN') return '平台内置驱动'
  if (s === 'NONE') return '未加载驱动'
  return source || '-'
}

export function formatFileSize(bytes?: number | null): string {
  if (bytes === undefined || bytes === null || Number.isNaN(bytes) || bytes < 0) return '-'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

export function formatSha256Short(sha256?: string | null): string {
  if (!sha256) return '-'
  const cleaned = sha256.trim()
  return cleaned.length > 14 ? `${cleaned.slice(0, 12)}…` : cleaned
}

export function formatDriverTime(ts?: string | null): string {
  if (!ts) return '—'
  const date = new Date(ts)
  if (Number.isNaN(date.getTime())) return ts
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

export function validateDriverJarFile(
  file: { name: string; size: number } | null | undefined
): string | null {
  if (!file) return '请选择需要上传的 .jar 驱动文件'
  const name = (file.name || '').trim()
  if (!name.toLowerCase().endsWith('.jar')) {
    return '仅支持上传标准 .jar 格式数据库驱动包'
  }
  if (file.size <= 0) {
    return '驱动文件内容为空，请重新选择有效的 .jar 文件'
  }
  if (file.size > DRIVER_MAX_FILE_BYTES) {
    return '驱动文件大小超过 64 MB 上限，请检查文件是否正确'
  }
  return null
}

export function countReloadedJars(reloadedJars: number | string[] | null | undefined): number {
  if (Array.isArray(reloadedJars)) return reloadedJars.length
  if (typeof reloadedJars === 'number' && Number.isFinite(reloadedJars)) return reloadedJars
  return 0
}
