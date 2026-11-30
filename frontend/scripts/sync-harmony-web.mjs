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
  let bridgeTxt = fs.readFileSync(bridgePath, 'utf8')
  bridgeTxt = bridgeTxt.replace(
    /readonly\s+appVersion\s*:\s*string\s*=\s*'[^']*'/,
    `readonly appVersion: string = '${versionName}'`
  )
  fs.writeFileSync(bridgePath, bridgeTxt, 'utf8')
}

console.log(
  `[sync-harmony-web] 已同步 frontend/dist -> ${path.relative(repoRoot, targetDir)} (v${versionName}, code=${versionCode})`
)
