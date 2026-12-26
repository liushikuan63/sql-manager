import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import { CircleCheckFilled, CircleCloseFilled, FolderOpened, Right, VideoPlay } from '@element-plus/icons-vue'
import i18n from '@/i18n'
import { getProjectList } from '@/api/project'
import { getSourceDetail, getSourceList } from '@/api/datasource'
import { getEtlRuntimeMetrics } from '@/api/etl'
import { subscribeRealtime } from '@/utils/realtime'
import { useUserStore } from '@/stores/user'
import Dashboard from './Dashboard.vue'

const push = vi.hoisted(() => vi.fn())
vi.mock('vue-router', () => ({ useRouter: () => ({ push }) }))
vi.mock('@/api/project', () => ({ getProjectList: vi.fn() }))
vi.mock('@/api/datasource', () => ({ getSourceList: vi.fn(), getSourceDetail: vi.fn() }))
vi.mock('@/api/etl', () => ({ getEtlRuntimeMetrics: vi.fn() }))
vi.mock('@/utils/realtime', () => ({ subscribeRealtime: vi.fn() }))

function page(id, running = 0) {
  return {
    total: id,
    records: [{ id, name: `project-${id}`, srcSourceId: 11, destSourceId: 12,
      taskFailed: 1, taskRunning: running, taskTotal: running + 1 }]
  }
}

