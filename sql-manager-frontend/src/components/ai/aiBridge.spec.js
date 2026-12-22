import { describe, expect, it } from 'vitest'
import router from '@/router'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'
import { aiTasks, captureAiPage, registerAiPage, sameAiPage } from './aiBridge'

const routes = router.getRoutes().filter(route => route.name && !route.meta.public && route.name !== 'NotFound')
const admin = ['JdbcDriverManagement', 'UserManagement', 'SecretList', 'AuditLog', 'Observability']
const operator = ['DataSource', 'ProjectWizard', 'FlowCreate']
const diagnose = ['RunMonitor', 'FlowDesigner', 'AlertCenter', 'Observability', 'ScheduleList']
const schema = ['SchemaGovernance', 'TypeMapping']

describe('Task directory against the application router', () => {
  it('has a distinct question on each authenticated page, in both languages', () => {
    expect(routes).toHaveLength(23)
    for (const locale of [zh, en]) {
      const examples = locale.dfAi.pages
      expect(Object.keys(examples).sort()).toEqual(routes.map(r => r.name).sort())
      expect(new Set(Object.values(examples)).size).toBe(23)
      expect(Object.values(examples).every(value => value.trim().length > 10)).toBe(true)
    }
  })
  it.each(routes.map(route => [route.name, route]))('offers only allowed tasks on %s', (page, route) => {
    for (const role of ['ADMIN', 'DBA', 'VIEWER']) {
      const allowed = (!admin.includes(page) || role === 'ADMIN') && (!operator.includes(page) || role !== 'VIEWER')
      const tasks = ['HELP']
      if (page === 'SqlWorkbench') tasks.push('SQL')
      if (schema.includes(page)) tasks.push('SCHEMA')
      if (diagnose.includes(page)) tasks.push('DIAGNOSE')
      if (['FlowCreate', 'FlowDesigner'].includes(page) && role !== 'VIEWER') tasks.push('WORKFLOW')
      expect(aiTasks(route, role).sort()).toEqual(allowed ? tasks.sort() : [])
    }
    expect(aiTasks(route, '')).toEqual([])
    expect(aiTasks({ ...route, meta: { public: true } }, 'ADMIN')).toEqual([])
  })
  it('keeps roles in route metadata authoritative and never falls through on unregistered pages', () => {
    expect(aiTasks({ name: 'Dashboard', meta: { roles: ['ADMIN'] } }, 'DBA')).toEqual([])
    for (const name of ['Login', 'IdentityRecovery', 'NotFound', 'unknown', 'constructor', undefined]) {
      expect(aiTasks({ name }, 'ADMIN')).toEqual([])
    }
  })
})

describe('Page-local proposal target', () => {
  it('captures only a valid project ID from an unregistered project detail page', () => {
    const page = { name: 'ProjectDetail', params: { id: '19', other: 'not for model' } }
    const captured = captureAiPage(page)
    expect(captured.refs).toEqual({ projectId: 19 })
    page.params.id = '20'
    expect(sameAiPage(captured, page)).toBe(false)
    page.params.id = '9007199254740993'
    expect(captureAiPage(page)).toBeNull()
  })
  it('never removes a newer registration and rejects old registrations with identical stamps', () => {
    const page = { name: 'SqlWorkbench' }
    const provider = { snapshot: () => ({ stamp: 'same', dialect: 'ANSI', raw: 'never include' }) }
    const removeFirst = registerAiPage(provider)
    const captured = captureAiPage(page)
    expect(captured.refs).toEqual({ dialect: 'ANSI' })
    const removeNext = registerAiPage(provider)
    try {
      const next = captureAiPage(page)
      removeFirst()
      expect(sameAiPage(next, page)).toBe(true)
      expect(sameAiPage(captured, page)).toBe(false)
    } finally { removeNext() }
    expect(captureAiPage(page).handle).toBeNull()
  })
  it.each([{ stamp: '' }, { generation: -1 }, { revision: 0 }, { generation: '20' }, { flowId: {} }, { runId: 1 }, { dialect: [] }])('fails closed for malformed reference %j', invalid => {
    const remove = registerAiPage({ snapshot: () => ({ stamp: 'open', ...invalid }) })
    try { expect(captureAiPage({ name: 'FlowDesigner' })).toBeNull() } finally { remove() }
  })
})
