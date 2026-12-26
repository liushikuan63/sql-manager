import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import ElementPlus, { ElSelect } from 'element-plus'
import ScheduleDagView from './ScheduleDagView.vue'
import zh from '@/i18n/locales/zh-CN'

const api = vi.hoisted(() => ({ request: vi.fn(), getSchedules: vi.fn(), getScheduleDependencies: vi.fn(), user: null }))
vi.mock('@/utils/request', () => ({ default: api.request }))
vi.mock('@/api/schedule', () => ({ getSchedules: api.getSchedules, getScheduleDependencies: api.getScheduleDependencies }))
vi.mock('@/api/observability', () => ({
  observabilityApi: {
    getDashboardTrends: async () => ({}), getScheduleDag: async () => ({ nodes: [{ id: 'up', label: 'First', position: { x: 0, y: 0 } }] }),
    getPrometheusMetrics: async () => '', getTimeseriesTrends: async () => ({})
  }
}))
vi.mock('@/api/ecosystem', () => ({ ecosystemApi: { getCapabilities: async () => null } }))
vi.mock('@/stores/user', () => ({ useUserStore: () => api.user }))
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }))

const up = { id: '30000000-0000-0000-0000-000000000001', name: 'First' }
const down = { id: '30000000-0000-0000-0000-000000000002', name: 'Second' }
const other = '30000000-0000-0000-0000-000000000003'
const snapshot = {
  scheduleId: down.id, enabled: true, upstream: [other, up.id], dependencyVersion: 'A'.repeat(43),
  impact: { ordinary: 12, paused: 3, frozen: 4, releaseLimit: 20 }
}
let wrapper
beforeEach(() => {
  api.user = reactive({ canOperate: true, sessionRevision: 1 })
  api.getSchedules.mockReset().mockResolvedValue({ records: [up, down] })
  api.getScheduleDependencies.mockReset().mockResolvedValue(snapshot)
  api.request.mockReset()
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
})
async function render(showDag = true) {
  const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh } })
  wrapper = mount(ScheduleDagView, { attachTo: document.body, global: { plugins: [i18n, ElementPlus], stubs: { VueFlow: true } } })
  await flushPromises()
  if (!showDag) return
  await wrapper.get('#tab-dag').trigger('click')
  await flushPromises()
}
async function removeEdge() {
  await vi.waitFor(() => expect(wrapper.get('[data-testid="dag-remove-edge-btn"]').element.disabled).toBe(false))
  const [from, to] = wrapper.findAllComponents(ElSelect)
  from.vm.$emit('update:modelValue', up.id)
  to.vm.$emit('update:modelValue', down.id)
  await wrapper.get('[data-testid="dag-remove-edge-btn"]').trigger('click')
  await flushPromises()
}
afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
  document.body.innerHTML = ''
})

describe('schedule DAG dependency decisions', () => {
  it('mounts the graph only after its tab has a visible viewport', async () => {
    await render(false)
    expect(wrapper.find('.dag-container').exists()).toBe(false)
    await wrapper.get('#tab-dag').trigger('click')
    await flushPromises()
    const flow = wrapper.get('.dag-container').getComponent({ name: 'VueFlow' })
    expect(flow.props('fitViewOnInit')).toBe(true)
    // Three jobs, 230px apart, inside the 249px mobile canvas.
    expect(flow.props('minZoom')).toBeLessThanOrEqual(249 / (2 * 230 + 180))
  })

  it('previews a partial edge removal and sends only the approved version while preserving other upstreams', async () => {
    await render()
    await removeEdge()
    expect(api.getScheduleDependencies).toHaveBeenCalledWith(down.id)
    expect(api.request).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="deps-impact"]').text()).toContain('12')
    expect(wrapper.get('input[value="PAUSE"]').element.checked).toBe(true)
    api.request.mockResolvedValueOnce({
      ...snapshot, upstream: [other], decision: { action: 'PAUSE', affected: 12, paused: 12, frozen: 4, released: 0, cancelled: 0 }
    })
    await wrapper.get('[data-testid="save-deps-btn"]').trigger('click')
    await flushPromises()
    expect(api.request).toHaveBeenCalledWith({
      url: `/etl/schedules/${down.id}/dependencies`, method: 'put', silent: true,
      data: { upstreamScheduleIds: [other], existingSlotAction: 'PAUSE', expectedVersion: snapshot.dependencyVersion }
    })
    expect(wrapper.get('[data-testid="deps-result"]').text()).toContain('12')
    expect(api.getSchedules).toHaveBeenCalledTimes(2)
  })

  it('blocks a stale edge and never infers success from a missing decision', async () => {
    api.getScheduleDependencies.mockResolvedValueOnce({ ...snapshot, upstream: [other] })
    await render()
    await removeEdge()
    expect(wrapper.get('[role="alert"]').text()).toContain(zh.dfSchedule.edgeChanged)
    expect(wrapper.get('[data-testid="save-deps-btn"]').element.disabled).toBe(true)
    await wrapper.get('[data-testid="reload-deps-btn"]').trigger('click')
    await flushPromises()
    api.request.mockResolvedValueOnce({ ...snapshot, upstream: [other] })
    await wrapper.get('[data-testid="save-deps-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain(zh.dfSchedule.unknown)
    expect(wrapper.get('[data-testid="save-deps-btn"]').element.disabled).toBe(true)
    expect(wrapper.find('[data-testid="deps-result"]').exists()).toBe(false)
  })

  it('hides all edge decisions for viewers', async () => {
    api.user.canOperate = false
    await render()
    expect(wrapper.find('[data-testid="dag-edge-toolbar"]').exists()).toBe(false)
    expect(api.getScheduleDependencies).not.toHaveBeenCalled()
  })
})
