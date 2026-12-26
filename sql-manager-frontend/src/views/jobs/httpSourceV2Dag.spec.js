import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { describe, expect, it } from 'vitest'
import zh from '@/i18n/locales/zh-CN'
import DagNodeConfigForm from './DagNodeConfigForm.vue'
import {
  canEditDefinition, createWorkflowDagDefinition, draftPayload, emptyDraft, emptyFileDagConfig,
  fileDagOrder, readDraft, validFileDagConfig
} from './flowDefinition'

function graph() {
  const draft = emptyDraft()
  draft.sourceKind = 'HTTP_SOURCE'
  draft.httpSource = emptyFileDagConfig('HTTP_SOURCE')
  draft.sink.dataSourceId = 1
  draft.sink.schema = 'public'
  draft.sink.table = 'orders'
  return createWorkflowDagDefinition(draft)
}

function form(initial = {}) {
  const definition = graph()
  const node = definition.nodes[0]
  Object.assign(node.config, initial)
  const wrapper = mount(DagNodeConfigForm, {
    props: {
      node,
      'onUpdate:config': config => {
        definition.nodes[0] = { ...node, config }
        return wrapper.setProps({ node: definition.nodes[0] })
      }
    },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh } })],
      stubs: { ElButton: { template: '<button><slot /></button>' } }
    }
  })
  const get = name => wrapper.get('[data-testid="dag-http-' + name + '"]')
  const config = () => definition.nodes[0].config
  return { get, config, definition }
}