function pending() {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

let wrapper
let emit
const unsubscribe = vi.fn()

async function mountDashboard(role = 'DBA') {
  const pinia = createPinia()
  const user = useUserStore(pinia)
  user.setToken('dashboard-test')
  user.setUserInfo({ id: 1, username: 'test', role })
  wrapper = mount(Dashboard, {
    global: {
      plugins: [pinia, i18n, ElementPlus],
      components: { CircleCheckFilled, CircleCloseFilled, FolderOpened, Right, VideoPlay }
    }
  })
  await flushPromises()
}

function expectRounds(n) {
  expect([getProjectList, getSourceList, getEtlRuntimeMetrics].map(api => api.mock.calls.length)).toEqual([n, n, n])
}

describe('Dashboard refresh coordination', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.resetAllMocks()
    getProjectList.mockResolvedValue(page(1))
    getSourceList.mockResolvedValue({ records: [] })
    getEtlRuntimeMetrics.mockResolvedValue({ data: { schemaVersion: 1 } })
    subscribeRealtime.mockImplementation(listener => {
      emit = listener
      return unsubscribe
    })
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    localStorage.clear()
    vi.useRealTimers()
  })

  it('loads one group on mount, coalesces pending events with the next poll and adapts the interval', async () => {
    await mountDashboard()
    expectRounds(1)
    expect(getProjectList).toHaveBeenCalledWith({ page: 1, size: 500 }, { silent: true })
    expect(wrapper.get('.stat-value').text()).toBe('1')
    getProjectList.mockResolvedValue(page(2, 1))
    await vi.advanceTimersByTimeAsync(29500)
    expectRounds(1)
    emit({ type: 'TASK_STATUS' })
    emit({ type: 'TASK_STATUS' })
    await vi.advanceTimersByTimeAsync(1000)
    expectRounds(2)
    expect(wrapper.get('.stat-value').text()).toBe('2')
    await vi.advanceTimersByTimeAsync(4500)
    expectRounds(3)
  })

  it('opens migration projects for every metric, including keyboard activation', async () => {
    await mountDashboard()
    const cards = wrapper.findAll('.stat-card')
    expect(cards).toHaveLength(4)
    for (const card of cards) {
      await card.trigger('click')
      await card.trigger('keydown', { key: 'Enter' })
    }
    expect(push.mock.calls).toEqual(Array(8).fill(['/project']))
  })

  it('keeps server creation order, counts all affected projects and shows zero progress', async () => {
    const records = Array.from({ length: 9 }, (_, index) => ({
      ...page(index + 1).records[0], taskFailed: index ? 1 : 0, taskQueued: index ? 0 : 1, taskCompleted: 0
    }))
    getProjectList.mockResolvedValue({ records, total: 12 })
    await mountDashboard()
    const recent = wrapper.get('.recent-card').text()
    expect(wrapper.findAll('.project-info button').map(button => button.text())).toEqual(records.slice(0, 6).map(record => record.name))
    expect(wrapper.get('.recent-header').text()).toContain(i18n.global.t('dashboard.viewAll'))
    await wrapper.get('.recent-header button').trigger('click')
    expect(push).toHaveBeenCalledWith('/project')
    expect(recent).toContain('0/1')
    expect(wrapper.get('.attention-total').text()).toBe('8')
    expect(wrapper.findAll('.attention-item')).toHaveLength(5)
    expect(wrapper.text()).toContain(i18n.global.t('dashboard.truncated', { limit: 9 }))
  })

  it('distinguishes missing data from an empty viewer snapshot and real zero worker counts', async () => {
    getProjectList.mockRejectedValueOnce(new Error('offline')).mockResolvedValue({ records: [], total: 0 })
    getEtlRuntimeMetrics.mockResolvedValueOnce({ runtimeReady: true }).mockResolvedValue({
      runtimeReady: true, worker: { workerActiveThreads: 0, workerMaxConcurrency: 8, workerQueuedTasks: 0, workerQueueCapacity: 16 }
    })
    await mountDashboard('VIEWER')
    expect(wrapper.get('.stat-value').text()).toBe('—')
    expect(wrapper.find('.completion-ring').exists()).toBe(false)
    expect(wrapper.find('.el-empty').exists()).toBe(false)
    expect(wrapper.get('.runtime-health-card').text()).not.toMatch(/v-|0\/-/)
    await wrapper.get('.dash-actions button').trigger('click')
    await flushPromises()
    expect(wrapper.get('.stat-value').text()).toBe('0')
    expect(wrapper.get('.el-empty').text()).toContain(i18n.global.t('project.empty'))
    expect(wrapper.get('.runtime-health-card').text()).toContain('0/8 (0/16)')
  })

  it('only resolves off-page sources used by the visible projects', async () => {
    getSourceList.mockResolvedValue({ records: [{ id: 11, name: 'first' }], total: 101 })
    getSourceDetail.mockResolvedValue({ id: 12, name: 'outside-page', dbType: 'MYSQL' })
    await mountDashboard()
    expect(getSourceDetail).toHaveBeenCalledWith(12, { silent: true })
    expect(wrapper.get('.recent-card').text()).toContain('outside-page')
    await vi.advanceTimersByTimeAsync(30000)
    expect(getSourceDetail).toHaveBeenCalledTimes(1)
    expect(getSourceList).toHaveBeenCalledTimes(2)
    expect(wrapper.get('.recent-card').text()).toContain('outside-page')
  })

  it('keeps fresh runtime data when the project refresh alone fails', async () => {
    await mountDashboard()
    getProjectList.mockRejectedValueOnce(new Error('project unavailable'))
    getEtlRuntimeMetrics.mockResolvedValue({ runtimeReady: true, schemaVersion: 12 })
    await wrapper.get('.dash-actions button').trigger('click')
    await flushPromises()
    expect(wrapper.get('.stat-value').text()).toBe('1')
    expect(wrapper.get('.runtime-health-card').text()).toContain('v12')
    expect(wrapper.get('[data-testid="project-refresh-error"]').text()).toContain(i18n.global.t('dashboard.refreshFailed'))
    await wrapper.get('.dash-actions button').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="project-refresh-error"]').exists()).toBe(false)
  })

  it('discards stale engine readiness during a metrics outage and recovers', async () => {
    getEtlRuntimeMetrics.mockResolvedValueOnce({ runtimeReady: true, schemaVersion: 9 })
      .mockRejectedValueOnce(new Error('not available')).mockResolvedValueOnce({ runtimeReady: false, schemaVersion: 10 })
    await mountDashboard()
    const status = () => wrapper.get('[data-testid="etl-runtime-metrics"]').text()
    expect(status()).toContain('v9')
    await wrapper.get('.dash-actions button').trigger('click')
    await flushPromises()
    expect(status()).not.toContain('v9')
    expect(status()).toContain(i18n.global.t('jobs.runtime.unavailable'))
    await wrapper.get('.dash-actions button').trigger('click')
    await flushPromises()
    expect(status()).toContain('v10')
    expect(status()).toContain(i18n.global.t('jobs.runtime.notReady'))
  })

  it('keeps the latest realtime result when a manual refresh finishes last', async () => {
    await mountDashboard()
    const old = pending()
    getProjectList.mockReturnValueOnce(old.promise).mockResolvedValue(page(3, 2))
    getSourceList.mockResolvedValueOnce({ records: [{ id: 11, name: 'outdated' }] })
      .mockResolvedValue({ records: [{ id: 11, name: 'latest' }] })
    getEtlRuntimeMetrics.mockResolvedValueOnce({ schemaVersion: 2 }).mockResolvedValue({ schemaVersion: 3 })
    await wrapper.get('.dash-actions button').trigger('click')
    emit({ type: 'TASK_STATUS' })
    emit({ type: 'TASK_STATUS' })
    await vi.advanceTimersByTimeAsync(1000)
    expect(wrapper.get('.stat-value').text()).toBe('3')
    old.resolve(page(2))
    await flushPromises()
    expect(wrapper.get('.stat-value').text()).toBe('3')
    expect(wrapper.get('.attention-item').text()).toContain('project-3')
    expect(wrapper.get('.runtime-health-card').text()).toContain('v3')
    expect(wrapper.get('.recent-card').text()).toContain('latest')
    expectRounds(3)
  })

  it('ignores a stale completion while the new group loads and skips the overlapping poll', async () => {
    await mountDashboard()
    const old = pending()
    const latest = pending()
    getProjectList.mockReturnValueOnce(old.promise).mockReturnValueOnce(latest.promise)
    await vi.advanceTimersByTimeAsync(28000)
    await wrapper.get('.dash-actions button').trigger('click')
    emit({ type: 'TASK_STATUS' })
    await vi.advanceTimersByTimeAsync(1000)
    old.resolve(page(2))
    await flushPromises()
    expect(wrapper.get('.dash-actions button').classes()).toContain('is-loading')
    expect(wrapper.get('.stat-value').text()).toBe('1')
    await vi.advanceTimersByTimeAsync(1000)
    expectRounds(3)
    latest.resolve(page(3))
    await flushPromises()
    expect(wrapper.get('.dash-actions button').classes()).not.toContain('is-loading')
    expect(wrapper.get('.stat-value').text()).toBe('3')
  })

  it('applies fresh stats during eight events 1.2s apart despite 2s requests, then drains the last event', async () => {
    await mountDashboard()
    let snapshot = 1
    let inFlight = 0
    let peak = 0
    getProjectList.mockImplementation(() => {
      const result = page(snapshot)
      peak = Math.max(peak, ++inFlight)
      return new Promise(resolve => setTimeout(() => {
        inFlight--
        resolve(result)
      }, 2000))
    })

    for (let i = 0; i < 8; i++) {
      if (i) await vi.advanceTimersByTimeAsync(1200)
      snapshot++
      emit({ type: 'TASK_STATUS' })
    }
    // The eighth event has just arrived: progress must not require a quiet period.
    expect(wrapper.get('.stat-value').text()).toBe('6')
    await vi.advanceTimersByTimeAsync(4000)
    expect(wrapper.get('.stat-value').text()).toBe('9')
    expect(peak).toBe(1)
    expectRounds(6)
    expect(wrapper.get('.dash-actions button').classes()).not.toContain('is-loading')
  })

  it('discards a queued realtime refresh on unmount even when a slow request resolves later', async () => {
    await mountDashboard()
    const slow = pending()
    getProjectList.mockReturnValueOnce(slow.promise)
    emit({ type: 'TASK_STATUS' })
    await vi.advanceTimersByTimeAsync(1200)
    emit({ type: 'TASK_STATUS' })
    await vi.advanceTimersByTimeAsync(1200)
    expectRounds(2)
    wrapper.unmount()
    wrapper = null
    slow.resolve(page(2))
    await vi.advanceTimersByTimeAsync(31000)
    expect(unsubscribe).toHaveBeenCalledTimes(1)
    expectRounds(2)
  })

  it('omits data sources for viewers and cancels timers and the subscription on leave', async () => {
    await mountDashboard('VIEWER')
    expect(wrapper.get('.recent-card').text()).not.toContain(i18n.global.t('dashboard.sourceToTarget'))
    expect(getSourceList).not.toHaveBeenCalled()
    expect(getProjectList).toHaveBeenCalledTimes(1)
    emit({ type: 'TASK_STATUS' })
    wrapper.unmount()
    wrapper = null
    await vi.advanceTimersByTimeAsync(31000)
    expect(unsubscribe).toHaveBeenCalledTimes(1)
    expect(getProjectList).toHaveBeenCalledTimes(1)
    await mountDashboard('VIEWER')
    expect(getProjectList).toHaveBeenCalledTimes(2)
    expect(getSourceList).not.toHaveBeenCalled()
  })
})
