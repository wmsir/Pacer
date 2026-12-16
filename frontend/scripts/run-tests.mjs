import { build } from 'esbuild'
import { mkdtempSync, readdirSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { spawnSync } from 'node:child_process'

const testsDir = resolve(process.cwd(), 'tests')
const files = readdirSync(testsDir)
  .filter((f) => f.endsWith('.test.ts') || f.endsWith('.test.mjs'))
  .sort()

if (files.length === 0) {
  console.error('No frontend test files found in', testsDir)
  process.exit(1)
}

const outDir = mkdtempSync(join(tmpdir(), 'pacer-fe-tests-'))
try {
  const outFiles = []
  for (const file of files) {
    const entry = join(testsDir, file)
    const outFile = join(outDir, file.replace(/\.ts$/, '.mjs'))
    await build({
      entryPoints: [entry],
      outfile: outFile,
      bundle: true,
      platform: 'node',
      format: 'esm',
      target: 'node20',
      external: ['node:*'],
      logLevel: 'silent'
    })
    outFiles.push(outFile)
  }

  const res = spawnSync(process.execPath, ['--test', ...outFiles], {
    stdio: 'inherit'
  })
  process.exit(res.status ?? 1)
} finally {
  rmSync(outDir, { recursive: true, force: true })
}
