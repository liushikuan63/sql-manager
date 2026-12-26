import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises } from '@vue/test-utils'
import router from './index'
import { useUserStore } from '@/stores/user'
import { getUserInfo } from '@/api/auth'
import { setLocale, translate } from '@/i18n'

vi.mock('@/api/auth', () => ({ getUserInfo: vi.fn(), getWsTicket: vi.fn() }))
const job = '/jobs/f0b9850b-1101-435d-8cd2-94e7ca0bfe01'
const profile = role => ({ userId: 12, username: 'job-reader', role })

describe('P1 jobs navigation preserves identity and quick migration routes', () => {
  beforeEach(async () => {
    localStorage.clear()
    setActivePinia(createPinia())
    vi.clearAllMocks()
    setLocale('zh-CN')
    await router.replace('/login')
  })

  it('waits for real identity before opening a jobs UUID deep link', async () => {
    let resolve
    getUserInfo.mockReturnValue(new Promise(done => { resolve = done }))
    useUserStore().setToken('cached')
    const navigation = router.push(`${job}?tab=versions`)
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/login')
    resolve(profile('VIEWER'))
    await navigation
    expect(router.currentRoute.value.fullPath).toBe(`${job}?tab=versions`)
    expect(router.currentRoute.value.name).toBe('FlowDesigner')
    expect(router.currentRoute.value.meta.titleKey).toBe('routes.jobDesigner')
  })

  it('VIEWER can read jobs and an existing job, but not the new-job route', async () => {
    getUserInfo.mockResolvedValue(profile('VIEWER'))
    useUserStore().setToken('reader')
    await router.push('/jobs')
    expect(router.currentRoute.value.name).toBe('FlowList')
    await router.push(job)
    expect(router.currentRoute.value.name).toBe('FlowDesigner')
    await router.push('/jobs/new')
    expect(router.currentRoute.value.path).toBe('/dashboard')
    expect(router.resolve('/jobs/new').name).toBe('FlowCreate')
  })

  it.each(['ADMIN', 'DBA'])('%s can create jobs while all old quick migration deep links remain valid', async role => {
    getUserInfo.mockResolvedValue(profile(role))
    useUserStore().setToken('operator')
    await router.push('/jobs/new')
    expect(router.currentRoute.value.name).toBe('FlowCreate')
    expect(router.currentRoute.value.meta.titleKey).toBe('routes.jobCreate')
    for (const [path, name] of [['/project', 'ProjectList'], ['/project/create', 'ProjectWizard'], ['/project/23', 'ProjectDetail'], ['/validation', 'ValidationStandalone'], ['/validation/23', 'ValidationReport']]) {
      await router.push(path)
      expect(router.currentRoute.value.name).toBe(name)
    }
  })

  it('restricts standalone comparison but keeps report links readable', async () => {
    getUserInfo.mockResolvedValue(profile('VIEWER'))
    useUserStore().setToken('reader')
    await router.push('/validation?reportId=7')
    expect(router.currentRoute.value.fullPath).toBe('/validation?reportId=7')
    await router.push('/validation/23')
    expect(router.currentRoute.value.name).toBe('ValidationReport')
    await router.push('/validation')
    expect(router.currentRoute.value.path).toBe('/dashboard')
    await router.push('/validation?reportId=0')
    expect(router.currentRoute.value.path).toBe('/dashboard')
  })

  it('retains jobs deep links through identity failure and login redirects', async () => {
    await router.push(job)
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe(job)
    useUserStore().setToken('cached')
    getUserInfo.mockRejectedValue(new Error('offline'))
    await router.push(`${job}?tab=runs`)
    expect(router.currentRoute.value.path).toBe('/identity')
    expect(router.currentRoute.value.query.redirect).toBe(`${job}?tab=runs`)
  })

  it('uses translated titleKey metadata in both languages', async () => {
    getUserInfo.mockResolvedValue(profile('VIEWER'))
    useUserStore().setToken('reader')
    await router.push('/jobs')
    expect(document.title).toContain(translate('routes.jobs'))
    setLocale('en-US')
    await flushPromises()
    expect(document.title).toContain('Jobs')
    await router.push(job)
    expect(document.title).toContain(translate('routes.jobDesigner'))
  })

  it.each(['ADMIN', 'DBA', 'VIEWER'])('%s can open the authenticated global run monitor', async role => {
    getUserInfo.mockResolvedValue(profile(role))
    useUserStore().setToken('reader')
    await router.push('/operations')
    expect(router.currentRoute.value.name).toBe('RunMonitor')
    expect(document.title).toContain(translate('routes.operations'))
  })

  it('keeps the monitor path through an anonymous redirect', async () => {
    await router.push('/operations')
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/operations')
  })
})
