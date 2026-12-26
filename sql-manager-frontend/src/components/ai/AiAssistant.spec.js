import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { DOMWrapper, flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { reactive } from 'vue'
import i18n, { setLocale, translate } from '@/i18n'
import { useUserStore } from '@/stores/user'
import AiAssistant from './AiAssistant.vue'
import { openAiAssistant, registerAiPage } from './aiBridge'

const api = vi.hoisted(() => ({ route: null, request: vi.fn() }))
vi.mock('vue-router', () => ({ useRoute: () => api.route }))
vi.mock('@/utils/request', () => ({ default: api.request }))

const service = { id: 'alpha', label: 'Alpha', models: ['mock-one', 'mock-two'], kind: 'OPENAI_COMPATIBLE', requiresKey: true, local: false, structured: true }
const selfHosted = { id: 'beta', label: 'Beta', models: ['beta-1'], kind: 'OLLAMA', requiresKey: false, local: true, structured: false }
const limits = { maxTokens: 1024, dailyLimit: 10, timeoutSeconds: 20 }
const profile = { version: 4, providerId: 'alpha', model: 'mock-one', enabled: true, keyConfigured: true, ...limits }
const policy = { version: 2, enabled: true, localOnly: false, allowContext: true, providerIds: ['alpha', 'beta'], ...limits }
const facts = [{ label: 'Rows', value: 'Unknown', source: 'Example report' }]
const warnings = ['Sample only']
const preview = () => ({ approvalId: 'approval-1', model: profile.model, providerId: service.id, local: false,
  expiresAt: new Date(Date.now() + 60000).toISOString(), content: 'EXACT MESSAGE', facts, warnings })
const answer = { requestId: 'ref-1', model: profile.model, answer: 'SYNTHETIC REPLY', usage: { known: false }, facts, warnings }
const proposal = { type: 'SQL', sql: 'SELECT 1', changes: ['New query'], missing: ['Check dialect'] }
const flowId = '133e3411-80ac-47e0-be6c-57cbd33ef774'
const runId = '99ee0f3f-6664-4d14-9f25-ef810eb93876'
const sqlPage = { stamp: 'PRIVATE STAMP', dialect: 'ANSI', editor: 'PRIVATE EDITOR', raw: 'PRIVATE DATA' }
const flowPage = { stamp: 'draft-1', flowId, revision: 3, generation: 4, runId }
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

let wrapper, user, pinia, caps, unregister, apply, returnTo
const find = id => document.querySelector(`[data-testid="ai-${id}"]`)
const field = id => {
  expect(find(id), `Expected ${id} in ${document.body.textContent}`).not.toBeNull()
  return new DOMWrapper(find(id))
}
const calls = () => api.request.mock.calls.map(([config]) => config)
const urls = () => calls().map(config => config.url)
const last = () => calls().at(-1)
const text = () => document.body.textContent
async function settle() {
  await flushPromises()
  await vi.dynamicImportSettled()
  await flushPromises()
}
async function click(id) {
  field(id).element.click()
  await settle()
}
function login(role = 'DBA', id = 12) {
  user.setToken(`session-${id}`)
  user.setUserInfo({ id, username: `tester-${id}`, role })
}
function register(snapshot) {
  unregister = registerAiPage({ snapshot: () => snapshot, apply })
}
async function open(task = 'HELP', page = 'Dashboard', snapshot) {
  api.route.name = page
  if (snapshot) register(snapshot)
  returnTo.focus()
  expect(openAiAssistant(task)).toBe(true)
  await settle()
}
async function prepare(value = preview()) {
  await field('question').setValue('A synthetic question')
  api.request.mockResolvedValueOnce(value)
  await click('preview')
}
async function send(result = answer) {
  api.request.mockResolvedValueOnce(result)
  await click('send')
}
async function draft(snapshot = sqlPage) {
  await open('SQL', 'SqlWorkbench', snapshot)
  await prepare()
  await send({ ...answer, proposal })
}

beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  setLocale('zh-CN')
  pinia = createPinia()
  setActivePinia(pinia)
  user = useUserStore()
  login()
  api.route = reactive({ name: 'Dashboard', fullPath: '/example', meta: {}, params: {} })
  caps = { enabled: true, available: true, profile: { ...profile }, providers: [{ ...service }, { ...selfHosted }],
    limits: { ...limits, allowContext: true }, usage: { requests: 1, tokens: 11, unknown: 0 }, policyVersion: 2 }
  api.request.mockReset().mockImplementation(async config => {
    if (config.url === '/ai/capabilities' && config.method === 'get') return caps
    if (config.url === '/ai/policy' && config.method === 'get') return { ...policy, providers: caps.providers }
    throw new Error('Unexpected request')
  })
  apply = vi.fn().mockResolvedValue(true)
  // jsdom does not implement native dialog methods. Real focus trapping and
  // viewport layout are checked separately in browser acceptance.
  vi.stubGlobal('HTMLDialogElement', window.HTMLDialogElement)
  Object.defineProperties(HTMLDialogElement.prototype, {
    showModal: { value() { this.open = true; this.querySelector('[autofocus]').focus() }, configurable: true },
    close: { value() { this.open = false }, configurable: true }
  })
  returnTo = document.createElement('button')
  document.body.append(returnTo)
  wrapper = mount(AiAssistant, { attachTo: document.body, global: { plugins: [pinia, i18n] } })
})
afterEach(() => {
  wrapper.unmount()
  unregister?.()
  unregister = undefined
  document.body.replaceChildren()
  delete HTMLDialogElement.prototype.showModal
  delete HTMLDialogElement.prototype.close
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('Assistant shell and personal settings', () => {
  it.each(['zh-CN', 'en-US'])('opens on demand, labels inputs and restores keyboard focus: %s', async locale => {
    setLocale(locale)
    expect(api.request).not.toHaveBeenCalled()
    expect(openAiAssistant('POLICY')).toBe(false)
    expect(openAiAssistant('SQL')).toBe(false)
    await open()
    expect(find('drawer').open).toBe(true)
    expect(find('drawer').getAttribute('aria-labelledby')).toBe('df-ai-title')
    expect(document.activeElement).toBe(find('close'))
    expect(find('POLICY')).toBeNull()
    expect(urls()).toEqual(['/ai/capabilities'])
    expect(text()).toContain('tester-12')
    expect(text()).toContain(translate('dfAi.pages.Dashboard'))
    expect(text()).not.toContain('dfAi.')
    for (const input of find('drawer').querySelectorAll('input, textarea, select')) expect(input.labels.length).toBeGreaterThan(0)
    await click('example')
    expect(document.activeElement).toBe(find('question'))
    expect(find('question').value).toBe(translate('dfAi.pages.Dashboard'))
    expect(find('example')).toBeNull()
    await field('question').setValue('')
    expect(find('example')).toBeTruthy()
    await field('question').trigger('keydown', { key: 'Escape' })
    await settle()
    expect(find('drawer')).toBeNull()
    expect(document.activeElement).toBe(returnTo)
    expect(urls()).toEqual(['/ai/capabilities'])
  })

  it.each([
    ['AI_DISABLED', c => { c.enabled = false }], ['AI_UNAVAILABLE', c => { c.available = false }],
    ['AI_CONFIG_REQUIRED', c => { c.profile.enabled = false }], ['AI_CONFIG_REQUIRED', c => { c.profile.keyConfigured = false }],
    ['AI_CONFIG_REQUIRED', c => { c.profile.model = 'removed' }], ['AI_BUDGET', c => { c.usage.requests = 10 }]
  ])('blocks new model calls for %s', async (code, change) => {
    change(caps)
    await open()
    expect(text()).toContain(translate(`dfAi.errors.${code}`))
    expect(find('preview')).toBeNull()
    await click('MODEL')
    expect(find('test').disabled).toBe(true)
    await click('test')
    expect(urls()).toEqual(['/ai/capabilities', '/ai/capabilities'])
  })

  it('never persists a typed key, clears it on provider change and saves without a probe', async () => {
    await open('MODEL')
    expect(find('key').type).toBe('password')
    expect(find('key').value).toBe('')
    await field('key').setValue('synthetic input')
    expect(find('test').disabled).toBe(true)
    await field('provider').setValue('beta')
    expect(find('key')).toBeNull()
    expect(find('model').value).toBe('')
    await field('provider').setValue('alpha')
    expect(find('key').value).toBe('')
    await field('model').setValue('mock-two')
    await field('key').setValue('replacement example')
    await field('dailyLimit').setValue('11')
    expect(find('save').disabled).toBe(true)
    await field('dailyLimit').setValue('8')
    api.request.mockResolvedValueOnce({ ...profile, version: 5 })
    await click('save')
    expect(urls()).toEqual(['/ai/capabilities', '/ai/me/model', '/ai/capabilities'])
    expect(calls()[1]).toMatchObject({ method: 'put', silent: true })
    expect(calls()[1].data).toEqual({ version: 4, providerId: 'alpha', model: 'mock-two', enabled: true,
      ...limits, dailyLimit: 8, apiKey: 'replacement example' })
    expect(find('key').value).toBe('')
    expect(text()).toContain(translate('dfAi.saved'))
    expect(JSON.stringify([localStorage, sessionStorage, document.body.innerHTML])).not.toMatch(/replacement example|synthetic input/)
  })

  it('keeps an existing key only for the same service, and permits disabling it', async () => {
    caps.providers.push({ ...service, id: 'gamma' })
    await open('MODEL')
    await field('provider').setValue('gamma')
    await field('model').setValue('mock-one')
    expect(find('save').disabled).toBe(true)
    await field('provider').setValue('alpha')
    await field('model').setValue('mock-one')
    await field('enabled').setValue(false)
    api.request.mockRejectedValueOnce({ messageKey: 'ai.error.AI_CONFLICT', message: 'PRIVATE ERROR' })
    await click('save')
    expect(last().data).toEqual({ version: 4, providerId: 'alpha', model: profile.model, enabled: false, ...limits })
    expect(text()).toContain(translate('dfAi.errors.AI_CONFLICT'))
    expect(text()).not.toContain('PRIVATE ERROR')
    expect(api.request).toHaveBeenCalledTimes(2)
  })

  it('tests only after confirmation using the saved version and no typed content', async () => {
    await open('MODEL')
    await click('test')
    expect(api.request).toHaveBeenCalledOnce()
    expect(text()).toContain('alpha / mock-one')
    expect(document.activeElement.textContent).toContain(translate('dfAi.cancel'))
    api.request.mockResolvedValueOnce({ ok: true, requestId: 'probe', model: profile.model })
    await click('confirm')
    expect(calls()[1]).toMatchObject({ method: 'post', url: '/ai/me/model/test', timeout: 70000, silent: true })
    expect(calls()[1].data).toEqual({ confirm: true, version: 4 })
    expect(text()).toContain(translate('dfAi.connected'))
  })

  it.each([true, false])('revokes a versioned record even if AI is disabled and keyConfigured is %s', async keyConfigured => {
    Object.assign(caps, { enabled: false, available: false, providers: [], profile: { version: 5, enabled: false, keyConfigured } })
    await open('MODEL')
    expect(find('save').disabled).toBe(true)
    await click('revoke')
    expect(api.request).toHaveBeenCalledOnce()
    api.request.mockResolvedValueOnce({ version: 6, enabled: false, keyConfigured: false })
    await click('confirm')
    expect(calls()[1]).toMatchObject({ method: 'delete', url: '/ai/me/model', params: { version: 5 }, silent: true })
    expect(text()).toContain(translate('dfAi.revoked'))
  })

  it('filters external services under local-only, carries policy version, and never sends directory metadata', async () => {
    login('ADMIN')
    await open('POLICY')
    expect(find('key')).toBeNull()
    await field('local-only').setValue(true)
    expect(document.querySelector('input[value="alpha"]').checked).toBe(false)
    expect(document.querySelector('input[value="alpha"]').disabled).toBe(true)
    await field('maxTokens').setValue('4097')
    expect(find('save').disabled).toBe(true)
    await field('maxTokens').setValue('4096')
    api.request.mockResolvedValueOnce({ ...policy, version: 3 })
    await click('save')
    expect(urls()).toEqual(['/ai/policy', '/ai/policy', '/ai/policy'])
    expect(calls()[1].data).toEqual({ ...policy, localOnly: true, providerIds: ['beta'], maxTokens: 4096 })
  })
})

describe('Explicit approval and local-only rendering', () => {
  it('does not post stamp, editor content, role or raw page data, and uses one exact approval', async () => {
    await open('SQL', 'SqlWorkbench', sqlPage)
    expect(find('context').checked).toBe(false)
    await field('context').setValue(true)
    await prepare()
    const input = { page: 'SqlWorkbench', task: 'SQL', locale: 'zh-CN', question: 'A synthetic question', dialect: 'ANSI', includeContext: true }
    expect(last().data).toEqual(input)
    expect(urls()).toEqual(['/ai/capabilities', '/ai/preview'])
    expect(field('content').text()).toBe('EXACT MESSAGE')
    expect(text()).toContain('Sample only')
    expect(text()).toContain('Example report')
    expect(find('question')).toBeNull()
    expect(document.activeElement.tagName).toBe('H3')
    const gate = deferred()
    api.request.mockReturnValueOnce(gate.promise)
    find('send').click()
    find('send').click()
    await settle()
    expect(last().data).toEqual({ ...input, confirm: true, approvalId: 'approval-1' })
    expect(last().timeout).toBe(70000)
    expect(urls()).toEqual(['/ai/capabilities', '/ai/preview', '/ai/assist'])
    expect(calls().every(c => c.silent === true && c.signal)).toBe(true)
    gate.resolve({ ...answer, proposal })
    await settle()
    expect(field('draft').text()).toBe(proposal.sql)
    expect(text()).toContain(translate('dfAi.unknownUsage'))
    expect(apply).not.toHaveBeenCalled()
    expect(JSON.stringify([localStorage, sessionStorage])).not.toMatch(/EXACT MESSAGE|SYNTHETIC REPLY|PRIVATE STAMP/)
  })

  it('refreshes server usage without remounting the answer or inventing a count from a single reply', async () => {
    await open()
    await prepare()
    caps = { ...caps, usage: { requests: 4, tokens: 81, unknown: 2 } }
    await send()
    expect(field('answer').text()).toBe(answer.answer)
    expect(text()).toContain(translate('dfAi.budget', { ...caps.usage, limit: 10 }))
    expect(urls()).toEqual(['/ai/capabilities', '/ai/preview', '/ai/assist', '/ai/capabilities'])
  })

  it.each([true, false])('rechecks exhausted quota without losing a delivered proposal, failed=%s', async failed => {
    caps.usage.requests = 9
    await open('SQL', 'SqlWorkbench', sqlPage)
    await prepare()
    caps = { ...caps, usage: { requests: 10, tokens: 92, unknown: 1 } }
    if (failed) {
      api.request.mockRejectedValueOnce({ messageKey: 'ai.error.AI_TIMEOUT' })
      await click('send')
      expect(text()).toContain(translate('dfAi.errors.AI_BUDGET'))
      expect(find('preview')).toBeNull()
    } else {
      await send({ ...answer, proposal })
      expect(field('draft').text()).toBe(proposal.sql)
      expect(find('reviewed')).not.toBeNull()
    }
    expect(text()).toContain(translate('dfAi.budget', { ...caps.usage, limit: 10 }))
    expect(urls().filter(path => path === '/ai/preview')).toHaveLength(1)
  })

  it('retains the result but hides stale totals when quota refresh fails', async () => {
    await open()
    await prepare()
    api.request.mockResolvedValueOnce(answer).mockRejectedValueOnce(new Error('unavailable'))
    await click('send')
    expect(field('answer').text()).toBe(answer.answer)
    expect(text()).not.toContain(translate('dfAi.budget', { ...caps.usage, limit: 10 }))
    expect(urls().filter(path => path === '/ai/assist')).toHaveLength(1)
  })

  it('ignores usage arriving after a switch to policy', async () => {
    login('ADMIN')
    await open()
    await prepare()
    const gate = deferred()
    api.request.mockResolvedValueOnce(answer).mockReturnValueOnce(gate.promise)
    await click('send')
    expect(last().url).toBe('/ai/capabilities')
    const { signal } = last()
    await click('POLICY')
    expect(signal.aborted).toBe(true)
    gate.resolve({ ...caps, usage: { requests: 7, tokens: 12345, unknown: 0 } })
    await settle()
    expect(text()).not.toContain('12345')
    expect(find('POLICY').getAttribute('aria-pressed')).toBe('true')
  })

  it('treats content, sources and answers as plain text without links or markup', async () => {
    await open()
    const markup = '<b>sample</b> [example](example.invalid)'
    await prepare({ ...preview(), content: markup })
    expect(field('content').text()).toBe(markup)
    await send({ ...answer, answer: markup, usage: { known: true, inputTokens: 0, outputTokens: 2 } })
    expect(field('answer').text()).toBe(markup)
    expect(text()).toContain(translate('dfAi.tokenUsage', { inputTokens: 0, outputTokens: 2 }))
    expect(find('drawer').querySelector('a,b')).toBeNull()
  })

  it('explains locally protected responses without implying dispatch or a bill', async () => {
    await open('DIAGNOSE', 'RunMonitor', flowPage)
    await prepare({ ...preview(), restricted: true, content: 'commit unknown' })
    expect(text()).toContain(translate('dfAi.protectedHint'))
    expect(field('send').text()).toBe(translate('dfAi.localConfirm'))
    await send()
    expect(text()).not.toContain(translate('dfAi.unknownUsage'))
    expect(urls().filter(path => path === '/ai/capabilities')).toHaveLength(1)
    expect(text()).toContain(translate('dfAi.protectedHint'))
    expect(find('accept')).toBeNull()
  })

  it('removes run references for a workflow but still invalidates it if the generation changes', async () => {
    const snapshot = reactive({ ...flowPage, projectId: 9 })
    await open('WORKFLOW', 'FlowDesigner', snapshot)
    await prepare()
    expect(last().data).toEqual({ page: 'FlowDesigner', locale: 'zh-CN', task: 'WORKFLOW', question: 'A synthetic question',
      flowId, revision: 3, includeContext: false })
    snapshot.generation++
    await settle()
    expect(find('send')).toBeNull()
    expect(text()).toContain(translate('dfAi.changed'))
    expect(urls()).not.toContain('/ai/assist')
  })

  it('refuses a nonstructured model for a draft and allows plain guidance without context', async () => {
    caps.providers[0].structured = false
    caps.limits.allowContext = false
    await open('SQL', 'SqlWorkbench', sqlPage)
    expect(find('context')).toBeNull()
    expect(find('task').querySelector('option[value=SQL]').disabled).toBe(true)
    await field('question').setValue('question')
    expect(find('preview').disabled).toBe(true)
    await field('task').setValue('HELP')
    await prepare()
    expect(last().data.includeContext).toBe(false)
    expect(last().data.task).toBe('HELP')
  })

  it.each([{ approvalId: '' }, { model: 'other' }, { local: true }, { providerId: 'other' }, { content: '' },
    { facts: [{}] }, { restricted: 'true' }, { expiresAt: 'not-a-date' }, { expiresAt: '2000-01-01T00:00:00Z' }])('blocks an invalid approval %j', async patch => {
    await open()
    await prepare({ ...preview(), ...patch })
    expect(find('send')).toBeNull()
    expect(find('drawer').querySelector('[role=alert]')).not.toBeNull()
    expect(urls()).not.toContain('/ai/assist')
  })

  it.each(['AI_AUTH', 'AI_TIMEOUT', 'AI_RATE_LIMIT', 'AI_INPUT_BLOCKED', 'AI_FORBIDDEN', 'AI_PROVIDER_UNAVAILABLE', 'AI_EXPIRED'])('maps %s without raw errors, fallback calls or consent reuse', async code => {
    await open()
    await prepare()
    api.request.mockRejectedValueOnce({ response: { data: { messageKey: `ai.error.${code}`, message: 'PRIVATE ERROR' } } })
    await click('send')
    expect(text()).toContain(translate(`dfAi.errors.${code}`))
    expect(text()).not.toContain('PRIVATE ERROR')
    expect(find('send')).toBeNull()
    expect(find('preview')).not.toBeNull()
    expect(urls()).toEqual(['/ai/capabilities', '/ai/preview', '/ai/assist', '/ai/capabilities'])
    expect(last().method).toBe('get')
    expect(user.isIdentityReady).toBe(true)
  })

  it('expires approvals and clears answers after five minutes instead of retaining a transcript', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await open()
    await prepare()
    await vi.advanceTimersByTimeAsync(60001)
    expect(find('send')).toBeNull()
    expect(urls()).not.toContain('/ai/assist')
    await prepare()
    await send()
    expect(text()).toContain(answer.answer)
    await vi.advanceTimersByTimeAsync(300001)
    expect(text()).not.toContain(answer.answer)
    expect(text()).toContain(translate('dfAi.errors.AI_EXPIRED'))
  })
})

describe('Identity, draft and feedback boundaries', () => {
  it('reviews and fills only the original graph with exact literals after matching feedback', async () => {
    const snapshot = reactive({ ...flowPage })
    apply.mockImplementationOnce(async () => { snapshot.stamp = 'updated'; return true })
    await open('WORKFLOW', 'FlowDesigner', snapshot)
    await prepare()
    const graph = { type: 'WORKFLOW', changes: ['Route'], missing: ['Bind targets'],
      definition: { nodes: [{ id: 'input' }, { id: 'output' }], edges: [{ from: 'input', to: 'output' }] } }
    api.request.mockImplementationOnce(async config => {
      const payload = JSON.stringify({ ...answer, proposal: graph }).replace('"input"', '"input", "example":9223372036854775807')
      return config.transformResponse[0](payload)
    })
    await click('send')
    expect(field('draft').text()).toContain('9223372036854775807')
    expect(text()).toContain('Bind targets')
    await field('reviewed').setValue(true)
    api.request.mockResolvedValueOnce({ requestId: answer.requestId, decision: 'ACCEPT' })
    await click('accept')
    expect(apply).toHaveBeenCalledOnce()
    expect(apply.mock.calls[0][1]).toEqual('draft-1')
    expect(find('drawer')).toBeNull()
  })

  it('RC11 cannot spend a feedback ticket while the current editor is blocked', async () => {
    await draft({ ...sqlPage, canApply: false })
    expect(find('draft')).not.toBeNull()
    expect(find('accept')).toBeNull()
    expect(find('reviewed')).toBeNull()
    expect(api.request.mock.calls.some(([config]) => config.url === '/ai/feedback')).toBe(false)
    expect(apply).not.toHaveBeenCalled()
  })

  it('applies once only after explicit review and matching feedback', async () => {
    await draft()
    expect(find('accept').disabled).toBe(true)
    expect(text()).toContain('Check dialect')
    expect(text()).toContain('New query')
    await field('reviewed').setValue(true)
    const gate = deferred()
    api.request.mockReturnValueOnce(gate.promise)
    await click('accept')
    expect(last().url).toBe('/ai/feedback')
    expect(last().data).toEqual({ requestId: 'ref-1', decision: 'ACCEPT' })
    expect(apply).not.toHaveBeenCalled()
    gate.resolve({ requestId: 'ref-1', decision: 'ACCEPT' })
    await settle()
    expect(apply).toHaveBeenCalledOnce()
    expect(apply).toHaveBeenCalledWith(proposal, sqlPage.stamp)
    expect(find('drawer')).toBeNull()
  })

  it('keeps a proposal read-only without a page bridge and permits rejection', async () => {
    await open('SQL', 'SqlWorkbench')
    await prepare()
    await send({ ...answer, proposal })
    expect(find('accept')).toBeNull()
    api.request.mockResolvedValueOnce({ requestId: 'ref-1', decision: 'REJECT' })
    await click('reject')
    expect(last().data).toEqual({ requestId: 'ref-1', decision: 'REJECT' })
    expect(text()).toContain(translate('dfAi.rejected'))
    expect(apply).not.toHaveBeenCalled()
  })

  it.each([undefined, { ...proposal, sql: '' }, { ...proposal, type: 'WORKFLOW' }, { ...proposal, missing: null },
    { ...proposal, sql: 'not a query' }, { ...proposal, sql: 'SELECT 1; SELECT 2' }, { ...proposal, sql: 'SELECT 1 -- note' },
    { ...proposal, sql: 'SELECT /* note */ 1' }, { ...proposal, sql: 'SELECT' }])('blocks an incomplete or mismatched draft %j', async item => {
    await open('SQL', 'SqlWorkbench', sqlPage)
    await prepare()
    await send({ ...answer, proposal: item })
    expect(find('accept')).toBeNull()
    expect(text()).toContain(translate('dfAi.errors.AI_INVALID_OUTPUT'))
    expect(apply).not.toHaveBeenCalled()
  })

  it.each(['forbidden', 'different decision', 'different id', 'same user new session', 'new user', 'stamp', 'route', 'close', 'page unmounted'])('does not apply on %s while waiting for feedback', async scenario => {
    const snapshot = { ...sqlPage }
    await draft(snapshot)
    await field('reviewed').setValue(true)
    const gate = deferred()
    api.request.mockReturnValueOnce(gate.promise)
    await click('accept')
    const result = { requestId: 'ref-1', decision: 'ACCEPT' }
    if (scenario === 'same user new session') login()
    if (scenario === 'new user') login('DBA', 36)
    if (scenario === 'route') api.route.fullPath = '/other'
    if (scenario === 'stamp') snapshot.stamp = 'edited'
    if (scenario === 'page unmounted') unregister()
    if (scenario === 'close') await click('close')
    if (scenario === 'different decision') result.decision = 'REJECT'
    if (scenario === 'different id') result.requestId = 'ref-2'
    if (scenario === 'forbidden') gate.resolve(Promise.reject({ messageKey: 'ai.error.AI_FORBIDDEN' }))
    else gate.resolve(result)
    await settle()
    expect(apply).not.toHaveBeenCalled()
    expect(find('accept')).toBeNull()
    expect(urls()).toEqual(['/ai/capabilities', '/ai/preview', '/ai/assist', '/ai/capabilities', '/ai/feedback'])
  })

  it('drops a late answer and errors after switching to another account and reopening', async () => {
    await open()
    await prepare()
    const gate = deferred()
    api.request.mockReturnValueOnce(gate.promise)
    await click('send')
    const signal = last().signal
    login('VIEWER', 23)
    await settle()
    expect(signal.aborted).toBe(true)
    expect(find('drawer')).toBeNull()
    await open()
    gate.resolve(answer)
    await settle()
    expect(text()).toContain('tester-23')
    expect(text()).not.toContain(answer.answer)
    expect(find('question').value).toBe('')
  })

  it('invalidates the approval even if a registered snapshot changes and changes back before sending', async () => {
    const snapshot = reactive({ ...sqlPage })
    await open('SQL', 'SqlWorkbench', snapshot)
    await prepare()
    snapshot.stamp = 'second'
    snapshot.stamp = sqlPage.stamp
    await settle()
    expect(find('send')).toBeNull()
    expect(text()).toContain(translate('dfAi.changed'))
    expect(urls()).not.toContain('/ai/assist')
  })

  it('ignores a late model read after switching to the policy page', async () => {
    login('ADMIN')
    const gate = deferred()
    api.request.mockReturnValueOnce(gate.promise)
    await open('MODEL')
    const signal = last().signal
    await click('POLICY')
    expect(signal.aborted).toBe(true)
    gate.resolve(caps)
    await settle()
    expect(find('key')).toBeNull()
    expect(find('local-only')).not.toBeNull()
  })

  it('discards a late policy result after the role changes', async () => {
    login('ADMIN')
    const gate = deferred()
    api.request.mockReturnValueOnce(gate.promise)
    await open('POLICY')
    user.setUserInfo({ id: 12, username: 'tester-12', role: 'DBA' })
    gate.resolve({ ...policy, providers: caps.providers })
    await settle()
    expect(find('drawer')).toBeNull()
    expect(openAiAssistant('POLICY')).toBe(false)
    expect(urls()).toEqual(['/ai/policy'])
  })
})