describe('HTTP source V2 in workflow DAGs', () => {
  it.each([
    ['startPage', 0, 100000], ['pageSize', 1, 10000], ['maxPages', 1, 100], ['maxBytes', 1, 67108864]
  ])('checks both numeric boundaries of %s in a paginated JSON source', (key, min, max) => {
    const config = { ...emptyFileDagConfig('HTTP_SOURCE'), paginationMode: 'OFFSET' }
    for (const value of [min, max]) {
      const parsed = JSON.parse(JSON.stringify({ ...config, [key]: value }))
      expect(validFileDagConfig('HTTP_SOURCE', parsed, true)).toBe(true)
    }
    for (const value of [min - 1, max + 1, null, String(min), false, min + 0.5]) {
      expect(validFileDagConfig('HTTP_SOURCE', { ...config, [key]: value }, true)).toBe(false)
    }
  })

  it('preserves missing HTTP options and requires a response byte limit for publication', async () => {
    const { get, config, definition } = form({ paginationMode: 'OFFSET' })
    await get('max-pages').setValue('')
    expect(config()).not.toHaveProperty('maxPages')
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(true)
    await get('max-bytes').setValue('')
    expect(config()).not.toHaveProperty('maxBytes')
    expect(canEditDefinition(definition)).toBe(true)
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(false)
    await get('max-bytes').setValue('1')
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(true)
    expect(draftPayload(readDraft({ definition })).definition.nodes[0].config).toEqual(config())
  })

  it('creates, edits, serializes and reopens the POST offset DAG with an explicit zero', async () => {
    const { get, config, definition } = form()
    await get('method').setValue('POST')
    await get('request-body').setValue('{"active":true}')
    await get('records-path').setValue('$.result.rows')
    await get('pagination-mode').setValue('OFFSET')
    expect(get('page-param').attributes('placeholder')).toBe('offset')
    expect(get('size-param').attributes('placeholder')).toBe('limit')
    await get('start-page').setValue('0')
    await get('page-size').setValue('20')
    await get('auth-type').setValue('API_KEY')
    await get('auth-header').setValue('X-Client-Key')
    await get('secret-ref').setValue('secret://demo@3')
    expect(config()).toMatchObject({ method: 'POST', requestBody: '{"active":true}', startPage: 0, pageSize: 20,
      recordsPath: '$.result.rows', paginationMode: 'OFFSET', authType: 'API_KEY', authHeader: 'X-Client-Key', secretRef: 'secret://demo@3' })
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(true)
    expect(fileDagOrder(definition)).not.toBeNull()
    const payload = draftPayload(readDraft({ name: 'data', definition }))
    expect(draftPayload(readDraft(JSON.parse(JSON.stringify(payload))))).toEqual(payload)
    expect(payload.definition.nodes[0].config).toEqual(config())
  })

  it('preserves existing mixed-case HTTP enum values and updates the matching controls', () => {
    const { get, config, definition } = form({ method: 'post', requestBody: '{}', recordsPath: 'items',
      paginationMode: 'page_number', startPage: 0, authType: 'Basic', secretRef: 'secret://demo' })
    expect(canEditDefinition(definition)).toBe(true)
    expect(get('method').element.value).toBe('POST')
    expect(get('pagination-mode').element.value).toBe('PAGE_NUMBER')
    expect(get('auth-type').element.value).toBe('BASIC')
    expect(draftPayload(readDraft({ name: 'data', definition })).definition.nodes[0].config).toEqual(config())
  })

  it('keeps the original linear contract and rejects unknown options in the DAG', () => {
    const draft = emptyDraft()
    draft.sourceKind = 'HTTP_SOURCE'
    draft.httpSource = emptyFileDagConfig('HTTP_SOURCE')
    for (const protocolVersion of [1, 2]) {
      const { definition } = draftPayload(draft)
      definition.protocolVersion = protocolVersion
      expect(canEditDefinition(definition)).toBe(true)
      definition.nodes[0].config.recordsPath = 'rows'
      expect(canEditDefinition(definition)).toBe(false)
    }
    const definition = graph()
    definition.nodes[0].config.headers = { unknown: 'value' }
    expect(canEditDefinition(definition)).toBe(false)
  })

  it('changes modes atomically without stale body, pagination or authentication fields', async () => {
    const { config, get, definition } = form({ method: 'POST', requestBody: '{}', paginationMode: 'PAGE_NUMBER',
      pageSize: 25, startPage: 0, pageParam: 'p', sizeParam: 'n', authType: 'API_KEY', authHeader: 'X-Test', secretRef: 'secret://demo' })
    await get('method').setValue('GET')
    expect(config()).not.toHaveProperty('requestBody')
    await get('pagination-mode').setValue('CURSOR')
    for (const key of ['pageParam', 'sizeParam', 'startPage', 'pageSize']) expect(config()).not.toHaveProperty(key)
    await get('cursor-param').setValue('after')
    await get('next-cursor-path').setValue('meta.next')
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(false)
    await get('records-path').setValue('$')
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(false)
    await get('records-path').setValue('$.data.items')
    expect(validFileDagConfig('HTTP_SOURCE', config(), true)).toBe(true)
    await get('auth-type').setValue('OAUTH2')
    await get('oauth-token-url').setValue('https://auth.example.test/token')
    expect(config()).not.toHaveProperty('authHeader')
    expect(canEditDefinition(definition)).toBe(true)
    expect(draftPayload(readDraft({ name: 'cursor', definition })).definition.nodes[0].config).toEqual(config())
    await get('auth-type').setValue('BASIC')
    expect(config()).not.toHaveProperty('oauthTokenUrl')
    await get('auth-type').setValue('')
    expect(config()).not.toHaveProperty('secretRef')
    await get('pagination-mode').setValue('NONE')
    for (const key of ['cursorParam', 'nextCursorPath', 'paginationMode']) expect(config()).not.toHaveProperty(key)
    expect(canEditDefinition(definition)).toBe(true)
  })

  it.each([{}, { recordsPath: '' }, { recordsPath: '$' }])('only requires nested records for cursor pagination %j', extra => {
    const config = { ...emptyFileDagConfig('HTTP_SOURCE'), ...extra }
    expect(validFileDagConfig('HTTP_SOURCE', { ...config, paginationMode: 'OFFSET' }, true)).toBe(true)
    const definition = graph()
    const cursor = { ...config, paginationMode: 'cursor', nextCursorPath: 'meta.next' }
    definition.nodes[0].config = cursor
    expect(canEditDefinition(definition)).toBe(true)
    expect(draftPayload(readDraft({ name: 'legacy', definition })).definition.nodes[0].config).toEqual(cursor)
    expect(validFileDagConfig('HTTP_SOURCE', cursor, true)).toBe(false)
    expect(validFileDagConfig('HTTP_SOURCE', { ...cursor, recordsPath: 'rows' }, true)).toBe(true)
  })

  it('limits V2 to JSON array responses and supported authentication modes', async () => {
    const { get, config } = form()
    expect(get('auth-type').findAll('option').map(item => item.element.value)).not.toContain('API_KEY_QUERY')
    await get('format').setValue('CSV')
    expect(get('method').element.disabled).toBe(true)
    expect(get('pagination-mode').element.disabled).toBe(true)
    expect(get('records-path').element.disabled).toBe(true)
    expect(config()).not.toHaveProperty('method')
  })

  it.each([{ paginationMode: 'OFFSET', startPage: -1 }, { paginationMode: 'PAGE_NUMBER', pageSize: 0 },
    { paginationMode: 'OFFSET', pageParam: 'Access_Key' }, { paginationMode: 'PAGE_NUMBER', sizeParam: 'auth', pageSize: 1 },
    { paginationMode: 'CURSOR', recordsPath: 'rows', cursorParam: 'pageToken', nextCursorPath: 'next' },
    { paginationMode: 'CURSOR', recordsPath: null, nextCursorPath: 'next' },
    { paginationMode: 'CURSOR', recordsPath: 'rows', nextCursorPath: '$' },
    { authType: 'API_KEY_QUERY' }, { method: 'PUT' }, { paginationMode: 'UNKNOWN' },
    { method: 'GET', requestBody: '{}' }, { recordsPath: '$.items[0]' }, { method: 'POST', format: 'NDJSON' },
    { method: 'POST', requestBody: '{"filters":[{"access_token":"fixture"}]}' }])('rejects invalid or unsafe V2 options %j', extras => {
    expect(validFileDagConfig('HTTP_SOURCE', { ...emptyFileDagConfig('HTTP_SOURCE'), ...extras }, true)).toBe(false)
  })
})
