#!/usr/bin/env node
// Pacer 授权码签发工具（无第三方依赖，Node.js 18+）
//
//   keygen   生成 Ed25519 密钥对：私钥写到仓库之外，公钥写到后端资源目录
//   issue    用私钥签发授权码
//   inspect  解码并校验一个授权码
//   selftest 自检（CI 使用，不读写任何真实密钥）
//
// 授权码格式：PACER1.<base64url(JSON)>.<base64url(Ed25519 签名)>，签名覆盖 "PACER1.<base64url(JSON)>"。
// 详见 docs/LICENSING.md。

import { createPrivateKey, createPublicKey, generateKeyPairSync, randomUUID, sign, verify } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const PREFIX = 'PACER1'
const EDITIONS = ['COMMUNITY', 'PROFESSIONAL', 'ENTERPRISE']
const PRODUCTS = ['pacer-server', 'pacer-desktop', 'pacer']
const FEATURES = ['AI_ASSISTANT', 'DATA_MASKING', 'CUSTOM_WORKFLOW', 'NOTIFICATIONS', 'AUDIT_EXPORT', 'AUTO_ROLLBACK', 'SCHEMA_COMPARE', 'OPEN_API', 'ENTERPRISE_SSO']
const INSTALLATION_ID = /^PCR-[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}$/
const DATE = /^\d{4}-\d{2}-\d{2}$/

const here = dirname(fileURLToPath(import.meta.url))
const repoRoot = resolve(here, '..', '..')
const DEFAULT_PUBLIC_KEY_PATH = resolve(repoRoot, 'backend/src/main/resources/license/pacer-license-public.key')

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

function fromB64url(s) {
  return Buffer.from(s.replace(/-/g, '+').replace(/_/g, '/'), 'base64')
}

function parseArgs(argv) {
  const out = { _: [] }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a.startsWith('--')) {
      const eq = a.indexOf('=')
      if (eq > 0) {
        out[a.slice(2, eq)] = a.slice(eq + 1)
      } else if (i + 1 < argv.length && !argv[i + 1].startsWith('--')) {
        out[a.slice(2)] = argv[++i]
      } else {
        out[a.slice(2)] = true
      }
    } else {
      out._.push(a)
    }
  }
  return out
}

function fail(msg) {
  console.error(`错误：${msg}`)
  process.exit(1)
}

function loadPrivateKey(path) {
  if (!path) fail('请用 --private-key 指定私钥文件，或设置环境变量 PACER_LICENSE_PRIVATE_KEY（PEM 内容）')
  const pem = path === 'env' ? process.env.PACER_LICENSE_PRIVATE_KEY : readFileSync(path, 'utf8')
  if (!pem) fail('私钥为空')
  return createPrivateKey(pem)
}

function loadPublicKey(path) {
  const raw = readFileSync(path, 'utf8').trim()
  if (raw.includes('BEGIN')) return createPublicKey(raw)
  return createPublicKey({ key: Buffer.from(raw.replace(/\s+/g, ''), 'base64'), format: 'der', type: 'spki' })
}

export function publicKeyToBase64(publicKey) {
  return publicKey.export({ format: 'der', type: 'spki' }).toString('base64')
}

export function buildPayload(opts, today = new Date()) {
  const edition = String(opts.edition || '').toUpperCase()
  if (!EDITIONS.includes(edition)) fail(`--edition 必须是 ${EDITIONS.join(' / ')}`)
  const licensee = String(opts.licensee || '').trim()
  if (!licensee) fail('--licensee 不能为空（客户公司名）')
  const product = String(opts.product || 'pacer-server').toLowerCase()
  if (!PRODUCTS.includes(product)) fail(`--product 必须是 ${PRODUCTS.join(' / ')}`)
  const payload = {
    v: 1,
    id: String(opts.id || `LIC-${randomUUID().slice(0, 8).toUpperCase()}`),
    product,
    edition,
    licensee,
    issuedAt: today.toISOString().slice(0, 10)
  }
  if (opts.expires && opts.expires !== 'never') {
    if (!DATE.test(opts.expires)) fail('--expires 格式为 YYYY-MM-DD，或写 never 表示永久')
    payload.expiresAt = opts.expires
  }
  for (const [flag, field] of [['max-instances', 'maxInstances'], ['max-users', 'maxUsers']]) {
    if (opts[flag] !== undefined) {
      const n = opts[flag] === 'unlimited' ? -1 : Number(opts[flag])
      if (!Number.isInteger(n) || n < -1) fail(`--${flag} 必须是非负整数或 unlimited`)
      payload[field] = n
    }
  }
  if (opts.features !== undefined) {
    const list = String(opts.features).split(',').map(s => s.trim().toUpperCase()).filter(Boolean)
    const bad = list.filter(f => !FEATURES.includes(f))
    if (bad.length) fail(`未知功能：${bad.join(', ')}。可选：${FEATURES.join(', ')}`)
    payload.features = list
  }
  if (opts['installation-id']) {
    const id = String(opts['installation-id']).trim().toUpperCase()
    if (!INSTALLATION_ID.test(id)) fail('--installation-id 格式应为 PCR-XXXX-XXXX-XXXX-XXXX（在授权管理页复制）')
    payload.installationId = id
  }
  return payload
}

export function issue(payload, privateKey) {
  const body = b64url(Buffer.from(JSON.stringify(payload), 'utf8'))
  const signingInput = `${PREFIX}.${body}`
  const sig = sign(null, Buffer.from(signingInput, 'ascii'), privateKey)
  return `${signingInput}.${b64url(sig)}`
}

