import { activeLocale, translate } from '@/i18n'

export function formatNumber(value, fallback = '0') {
  if (value == null || Number.isNaN(Number(value))) return fallback
  return new Intl.NumberFormat(activeLocale.value).format(Number(value))
}

export function formatDuration(seconds, fallback = '-') {
  if (!seconds || seconds <= 0) return fallback
  if (seconds < 60) return translate('format.seconds', { count: seconds })
  if (seconds < 3600) {
    return translate('format.minutesSeconds', {
      minutes: Math.floor(seconds / 60),
      seconds: seconds % 60
    })
  }
  return translate('format.hoursMinutes', {
    hours: Math.floor(seconds / 3600),
    minutes: Math.floor((seconds % 3600) / 60)
  })
}
