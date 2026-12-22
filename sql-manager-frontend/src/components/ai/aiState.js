import { onBeforeUnmount, ref } from 'vue'
import { useI18n } from 'vue-i18n'

export function aiErrorKey(error, te) {
  const key = error?.messageKey ?? error?.response?.data?.messageKey ?? error?.payload?.messageKey
  const code = typeof key === 'string' && /^ai\.error\.AI_[A-Z_]+$/.test(key) ? key.slice(9) : ''
  if (code && te(`dfAi.errors.${code}`)) return `dfAi.errors.${code}`
  if (error?.code === 'ECONNABORTED') return 'dfAi.errors.AI_TIMEOUT'
  if (error?.response?.status === 429) return 'dfAi.errors.AI_RATE_LIMIT'
  return 'dfAi.errors.generic'
}

// Both the creator's identity and the child component's lifetime must still match.
// Abort is best-effort only: closing cannot recall an already dispatched message.
export function useAiAction(session) {
  const { te } = useI18n()
  const busy = ref(false)
  const error = ref('')
  let current
  function cancel() {
    current?.abort()
    current = undefined
    busy.value = false
  }
  onBeforeUnmount(cancel)
  async function run(action, accept) {
    if (busy.value || !session.valid()) return
    const controller = new AbortController()
    const live = () => current === controller && session.valid()
    current = controller
    error.value = ''
    busy.value = true
    try {
      const result = await action(controller.signal)
      if (live()) await accept(result, live)
    } catch (err) {
      if (live()) error.value = aiErrorKey(err, te)
    } finally {
      if (current === controller) cancel()
    }
  }
  return { busy, error, run, cancel }
}

export const versioned = record => Number.isSafeInteger(record?.version) && record.version >= 0
export const isText = value => typeof value === 'string' && !!value.trim()
export const listOfText = list => Array.isArray(list) && list.every(isText)
export const validDirectory = list => Array.isArray(list) && list.every(p => isText(p?.id) && isText(p.label)
  && listOfText(p.models) && typeof p.local === 'boolean' && typeof p.requiresKey === 'boolean')
  && new Set(list.map(p => p.id)).size === list.length
export const maxLimits = { dailyLimit: 1000, maxTokens: 4096, timeoutSeconds: 60 }
export const validLimits = (record, max = maxLimits) => Object.keys(maxLimits).every(k =>
  Number.isInteger(record?.[k]) && record[k] >= 1 && record[k] <= max[k])

export function savedProvider(caps) {
  const profile = caps?.profile
  return caps?.providers.find(p => p.id === profile.providerId && p.models.includes(profile.model))
}

export function blockedReason(caps) {
  if (caps?.enabled !== true) return 'dfAi.errors.AI_DISABLED'
  if (caps.available !== true) return 'dfAi.errors.AI_UNAVAILABLE'
  const p = savedProvider(caps)
  const profile = caps.profile
  if (!p || !profile.version || profile.enabled !== true || (p.requiresKey && profile.keyConfigured !== true)
    || !validLimits(profile, caps.limits)) return 'dfAi.errors.AI_CONFIG_REQUIRED'
  if (caps.usage?.requests >= profile.dailyLimit) return 'dfAi.errors.AI_BUDGET'
  return ''
}
