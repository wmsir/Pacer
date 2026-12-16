import test from 'node:test'
import assert from 'node:assert/strict'
import { messages } from '../src/i18n.ts'

function collectKeys(obj: Record<string, any>, prefix = ''): string[] {
  const keys: string[] = []
  for (const [k, v] of Object.entries(obj)) {
    const full = prefix ? `${prefix}.${k}` : k
    if (v && typeof v === 'object') {
      keys.push(...collectKeys(v, full))
    } else {
      keys.push(full)
    }
  }
  return keys.sort()
}

test('zh and en i18n bundles have 100% key parity and non-empty values', () => {
  const zhKeys = collectKeys(messages.zh)
  const enKeys = collectKeys(messages.en)
  assert.deepEqual(zhKeys, enKeys)
  assert.ok(zhKeys.length >= 40, 'Expected comprehensive i18n keys')

  for (const lang of ['zh', 'en'] as const) {
    for (const k of zhKeys) {
      const val = k.split('.').reduce((acc: any, part) => acc?.[part], messages[lang])
      assert.equal(typeof val, 'string')
      assert.ok(val.trim().length > 0, `Empty translation for ${lang}.${k}`)
    }
  }
})
