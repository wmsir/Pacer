import test from 'node:test'
import assert from 'node:assert/strict'
import {
  SUPPORTED_LOCALES,
  normalizeAppLocale,
  isRtlLocale,
  setAppLocale,
  formatLocaleNumber,
  formatLocaleDate,
  formatLocaleCurrency,
  messages
} from '../src/i18n'

const EXPECTED_LOCALES = [
  'en',
  'zh-CN',
  'zh-TW',
  'de',
  'ja',
  'hi',
  'fr',
  'ru',
  'it',
  'pt',
  'ko',
  'es',
  'tr',
  'id',
  'nl',
  'ar',
  'vi'
] as const

test('Pacer Web Console exports all 17 canonical locales with native names', () => {
  assert.equal(SUPPORTED_LOCALES.length, 17)
  assert.deepEqual(
    SUPPORTED_LOCALES.map((l) => l.code),
    [...EXPECTED_LOCALES]
  )
  assert.equal(
    SUPPORTED_LOCALES.find((l) => l.code === 'ja')?.nativeName,
    '日本語'
  )
  assert.equal(
    SUPPORTED_LOCALES.find((l) => l.code === 'ko')?.nativeName,
    '한국어'
  )
  assert.equal(
    SUPPORTED_LOCALES.find((l) => l.code === 'vi')?.nativeName,
    'Tiếng Việt'
  )
  assert.equal(
    SUPPORTED_LOCALES.find((l) => l.code === 'ar')?.nativeName,
    'العربية'
  )
})

test('normalizeAppLocale handles legacy zh/en-US and falls back unsupported locales to en', () => {
  assert.equal(normalizeAppLocale('zh'), 'zh-CN')
  assert.equal(normalizeAppLocale('zh-Hans-CN'), 'zh-CN')
  assert.equal(normalizeAppLocale('zh-HK'), 'zh-TW')
  assert.equal(normalizeAppLocale('en-US'), 'en')
  assert.equal(normalizeAppLocale('pt-BR'), 'pt')
  assert.equal(normalizeAppLocale('sv-SE'), 'en')
  assert.equal(normalizeAppLocale('uk-UA'), 'en')
  assert.equal(normalizeAppLocale(''), 'en')
})

test('Arabic is strictly RTL and all other 16 locales are LTR', () => {
  assert.equal(isRtlLocale('ar'), true)
  for (const loc of EXPECTED_LOCALES) {
    if (loc !== 'ar') {
      assert.equal(isRtlLocale(loc), false)
    }
  }
})

test('Every locale bundle provides structured keys and phrases, and Intl formatters work', () => {
  for (const loc of EXPECTED_LOCALES) {
    const bundle = messages[loc]
    assert.ok(bundle, `missing bundle for ${loc}`)
    assert.ok(bundle.menu.dashboard.length > 0, `empty menu.dashboard for ${loc}`)
    assert.ok(bundle.header.switchLang.length > 0, `empty header.switchLang for ${loc}`)
    assert.ok(bundle.onboarding.title.length > 0, `empty onboarding.title for ${loc}`)
  }

  setAppLocale('de', false)
  assert.ok(formatLocaleNumber(1234567.89).length > 0)
  assert.ok(formatLocaleDate('2026-12-17T00:00:00Z').length > 0)
  assert.ok(formatLocaleCurrency(99.5, 'EUR').includes('€') || formatLocaleCurrency(99.5, 'EUR').includes('EUR'))

  setAppLocale('en', false)
})