export function inspect(licenseKey, publicKey) {
  const parts = licenseKey.replace(/\s+/g, '').split('.')
  if (parts.length !== 3 || parts[0] !== PREFIX) throw new Error('格式不正确，应以 PACER1. 开头')
  const payload = JSON.parse(fromB64url(parts[1]).toString('utf8'))
  const valid = publicKey ? verify(null, Buffer.from(`${parts[0]}.${parts[1]}`, 'ascii'), publicKey, fromB64url(parts[2])) : null
  return { payload, valid }
}

function cmdKeygen(opts) {
  const privOut = opts.out ? resolve(String(opts.out)) : null
  if (!privOut) fail('请用 --out 指定私钥保存位置，必须在仓库目录之外，例如 --out ~/.pacer/license-private.pem')
  if (privOut.startsWith(repoRoot + '/') || privOut === repoRoot) fail('私钥不能放在仓库目录里，请换一个位置')
  if (existsSync(privOut) && !opts.force) fail(`${privOut} 已存在。覆盖会让所有已签发的授权码失效，如确认要换密钥请加 --force`)
  const pubOut = resolve(String(opts['public-out'] || DEFAULT_PUBLIC_KEY_PATH))
  const { privateKey, publicKey } = generateKeyPairSync('ed25519')
  mkdirSync(dirname(privOut), { recursive: true })
  writeFileSync(privOut, privateKey.export({ format: 'pem', type: 'pkcs8' }), { mode: 0o600 })
  mkdirSync(dirname(pubOut), { recursive: true })
  writeFileSync(pubOut, publicKeyToBase64(publicKey) + '\n')
  console.log(`私钥：${privOut}（请离线备份，切勿提交到仓库或发给任何人）`)
  console.log(`公钥：${pubOut}（提交到仓库，随后端一起发布）`)
}

function cmdIssue(opts) {
  const privateKey = loadPrivateKey(opts['private-key'])
  const payload = buildPayload(opts)
  const key = issue(payload, privateKey)
  if (opts.json) {
    console.log(JSON.stringify({ payload, licenseKey: key }, null, 2))
  } else {
    console.error(JSON.stringify(payload, null, 2))
    console.log(key)
  }
}

function cmdInspect(opts) {
  const key = opts._[1] || opts.key
  if (!key) fail('用法：inspect <授权码> [--public-key 路径]')
  const pubPath = opts['public-key'] || (existsSync(DEFAULT_PUBLIC_KEY_PATH) ? DEFAULT_PUBLIC_KEY_PATH : null)
  const { payload, valid } = inspect(String(key), pubPath ? loadPublicKey(pubPath) : null)
  console.log(JSON.stringify(payload, null, 2))
  console.log(valid === null ? '未提供公钥，未校验签名' : valid ? '签名有效' : '签名无效')
  if (valid === false) process.exit(2)
}

function cmdSelftest() {
  const { privateKey, publicKey } = generateKeyPairSync('ed25519')
  const payload = buildPayload({
    edition: 'professional',
    licensee: '测试客户 Co., Ltd.',
    expires: '2099-12-31',
    'max-instances': '20',
    features: 'AI_ASSISTANT,DATA_MASKING',
    'installation-id': 'PCR-ABCD-EFGH-JKLM-NPQR'
  }, new Date('2026-01-01T00:00:00Z'))
  const key = issue(payload, privateKey)
  const ok = inspect(key, publicKey)
  if (!ok.valid || ok.payload.licensee !== payload.licensee) throw new Error('有效授权码未通过校验')
  const parts = key.split('.')
  const tamperedPayload = b64url(Buffer.from(JSON.stringify({ ...payload, edition: 'ENTERPRISE' })))
  if (inspect(`${parts[0]}.${tamperedPayload}.${parts[2]}`, publicKey).valid) throw new Error('篡改后的授权码竟然通过校验')
  const other = generateKeyPairSync('ed25519').publicKey
  if (inspect(key, other).valid) throw new Error('其他公钥竟然能校验通过')
  // 与 Java 端的公钥编码互通：SPKI DER base64 往返
  const roundTrip = createPublicKey({ key: Buffer.from(publicKeyToBase64(publicKey), 'base64'), format: 'der', type: 'spki' })
  if (!inspect(key, roundTrip).valid) throw new Error('公钥 base64 往返后校验失败')
  console.log('selftest ok')
}

const isMain = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)
if (isMain) {
  const opts = parseArgs(process.argv.slice(2))
  const cmd = opts._[0]
  switch (cmd) {
    case 'keygen':
      cmdKeygen(opts)
      break
    case 'issue':
      cmdIssue(opts)
      break
    case 'inspect':
      cmdInspect(opts)
      break
    case 'selftest':
      cmdSelftest()
      break
    default:
      console.log(`用法：
  node tools/license/pacer-license.mjs keygen --out ~/.pacer/license-private.pem
  node tools/license/pacer-license.mjs issue --private-key ~/.pacer/license-private.pem \\
       --edition PROFESSIONAL --licensee "客户公司" --expires 2027-12-31 \\
       [--installation-id PCR-XXXX-XXXX-XXXX-XXXX] [--max-instances 20] [--max-users 100] \\
       [--features AI_ASSISTANT,DATA_MASKING] [--product pacer-server] [--id LIC-0001] [--json]
  node tools/license/pacer-license.mjs inspect <授权码> [--public-key 路径]
  node tools/license/pacer-license.mjs selftest`)
      process.exit(cmd ? 1 : 0)
  }
}
