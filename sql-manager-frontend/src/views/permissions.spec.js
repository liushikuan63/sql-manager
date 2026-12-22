import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import i18n, { setLocale } from '@/i18n'
import SourceList from './datasource/SourceList.vue'
import SystemConfig from './config/SystemConfig.vue'
import UserManagement from './config/UserManagement.vue'

const api = vi.hoisted(() => ({
  getSourceList: vi.fn(), createSource: vi.fn(), updateSource: vi.fn(),
  deleteSource: vi.fn(), testConnection: vi.fn(), testConnectionById: vi.fn(), copySource: vi.fn(),
  getConfigList: vi.fn(), updateConfig: vi.fn(), list: vi.fn(), updateStatus: vi.fn(), create: vi.fn()
}))
let role
vi.mock('@/stores/user', () => ({ useUserStore: () => role }))
vi.mock('@/api/datasource', () => api)
vi.mock('@/api/config', () => api)
vi.mock('@/api/user', () => ({ userApi: api }))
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
  it('never combines the last database with a new URL that has no database', async () => {
    role.canOperate = true
    const wrapper = await render(SourceList)
    const vm = wrapper.vm
    vm.openDialog()
    await flushPromises()
    Object.assign(vm.editForm, { name: 'test', username: 'tester', password: 'synthetic' })
    const input = wrapper.get('.quick-parse-row input')
    await input.setValue('jdbc:mysql://first.example/orders')
    await input.trigger('keyup', { key: 'Enter' })
    expect(vm.editForm.dbName).toBe('orders')
    await input.setValue('jdbc:postgresql://second.example:5432/')
    await wrapper.get('.quick-parse-row button').trigger('click')
    expect(vm.editForm).toMatchObject({ dbType: 'POSTGRESQL', host: 'second.example', dbName: '' })
    await vm.handleTestConnection()
    await vm.handleSubmit()
    expect(api.testConnection).not.toHaveBeenCalled()
    expect(api.createSource).not.toHaveBeenCalled()
    vm.editForm.dbName = 'fresh'
    await vm.handleTestConnection()
    expect(api.testConnection).toHaveBeenCalledWith(expect.objectContaining({ dbName: 'fresh' }))
  })
  it('shows the returned real name and uses the correct next status for active and disabled users', async () => {
    role.isAdmin = true
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
    try {
      api.list.mockResolvedValue([
        { id: 11, username: 'editor', realName: '测试用户', role: 'DBA', status: 'ACTIVE', statusCode: 1 },
        { id: 12, username: 'viewer', realName: '只读用户', role: 'VIEWER', status: 'DISABLED', statusCode: 0 }
      ])
      const wrapper = await render(UserManagement)
      const rows = () => wrapper.findAll('.el-table__body tr')
      expect(rows()).toHaveLength(2)
      expect(rows()[0].text()).toContain('测试用户')
      expect(rows()[0].get('button').text()).toBe('停用')
      await rows()[0].get('button').trigger('click')
      await flushPromises()
      await rows()[1].get('button').trigger('click')
      await flushPromises()
      expect(api.updateStatus.mock.calls).toEqual([[11, 0], [12, 1]])
      role.isAdmin = false
      await wrapper.vm.toggleStatus({ id: 12, status: 'DISABLED' })
      expect(api.updateStatus).toHaveBeenCalledTimes(2)
    } finally { vi.unstubAllGlobals() }
  })
  it('does not replace a newer user list with a late response', async () => {
    role.isAdmin = true
    let finish
    api.list.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce([{ id: 7, username: 'latest', role: 'DBA', status: 'ACTIVE' }])
    const wrapper = await render(UserManagement)
    await wrapper.vm.loadUsers()
    expect(wrapper.text()).toContain('latest')
    finish([{ id: 8, username: 'obsolete', role: 'DBA', status: 'ACTIVE' }])
    await flushPromises()
    expect(wrapper.text()).toContain('latest')
    expect(wrapper.text()).not.toContain('obsolete')
  })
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
  it.each([false, true])('tests the same named source that would be saved (editing: %s)', async editing => {
    role.canOperate = true
    const wrapper = await render(SourceList)
    const source = { name: 'Orders QA', dbType: 'MYSQL', port: 3306, host: 'localhost', dbName: 'orders', username: 'tester' }
    wrapper.vm.openDialog(editing ? { id: 9, ...source } : undefined)
    await flushPromises()
    Object.assign(wrapper.vm.editForm, source, { password: editing ? '' : 'synthetic' })
    await wrapper.vm.handleTestConnection()
    expect(api.testConnection).toHaveBeenCalledTimes(1)
    expect(api.createSource).not.toHaveBeenCalled()
    expect(api.updateSource).not.toHaveBeenCalled()
    expect(api.testConnectionById).not.toHaveBeenCalled()
    const tested = api.testConnection.mock.calls[0][0]
    expect(tested.id).toBe(editing ? 9 : undefined)
    await wrapper.vm.handleSubmit()
    const save = editing ? api.updateSource : api.createSource
    expect(save).toHaveBeenCalledTimes(1)
    expect(tested.name).toBe(source.name)
    expect(tested.name).toBe(save.mock.calls[0][editing ? 1 : 0].name)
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
