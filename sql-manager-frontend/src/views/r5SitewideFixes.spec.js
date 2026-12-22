import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import ElementPlus from 'element-plus'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const mocks = vi.hoisted(() => ({
  projectList: vi.fn(),
  assetList: vi.fn(),
  assetVersions: vi.fn(),
  detail: vi.fn(), saveDraft: vi.fn(),
  secretList: vi.fn(),
  secretVersions: vi.fn(),
  directionSummary: vi.fn(),
  typeMappingList: vi.fn(),
  trends: vi.fn(),
  dag: vi.fn(),
  prom: vi.fn(),
  caps: vi.fn()
}))

vi.mock('@/api/project', () => ({ getProjectList: mocks.projectList }))
vi.mock('@/api/etlAsset', () => ({
  etlAssetApi: { list: mocks.assetList, versions: mocks.assetVersions, detail: mocks.detail, saveDraft: mocks.saveDraft }
}))
vi.mock('@/api/secret', () => ({
  secretApi: { list: mocks.secretList, versions: mocks.secretVersions }
}))
vi.mock('@/api/typeMapping', () => ({
  getTypeMappingDirectionSummary: mocks.directionSummary,
  getTypeMappingList: mocks.typeMappingList,
  createTypeMapping: vi.fn(),
  updateTypeMapping: vi.fn(),
  deleteTypeMapping: vi.fn()
}))
vi.mock('@/api/observability', () => ({
  observabilityApi: {
    getDashboardTrends: mocks.trends,
    getScheduleDag: mocks.dag,
    getPrometheusMetrics: mocks.prom,
    issueStreamTicket: vi.fn(),
    getRunLogsStreamUrl: (id) => `/sql-manager/api/observability/runs/${id}/logs/stream`
  }
}))
vi.mock('@/api/ecosystem', () => ({ ecosystemApi: { getCapabilities: mocks.caps } }))
const userState = vi.hoisted(() => ({
  canOperate: true,
  isAdmin: true,
  userRole: 'ADMIN',
  userInfo: { username: 'admin' }
}))
vi.mock('@/stores/user', () => ({
  useUserStore: () => userState
}))
vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() })
}))

import AssetList from '@/views/assets/AssetList.vue'
import SecretList from '@/views/secrets/SecretList.vue'
import TypeMapping from '@/views/typemapping/TypeMapping.vue'
import ScheduleDagView from '@/views/observability/ScheduleDagView.vue'

function makeI18n() {
  return createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh, 'en-US': en } })
}

let wrapper

beforeEach(() => {
  userState.canOperate = true
  userState.isAdmin = true
  userState.userRole = 'ADMIN'
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
  mocks.projectList.mockResolvedValue({ records: [{ id: 1, name: 'Demo' }], total: 1 })
  mocks.assetList.mockResolvedValue([
    { assetId: 'a1', name: 'orders_schema', kind: 'SCHEMA', lifecycleState: 'PUBLISHED', currentVersionNo: 2, revision: 1 }
  ])
  mocks.secretList.mockResolvedValue([
    { secretId: 'sec-001', name: 'webhook_prod', scopeType: 'GLOBAL', lifecycleState: 'ACTIVE', activeVersionNo: 3, revision: 2 }
  ])
  mocks.directionSummary.mockResolvedValue([
    { srcDbType: 'MYSQL', destDbType: 'POSTGRESQL', ruleCount: 12 },
    { srcDbType: 'ORACLE', destDbType: 'MYSQL', ruleCount: 8 }
  ])
  mocks.typeMappingList.mockResolvedValue({ records: [], total: 0 })
  mocks.trends.mockResolvedValue({ totalRuns: 0, succeededRuns: 0, failedRuns: 0, successRate: 100, alertDeliveries: 0 })
  mocks.dag.mockResolvedValue({ nodes: [], edges: [] })
  mocks.prom.mockResolvedValue('')
  mocks.caps.mockResolvedValue(null)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
  vi.clearAllMocks()
})

