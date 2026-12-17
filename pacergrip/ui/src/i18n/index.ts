import { computed, ref } from 'vue';
import { getInitialLocale } from '../api/ipc';
import { syncDomLocale } from './domBridge';

import enJson from './locales/en.json';
import zhCNJson from './locales/zh-CN.json';
import zhTWJson from './locales/zh-TW.json';
import deJson from './locales/de.json';
import jaJson from './locales/ja.json';
import hiJson from './locales/hi.json';
import frJson from './locales/fr.json';
import ruJson from './locales/ru.json';
import itJson from './locales/it.json';
import ptJson from './locales/pt.json';
import koJson from './locales/ko.json';
import esJson from './locales/es.json';
import trJson from './locales/tr.json';
import idJson from './locales/id.json';
import nlJson from './locales/nl.json';
import arJson from './locales/ar.json';
import viJson from './locales/vi.json';

export type Locale =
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
  | 'vi';

export interface LocaleOption {
  code: Locale;
  nativeName: string;
  dir: 'ltr' | 'rtl';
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
  { code: 'vi', nativeName: 'Tiếng Việt', dir: 'ltr' },
] as const;

type LocaleBundle = {
  messages: Record<string, string>;
  phrases: Record<string, string>;
};

const BUNDLES: Record<Locale, LocaleBundle> = {
  en: enJson as LocaleBundle,
  'zh-CN': zhCNJson as LocaleBundle,
  'zh-TW': zhTWJson as LocaleBundle,
  de: deJson as LocaleBundle,
  ja: jaJson as LocaleBundle,
  hi: hiJson as LocaleBundle,
  fr: frJson as LocaleBundle,
  ru: ruJson as LocaleBundle,
  it: itJson as LocaleBundle,
  pt: ptJson as LocaleBundle,
  ko: koJson as LocaleBundle,
  es: esJson as LocaleBundle,
  tr: trJson as LocaleBundle,
  id: idJson as LocaleBundle,
  nl: nlJson as LocaleBundle,
  ar: arJson as LocaleBundle,
  vi: viJson as LocaleBundle,
};

export type MessageKey = keyof (typeof zhCNJson)['messages'];

const STORAGE_KEY = 'pacergrip.locale';
const MOD_KEY =
  typeof navigator !== 'undefined' && /mac|darwin/i.test(navigator.platform || navigator.userAgent)
    ? '⌘'
    : 'Ctrl';

const SUPPORTED_SET = new Set<string>(SUPPORTED_LOCALES.map((item) => item.code));

export function normalizeLocale(raw?: string | null): Locale {
  if (!raw) return 'en';
  const cleaned = String(raw).trim().replace(/_/g, '-');
  if (!cleaned) return 'en';
  if (SUPPORTED_SET.has(cleaned)) return cleaned as Locale;
  const lower = cleaned.toLowerCase();
  if (lower === 'en-us' || lower === 'en-gb' || lower.startsWith('en-')) return 'en';
  if (lower === 'zh' || lower === 'zh-cn' || lower === 'zh-sg' || lower.startsWith('zh-hans')) {
    return 'zh-CN';
  }
  if (
    lower === 'zh-tw' ||
    lower === 'zh-hk' ||
    lower === 'zh-mo' ||
    lower.startsWith('zh-hant')
  ) {
    return 'zh-TW';
  }
  const base = lower.split('-')[0];
  if (SUPPORTED_SET.has(base)) return base as Locale;
  return 'en';
}

export function isRtlLocale(locale: Locale): boolean {
  return locale === 'ar';
}

export function detectSystemLocale(): Locale {
  if (typeof navigator !== 'undefined') {
    const langs =
      Array.isArray(navigator.languages) && navigator.languages.length > 0
        ? navigator.languages
        : [navigator.language];
    for (const candidate of langs) {
      if (!candidate) continue;
      const mapped = normalizeLocale(candidate);
      if (mapped !== 'en' || candidate.toLowerCase().startsWith('en')) {
        return mapped;
      }
    }
  }
  return 'en';
}

function readSavedLocale(): Locale | null {
  try {
    if (typeof localStorage === 'undefined') return null;
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw || raw === 'auto') return null;
    return normalizeLocale(raw);
  } catch {
    return null;
  }
}

