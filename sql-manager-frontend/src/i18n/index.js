import { computed } from 'vue'
import { createI18n } from 'vue-i18n'
import zhCN from './locales/zh-CN'
import enUS from './locales/en-US'

export const LOCALE_STORAGE_KEY = 'sql-manager.locale'
export const SUPPORTED_LOCALES = Object.freeze(['zh-CN', 'en-US'])

export function normalizeLocale(value) {
  const normalized = String(value || '').trim().replace(/_/g, '-').toLowerCase()
  return normalized === 'en' || normalized.startsWith('en-') ? 'en-US' : 'zh-CN'
}

function initialLocale() {
  if (typeof window === 'undefined') return 'zh-CN'
  try {
    return normalizeLocale(window.localStorage.getItem(LOCALE_STORAGE_KEY) || 'zh-CN')
  } catch {
    return 'zh-CN'
  }
}

const i18n = createI18n({
  legacy: false,
  globalInjection: true,
  locale: initialLocale(),
  fallbackLocale: 'zh-CN',
  fallbackWarn: false,
  missingWarn: import.meta.env.DEV,
  messages: {
    'zh-CN': zhCN,
    'en-US': enUS
  }
})

export const activeLocale = computed(() => i18n.global.locale.value)

export function setLocale(value) {
  const locale = normalizeLocale(value)
  i18n.global.locale.value = locale
  if (typeof window !== 'undefined') {
    try {
      window.localStorage.setItem(LOCALE_STORAGE_KEY, locale)
    } catch {
      // Privacy settings can block localStorage; keep the locale in memory.
    }
  }
  return locale
}

export function translate(key, params) {
  return i18n.global.t(key, params)
}

export function hasTranslation(key) {
  return typeof key === 'string' && i18n.global.te(key)
}

export default i18n
