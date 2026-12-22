import { parseEtlJson } from '@/utils/etlJson'

// All failures stay in the drawer. Only the application API sees these requests.
async function call(method, path, signal, options) {
  // The shell is also mounted on public routes; do not load request/router before an explicit action.
  const { default: request } = await import('@/utils/request')
  if (signal?.aborted) throw new Error('AI_CANCELLED')
  return request({ method, url: `/ai/${path}`, silent: true, signal, ...options })
}
// The provider can take up to 60 s; allow the application to return its own timeout.
const providerTimeout = 70000

export const getAiCapabilities = signal => call('get', 'capabilities', signal)
export const getAiPolicy = signal => call('get', 'policy', signal)
export const saveAiPolicy = (data, signal) => call('put', 'policy', signal, { data })
export const saveAiModel = (data, signal) => call('put', 'me/model', signal, { data })
export const revokeAiModel = (version, signal) => call('delete', 'me/model', signal, { params: { version } })
export const testAiModel = (version, signal) => call('post', 'me/model/test', signal, {
  data: { version, confirm: true }, timeout: providerTimeout
})
export const previewAi = (data, signal) => call('post', 'preview', signal, { data })
export const assistAi = (input, approvalId, signal) => call('post', 'assist', signal, {
  data: { ...input, approvalId, confirm: true }, timeout: providerTimeout, transformResponse: [parseEtlJson]
})
export const feedbackAi = (requestId, decision, signal) => call('post', 'feedback', signal, { data: { requestId, decision } })