function applyDocumentLocale(locale: Locale): void {
  if (typeof document !== 'undefined') {
    document.documentElement.lang = locale;
    document.documentElement.dir = isRtlLocale(locale) ? 'rtl' : 'ltr';
  }
  const bundle = BUNDLES[locale] ?? BUNDLES.en;
  syncDomLocale(locale, bundle.phrases);
}

const initialLocale: Locale = readSavedLocale() ?? detectSystemLocale();
export const currentLocale = ref<Locale>(initialLocale);
applyDocumentLocale(initialLocale);

export function setLocale(locale: Locale | string, persist = true): void {
  const resolved = normalizeLocale(locale);
  currentLocale.value = resolved;
  if (persist && typeof localStorage !== 'undefined') {
    try {
      localStorage.setItem(STORAGE_KEY, resolved);
    } catch {
      // ignore
    }
  }
  applyDocumentLocale(resolved);
}

export async function initLocaleFromHost(): Promise<Locale> {
  const saved = readSavedLocale();
  if (saved) {
    applyDocumentLocale(saved);
    return saved;
  }
  const hostLocale = await getInitialLocale();
  const resolved = hostLocale ? normalizeLocale(hostLocale) : detectSystemLocale();
  setLocale(resolved, false);
  return resolved;
}

export function getLocaleNativeName(locale: Locale): string {
  return SUPPORTED_LOCALES.find((l) => l.code === locale)?.nativeName ?? locale;
}

export function translateKey(key: MessageKey, params?: Record<string, string | number>): string {
  const bundle = BUNDLES[currentLocale.value] ?? BUNDLES.en;
  let text: string =
    bundle.messages[key] ?? BUNDLES.en.messages[key] ?? BUNDLES['zh-CN'].messages[key] ?? key;
  text = text.replace(/\{mod\}/g, MOD_KEY);
  if (params) {
    for (const [k, v] of Object.entries(params)) {
      text = text.replace(new RegExp(`\\{${k}\\}`, 'g'), String(v));
    }
  }
  return text;
}

export function formatLocaleDate(
  value: Date | number | string,
  options?: Intl.DateTimeFormatOptions,
): string {
  const d = value instanceof Date ? value : new Date(value);
  if (Number.isNaN(d.getTime())) return String(value ?? '');
  try {
    return new Intl.DateTimeFormat(currentLocale.value, options ?? { dateStyle: 'medium' }).format(d);
  } catch {
    return d.toISOString().slice(0, 10);
  }
}

export function formatLocaleDateTime(
  value: Date | number | string,
  options?: Intl.DateTimeFormatOptions,
): string {
  const d = value instanceof Date ? value : new Date(value);
  if (Number.isNaN(d.getTime())) return String(value ?? '');
  try {
    return new Intl.DateTimeFormat(
      currentLocale.value,
      options ?? { dateStyle: 'medium', timeStyle: 'short' },
    ).format(d);
  } catch {
    return d.toISOString();
  }
}

export function formatLocaleNumber(
  value: number,
  options?: Intl.NumberFormatOptions,
): string {
  if (!Number.isFinite(value)) return String(value);
  try {
    return new Intl.NumberFormat(currentLocale.value, options).format(value);
  } catch {
    return String(value);
  }
}

export function formatLocaleCurrency(value: number, currency = 'USD'): string {
  if (!Number.isFinite(value)) return String(value);
  try {
    return new Intl.NumberFormat(currentLocale.value, {
      style: 'currency',
      currency,
    }).format(value);
  } catch {
    return `${currency} ${value}`;
  }
}

export function useI18n() {
  const locale = computed(() => currentLocale.value);
  function t(key: MessageKey, params?: Record<string, string | number>): string {
    return translateKey(key, params);
  }
  function toggleLocale() {
    setLocale(currentLocale.value === 'zh-CN' ? 'en' : 'zh-CN');
  }
  return {
    locale,
    t,
    setLocale,
    toggleLocale,
    supportedLocales: SUPPORTED_LOCALES,
    getLocaleNativeName,
    formatLocaleDate,
    formatLocaleDateTime,
    formatLocaleNumber,
    formatLocaleCurrency,
  };
}
