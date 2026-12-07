import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale } from '@/i18n'
import SourceList from './datasource/SourceList.vue'
import SystemConfig from './config/SystemConfig.vue'

const api = vi.hoisted(() => ({
  getSourceList: vi.fn(), createSource: vi.fn(), updateSource: vi.fn(),
  deleteSource: vi.fn(), testConnection: vi.fn(), testConnectionById: vi.fn(), copySource: vi.fn(),
  getConfigList: vi.fn(), updateConfig: vi.fn()
}))
let role
vi.mock('@/stores/user', () => ({ useUserStore: () => role }))
vi.mock('@/api/datasource', () => api)
vi.mock('@/api/config', () => api)
const mounted = []
async function render(component) {
  const wrapper = mount(component, { global: { plugins: [i18n, ElementPlus], stubs: { Search: true, Plus: true } } })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}
beforeEach(() => {
  setLocale('zh-CN')
  role = reactive({ canOperate: false, isAdmin: false })
  vi.clearAllMocks()
  api.getSourceList.mockResolvedValue({ records: [], total: 0 })
  api.getConfigList.mockResolvedValue([{ configKey: 'sample', configValue: '0', configLabel: 'Synthetic config' }])
  api.createSource.mockResolvedValue({ id: 1 })
  api.updateConfig.mockResolvedValue(null)
})
afterEach(() => { mounted.splice(0).forEach(wrapper => wrapper.unmount()) })
describe('operation permissions reflect confirmed identity', () => {
  it('a residual viewer source component cannot read sources or operate connections', async () => {
    const wrapper = await render(SourceList)
    expect(api.getSourceList).not.toHaveBeenCalled()
    expect(wrapper.findAll('button').some(button => button.text().includes('新增'))).toBe(false)
    await wrapper.vm.testConn({ id: 1 })
    expect(api.testConnectionById).not.toHaveBeenCalled()
  })
  it('a stale source dialog cannot submit after identity loses write permission', async () => {
    role.canOperate = true
    const wrapper = await render(SourceList)
    wrapper.vm.openDialog()
    await flushPromises()
    Object.assign(wrapper.vm.editForm, { name: 'synthetic', host: 'localhost', dbName: 'synthetic', username: 'synthetic', password: 'synthetic' })
    role.canOperate = false
    await wrapper.vm.handleSubmit()
    expect(api.createSource).not.toHaveBeenCalled()
    expect(api.updateSource).not.toHaveBeenCalled()
  })
  it('DBA can read system configuration but cannot save an admin-only change', async () => {
    role.canOperate = true
    const wrapper = await render(SystemConfig)
    expect(api.getConfigList).toHaveBeenCalled()
    expect(wrapper.findAll('button').some(button => button.text() === '编辑')).toBe(false)
    await wrapper.vm.handleSave()
    expect(api.updateConfig).not.toHaveBeenCalled()
  })
  it('connection testing rechecks permission after asynchronous form validation', async () => {
    role.canOperate = true
    const wrapper = await render(SourceList)
    wrapper.vm.openDialog()
    await flushPromises()
    vi.spyOn(wrapper.vm.formRef, 'validate').mockImplementation(async () => {
      role.canOperate = false
      return true
    })
    await wrapper.vm.handleTestConnection()
    expect(api.testConnection).not.toHaveBeenCalled()
  })
  it('administrator retains the configuration save action', async () => {
    role.canOperate = true
    role.isAdmin = true
    const wrapper = await render(SystemConfig)
    wrapper.vm.openEdit({ configKey: 'sample', configValue: '1', configLabel: 'Synthetic config' })
    await wrapper.vm.handleSave()
    expect(api.updateConfig).toHaveBeenCalledWith('sample', '1')
  })
})
