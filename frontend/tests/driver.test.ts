import test from 'node:test'
import assert from 'node:assert/strict'
import {
  DB_ENGINE_OPTIONS,
  DRIVER_MAX_FILE_BYTES,
  countReloadedJars,
  formatDbEngineName,
  formatDriverSourceLabel,
  formatFileSize,
  formatSha256Short,
  getDriverStatusMeta,
  getSampleJdbcUrl,
  validateDriverJarFile
} from '../src/utils/driverHelpers.ts'

test('DB_ENGINE_OPTIONS covers all 13 supported database engines including mariadb', () => {
  const values = DB_ENGINE_OPTIONS.map((item) => item.value)
  for (const required of [
    'mysql',
    'mariadb',
    'tidb',
    'oceanbase',
    'postgresql',
    'opengauss',
    'kingbase',
    'oracle',
    'dameng',
    'sqlserver',
    'clickhouse',
    'mongodb',
    'redis'
  ]) {
    assert.ok(values.includes(required), `Missing engine option: ${required}`)
  }
  assert.equal(formatDbEngineName('mariadb'), 'MariaDB')
  assert.equal(formatDbEngineName('kingbase'), '人大金仓')
  assert.equal(formatDbEngineName('dameng'), '达梦 DM8')
  assert.equal(formatDbEngineName('postgres'), 'PostgreSQL')
  assert.ok(getSampleJdbcUrl('mariadb').startsWith('jdbc:mariadb://'))
  assert.ok(getSampleJdbcUrl('kingbase').startsWith('jdbc:kingbase8://'))
})

test('getDriverStatusMeta maps ACTIVE/EXTERNAL_HOT, ACTIVE/BUILTIN, and MISSING cleanly', () => {
  assert.deepEqual(getDriverStatusMeta({ status: 'ACTIVE', source: 'EXTERNAL_HOT' }), {
    label: '热加载外置',
    tone: 'hot'
  })
  assert.deepEqual(getDriverStatusMeta({ status: 'ACTIVE', source: 'BUILTIN' }), {
    label: '内置就绪',
    tone: 'builtin'
  })
  assert.deepEqual(getDriverStatusMeta({ status: 'MISSING', source: 'NONE' }), {
    label: '待上传驱动',
    tone: 'missing'
  })
  assert.equal(formatDriverSourceLabel('EXTERNAL_HOT'), '热加载外置驱动')
  assert.equal(formatDriverSourceLabel('BUILTIN'), '平台内置驱动')
})

test('validateDriverJarFile enforces .jar extension, non-empty size, and 64MB limit', () => {
  assert.equal(validateDriverJarFile({ name: 'mysql-connector-j-9.2.0.jar', size: 2_450_000 }), null)
  assert.equal(validateDriverJarFile({ name: 'KINGBASE8-8.6.0.JAR', size: 1024 }), null)
  assert.ok(validateDriverJarFile({ name: 'driver.zip', size: 1024 }))
  assert.ok(validateDriverJarFile({ name: 'empty.jar', size: 0 }))
  assert.ok(validateDriverJarFile({ name: 'huge.jar', size: DRIVER_MAX_FILE_BYTES + 1 }))
  assert.ok(validateDriverJarFile(null))
})

test('formatting helpers handle file sizes, hashes, and reload jar counts safely', () => {
  assert.equal(formatFileSize(512), '512 B')
  assert.equal(formatFileSize(2048), '2.0 KB')
  assert.equal(formatFileSize(2 * 1024 * 1024), '2.00 MB')
  assert.equal(formatFileSize(null), '-')

  assert.equal(formatSha256Short('abcdef1234567890abcdef'), 'abcdef123456…')
  assert.equal(formatSha256Short(''), '-')

  assert.equal(countReloadedJars(3), 3)
  assert.equal(countReloadedJars(['a.jar', 'b.jar']), 2)
  assert.equal(countReloadedJars(null), 0)
})
