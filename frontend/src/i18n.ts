import { createI18n } from 'vue-i18n'
import { syncWebDomLocale } from './utils/i18nDomBridge'

import enJson from './locales/en.json'
import zhCNJson from './locales/zh-CN.json'
import zhTWJson from './locales/zh-TW.json'
import deJson from './locales/de.json'
import jaJson from './locales/ja.json'
import hiJson from './locales/hi.json'
import frJson from './locales/fr.json'
import ruJson from './locales/ru.json'
import itJson from './locales/it.json'
import ptJson from './locales/pt.json'
import koJson from './locales/ko.json'
import esJson from './locales/es.json'
import trJson from './locales/tr.json'
import idJson from './locales/id.json'
import nlJson from './locales/nl.json'
import arJson from './locales/ar.json'
import viJson from './locales/vi.json'

export type AppLocale =
  | 'en'
  | 'zh-CN'
  | 'zh-TW'
  | 'de'
  | 'ja'
  | 'hi'
  | 'fr'
  | 'ru'
  | 'it'
  | 'pt'
  | 'ko'
  | 'es'
  | 'tr'
  | 'id'
  | 'nl'
  | 'ar'
  | 'vi'

export interface LocaleOption {
  code: AppLocale
  nativeName: string
  dir: 'ltr' | 'rtl'
}

export const SUPPORTED_LOCALES: readonly LocaleOption[] = [
  { code: 'en', nativeName: 'English', dir: 'ltr' },
  { code: 'zh-CN', nativeName: '简体中文', dir: 'ltr' },
  { code: 'zh-TW', nativeName: '繁體中文', dir: 'ltr' },
  { code: 'de', nativeName: 'Deutsch', dir: 'ltr' },
  { code: 'ja', nativeName: '日本語', dir: 'ltr' },
  { code: 'hi', nativeName: 'हिन्दी', dir: 'ltr' },
  { code: 'fr', nativeName: 'Français', dir: 'ltr' },
  { code: 'ru', nativeName: 'Русский', dir: 'ltr' },
  { code: 'it', nativeName: 'Italiano', dir: 'ltr' },
  { code: 'pt', nativeName: 'Português', dir: 'ltr' },
  { code: 'ko', nativeName: '한국어', dir: 'ltr' },
  { code: 'es', nativeName: 'Español', dir: 'ltr' },
  { code: 'tr', nativeName: 'Türkçe', dir: 'ltr' },
  { code: 'id', nativeName: 'Bahasa Indonesia', dir: 'ltr' },
  { code: 'nl', nativeName: 'Nederlands', dir: 'ltr' },
  { code: 'ar', nativeName: 'العربية', dir: 'rtl' },
  { code: 'vi', nativeName: 'Tiếng Việt', dir: 'ltr' }
] as const

type LocalePayload = typeof zhCNJson

export const messages: Record<AppLocale, LocalePayload> = {
  en: enJson as LocalePayload,
  'zh-CN': zhCNJson,
  'zh-TW': zhTWJson as LocalePayload,
  de: deJson as LocalePayload,
  ja: jaJson as LocalePayload,
  hi: hiJson as LocalePayload,
  fr: frJson as LocalePayload,
  ru: ruJson as LocalePayload,
  it: itJson as LocalePayload,
  pt: ptJson as LocalePayload,
  ko: koJson as LocalePayload,
  es: esJson as LocalePayload,
  tr: trJson as LocalePayload,
  id: idJson as LocalePayload,
  nl: nlJson as LocalePayload,
  ar: arJson as LocalePayload,
  vi: viJson as LocalePayload
}

const SUPPORTED_SET = new Set<string>(SUPPORTED_LOCALES.map((item) => item.code))

export function normalizeAppLocale(raw?: string | null): AppLocale {
  if (!raw) return 'en'
  const cleaned = String(raw).trim().replace(/_/g, '-')
  if (!cleaned) return 'en'
  if (SUPPORTED_SET.has(cleaned)) return cleaned as AppLocale
  const lower = cleaned.toLowerCase()
  if (lower === 'en' || lower.startsWith('en-')) return 'en'
  if (lower === 'zh' || lower === 'zh-cn' || lower === 'zh-sg' || lower.startsWith('zh-hans')) {
    return 'zh-CN'
  }
  if (
    lower === 'zh-tw' ||
    lower === 'zh-hk' ||
    lower === 'zh-mo' ||
    lower.startsWith('zh-hant')
  ) {
    return 'zh-TW'
  }
  const base = lower.split('-')[0]
  if (SUPPORTED_SET.has(base)) return base as AppLocale
  return 'en'
}