describe('R5-B4 sitewide UI & data unwrapping fixes', () => {
  it('does not open a writable draft after a failed detail read', async () => {
    mocks.detail.mockRejectedValueOnce(new Error('unavailable'))
    wrapper = mount(AssetList, { global: { plugins: [makeI18n(), ElementPlus] } })
    await flushPromises()
    await wrapper.get('[data-testid="asset-edit-draft-btn"]').trigger('click')
    await flushPromises()
    expect(mocks.detail).toHaveBeenCalledWith('a1')
    expect(wrapper.vm.draftVisible).toBe(false)
    expect(mocks.saveDraft).not.toHaveBeenCalled()
  })

  it('accepts only the latest asset metadata and requires an explicit new definition', async () => {
    const items = ['a1', 'a2'].map(assetId => ({ assetId, name: assetId, revision: 2, lifecycleState: 'DRAFT', kind: 'SCHEMA' }))
    mocks.assetList.mockResolvedValue(items)
    let finish
    mocks.detail.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ ...items[1], revision: 3, versions: [] })
    wrapper = mount(AssetList, { global: { plugins: [makeI18n(), ElementPlus] } })
    await flushPromises()
    const edit = wrapper.findAll('[data-testid="asset-edit-draft-btn"]')
    await edit[0].trigger('click')
    await edit[1].trigger('click')
    await flushPromises()
    finish({ ...items[0], revision: 9, versions: [] })
    await flushPromises()
    expect(wrapper.vm.draftForm).toMatchObject({ assetId: 'a2', expectedRevision: 3, definitionJson: '' })
    const save = wrapper.get('[data-testid="save-asset-draft-btn"]')
    expect(save.element.disabled).toBe(true)
    await wrapper.vm.submitDraft()
    expect(mocks.saveDraft).not.toHaveBeenCalled()
    await wrapper.get('.el-dialog textarea').setValue('{"v":3}')
    await save.trigger('click')
    await flushPromises()
    expect(mocks.saveDraft).toHaveBeenCalledWith('a2', { definitionJson: '{"v":3}', expectedRevision: 3 })
  })

  it('renders unwrapped AssetList rows with localized kind and status tags', async () => {
    wrapper = mount(AssetList, { global: { plugins: [makeI18n(), ElementPlus] } })
    await flushPromises()
    const text = wrapper.text()
    expect(text).toContain('orders_schema')
    expect(text).toContain(zh.assets.kinds.SCHEMA)
    expect(text).toContain(zh.assets.statuses.PUBLISHED)
  })

  it('renders unwrapped SecretList rows with secret reference URI and copy button', async () => {
    wrapper = mount(SecretList, { global: { plugins: [makeI18n(), ElementPlus] } })
    await flushPromises()
    const text = wrapper.text()
    expect(text).toContain('webhook_prod')
    const expectedRef = ['secret://', 'sec-001', '@', 3].join('')
    expect(text).toContain(expectedRef)
    expect(wrapper.find('[data-testid="copy-secret-ref"]').exists()).toBe(true)
  })

  it('aggregates TypeMapping directions by default and expands full matrix on toggle', async () => {
    wrapper = mount(TypeMapping, { global: { plugins: [makeI18n(), ElementPlus], stubs: { Plus: true, Search: true } } })
    await flushPromises()
    expect(wrapper.findAll('.direction-cell').length).toBe(2)
    await wrapper.get('[data-testid="toggle-all-directions"]').trigger('click')
    expect(wrapper.findAll('.direction-cell').length).toBeGreaterThan(20)
  })

  it('hides GLOBAL asset write actions for non-admin DBA and hides secret write controls for VIEWER', async () => {
    userState.canOperate = true
    userState.isAdmin = false
    userState.userRole = 'DBA'
    wrapper = mount(AssetList, { global: { plugins: [makeI18n(), ElementPlus], stubs: { Plus: true } } })
    await flushPromises()
    expect(wrapper.find('[data-testid="asset-create-btn"]').exists()).toBe(false)
    wrapper.unmount()

    userState.canOperate = false
    userState.isAdmin = false
    userState.userRole = 'VIEWER'
    wrapper = mount(SecretList, { global: { plugins: [makeI18n(), ElementPlus], stubs: { Plus: true } } })
    await flushPromises()
    const secretButtons = wrapper.findAll('button').map((btn) => btn.text())
    expect(secretButtons.some((label) => label.includes(zh.secrets.rotate))).toBe(false)
    expect(secretButtons.some((label) => label.includes(zh.secrets.create))).toBe(false)
  })

  it('shows dash instead of misleading 100% success rate when totalRuns is 0', async () => {
    wrapper = mount(ScheduleDagView, { global: { plugins: [makeI18n(), ElementPlus], stubs: { VueFlow: true } } })
    await flushPromises()
    const kpiValues = wrapper.findAll('.kpi-val').map(node => node.text())
    expect(kpiValues[1]).toBe('—')
  })
})
