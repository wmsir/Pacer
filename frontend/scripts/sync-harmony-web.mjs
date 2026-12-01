import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const frontendDir = path.resolve(__dirname, '..')
const repoRoot = path.resolve(frontendDir, '..')
const distDir = path.join(frontendDir, 'dist')
const harmonyDir = path.join(repoRoot, 'harmony-pc')
const targetDir = path.join(
  harmonyDir,
  'entry',
  'src',
  'main',
  'resources',
  'rawfile',
  'web'
)

if (!fs.existsSync(distDir)) {
  console.error('[sync-harmony-web] frontend/dist 不存在，请先执行 vite build --mode harmony')
  process.exit(1)
}

const distIndexHtmlPath = path.join(distDir, 'index.html')
if (!fs.existsSync(distIndexHtmlPath)) {
  console.error('[sync-harmony-web] frontend/dist/index.html 缺失，中止同步')
  process.exit(1)
}

const indexHtml = fs.readFileSync(distIndexHtmlPath, 'utf8')
const violations = []
if (/\.apk\b/i.test(indexHtml)) {
  violations.push('包含 .apk 站外下载链接')
}
if (indexHtml.includes('pacerGlobalAssistant')) {
  violations.push('包含 Web 专属 pacerGlobalAssistant 浮窗代码')
}
if (indexHtml.includes('src="/pacer/assets/"') || indexHtml.includes('/pacer/assets/')) {
  violations.push('包含错误的 Web 资源前缀 /pacer/assets/')
}
const scriptTagRe = /<script\b([^>]*)>([\s\S]*?)<\/script>/gi
let scriptMatch
while ((scriptMatch = scriptTagRe.exec(indexHtml)) !== null) {
  const attrs = scriptMatch[1] || ''
  const body = (scriptMatch[2] || '').trim()
  if (!/\bsrc\s*=/i.test(attrs) || body.length > 0) {
    violations.push('包含无 src 的内联 <script> 代码块（违反鸿蒙严格 CSP script-src \'self\' blob:）')
    break
  }
}

if (violations.length > 0) {
  console.error('[sync-harmony-web] 鸿蒙产物合规校验失败：')
  for (const v of violations) {
    console.error(`  - ${v}`)
  }
  process.exit(1)
}

fs.rmSync(targetDir, { recursive: true, force: true })
fs.mkdirSync(targetDir, { recursive: true })
fs.cpSync(distDir, targetDir, { recursive: true })

// 从 harmony-pc/AppScope/app.json5 读取当前版本号并同步到 HarmonyBridge.ets
const appJson5Path = path.join(harmonyDir, 'AppScope', 'app.json5')
let versionName = '1.0.0'
let versionCode = 1000000
if (fs.existsSync(appJson5Path)) {
  const txt = fs.readFileSync(appJson5Path, 'utf8')
  const mVer = txt.match(/"versionName"\s*:\s*"([^"]+)"/)
  const mCode = txt.match(/"versionCode"\s*:\s*(\d+)/)
  if (mVer) versionName = mVer[1]
  if (mCode) versionCode = parseInt(mCode[1], 10) || versionCode
}

const bridgePath = path.join(
  harmonyDir,
  'entry',
  'src',
  'main',
  'ets',
  'bridge',
  'HarmonyBridge.ets'
)
if (fs.existsSync(bridgePath)) {
  const bridgeTxt = fs.readFileSync(bridgePath, 'utf8')
  const nextBridgeTxt = bridgeTxt.replace(
    /readonly\s+appVersion\s*:\s*string\s*=\s*'[^']*'/,
    `readonly appVersion: string = '${versionName}'`
  )
  if (nextBridgeTxt !== bridgeTxt) {
    fs.writeFileSync(bridgePath, nextBridgeTxt, 'utf8')
  }
}

console.log(
  `[sync-harmony-web] 已同步 frontend/dist -> ${path.relative(repoRoot, targetDir)} (v${versionName}, code=${versionCode})`
)