export function isRtlLocale(locale: AppLocale): boolean {
  return locale === 'ar'
}

export function detectSystemLocale(): AppLocale {
  if (typeof navigator !== 'undefined') {
    const langs =
      Array.isArray(navigator.languages) && navigator.languages.length > 0
        ? navigator.languages
        : [navigator.language]
    for (const candidate of langs) {
      if (!candidate) continue
      const mapped = normalizeAppLocale(candidate)
      if (mapped !== 'en' || candidate.toLowerCase().startsWith('en')) {
        return mapped
      }
    }
  }
  return 'en'
}

export function getSavedLocale(): AppLocale {
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem('language') : null
    if (raw && raw.trim()) {
      return normalizeAppLocale(raw)
    }
  } catch {
    // ignore
  }
  return detectSystemLocale()
}

export function getLocaleNativeName(locale: string): string {
  const norm = normalizeAppLocale(locale)
  return SUPPORTED_LOCALES.find((item) => item.code === norm)?.nativeName ?? norm
}

const initialLocale = getSavedLocale()

const i18n = createI18n({
  legacy: false,
  locale: initialLocale,
  fallbackLocale: 'en',
  messages
})

function applyDocumentLocale(lang: AppLocale): void {
  if (typeof document !== 'undefined') {
    document.documentElement.lang = lang
    document.documentElement.dir = isRtlLocale(lang) ? 'rtl' : 'ltr'
  }
  const payload = messages[lang] ?? messages.en
  syncWebDomLocale(lang, (payload.phrases as Record<string, string>) ?? {})
}

export function initAppLocale(): AppLocale {
  const current = normalizeAppLocale(String(i18n.global.locale.value))
  applyDocumentLocale(current)
  return current
}

export function setAppLocale(lang: string, persist = true): AppLocale {
  const resolved = normalizeAppLocale(lang)
  i18n.global.locale.value = resolved
  if (persist) {
    try {
      if (typeof localStorage !== 'undefined') {
        localStorage.setItem('language', resolved)
      }
    } catch {
      // ignore
    }
  }
  applyDocumentLocale(resolved)
  return resolved
}

export function formatLocaleDate(
  value: Date | number | string,
  options?: Intl.DateTimeFormatOptions
): string {
  const d = value instanceof Date ? value : new Date(value)
  if (Number.isNaN(d.getTime())) return String(value ?? '')
  try {
    return new Intl.DateTimeFormat(
      String(i18n.global.locale.value),
      options ?? { dateStyle: 'medium' }
    ).format(d)
  } catch {
    return d.toISOString().slice(0, 10)
  }
}

export function formatLocaleDateTime(
  value: Date | number | string,
  options?: Intl.DateTimeFormatOptions
): string {
  const d = value instanceof Date ? value : new Date(value)
  if (Number.isNaN(d.getTime())) return String(value ?? '')
  try {
    return new Intl.DateTimeFormat(
      String(i18n.global.locale.value),
      options ?? { dateStyle: 'medium', timeStyle: 'short' }
    ).format(d)
  } catch {
    return d.toISOString()
  }
}

export function formatLocaleNumber(
  value: number,
  options?: Intl.NumberFormatOptions
): string {
  if (!Number.isFinite(value)) return String(value)
  try {
    return new Intl.NumberFormat(String(i18n.global.locale.value), options).format(value)
  } catch {
    return String(value)
  }
}

export function formatLocaleCurrency(value: number, currency = 'USD'): string {
  if (!Number.isFinite(value)) return String(value)
  try {
    return new Intl.NumberFormat(String(i18n.global.locale.value), {
      style: 'currency',
      currency
    }).format(value)
  } catch {
    return `${currency} ${value}`
  }
}

export default i18n
