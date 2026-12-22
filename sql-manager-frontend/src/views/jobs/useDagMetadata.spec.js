import { computed, effectScope, h, isRef, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import i18n from '@/i18n'
import { getSourceColumns, getSourceSchemas, getSourceTables } from '@/api/datasource'
import { resolveEtlDataSource } from '@/api/etl'
import { useDagMetadata } from './useDagMetadata'

vi.mock('@/api/datasource', () => ({ getSourceColumns: vi.fn(), getSourceSchemas: vi.fn(), getSourceTables: vi.fn() }))
vi.mock('@/api/etl', () => ({ resolveEtlDataSource: vi.fn() }))

const column = name => ({ columnName: name, typeName: 'VarChar', nullable: false })
const resolved = (name, id) => ({ ref: name, dataSource: { id, name } })
const source = (id, dataSourceId, schema = 'Sales', table = 'Orders') => ({
  id, kind: 'JDBC_SOURCE', config: { dataSourceId, schema, table }
})
const byRef = (id, dataSourceRef) => ({ id, kind: 'JDBC_SINK', config: { dataSourceRef, schema: 'Sales', table: 'Orders' } })
function pending() {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

let scope
const originalLocale = i18n.global.locale.value
function open(nodes, selected = nodes[0]?.id, disabled = false) {
  const graph = ref({ nodes }), active = ref(selected), locked = ref(disabled)
  const meta = scope.run(() => useDagMetadata(graph, active, locked))
  return { graph, active, locked, ...meta }
}
beforeEach(() => {
  scope = effectScope()
  i18n.global.locale.value = 'zh-CN'
  vi.resetAllMocks()
  getSourceSchemas.mockResolvedValue(['Sales', 'sales'])
  getSourceTables.mockImplementation(async (_, schema) => [
    { schema, tableName: 'Orders' }, { schema: 'Other', tableName: 'Wrong' }, { schema, tableName: 'orders' }
  ])
  getSourceColumns.mockImplementation(async id => [column(`OrderID_${id}`)])
  resolveEtlDataSource.mockImplementation(async name => resolved(name, 3))
})
afterEach(() => {
  scope.stop()
  i18n.global.locale.value = originalLocale
})

describe('DAG 端点元数据', () => {
  it('does not resolve an unbound assistant draft until the user supplies a real binding', async () => {
    const name = `AI_UNBOUND_${'a'.repeat(32)}_sink_1`
    const meta = open([byRef('sink_1', name), byRef('other', 'AI_UNBOUND_customer')])
    await flushPromises()
    expect(resolveEtlDataSource.mock.calls).toEqual([['AI_UNBOUND_customer']])
    expect(getSourceSchemas).not.toHaveBeenCalled()
    expect(meta.columns.value).toEqual([])
    meta.graph.value.nodes[0].config.dataSourceRef = 'Real target'
    await flushPromises()
    expect(resolveEtlDataSource).toHaveBeenCalledWith('Real target')
    expect(meta.schemas.value).toContain('Sales')
  })
  it('回读双库同名表、多个目标，在 MAP 提供全图列；相同绑定去重且不写入定义', async () => {
    const nodes = [source('a', 1), source('b', 2), source('copy', 1), byRef('sink', 'Target'),
      byRef('sink2', 'Target'), { id: 'map', kind: 'MAP', config: {} }]
    const original = JSON.stringify(nodes)
    const meta = open(nodes, 'map')
    for (const key of ['columnsByNode', 'schemas', 'tables', 'columns', 'loading', 'error']) expect(isRef(meta[key])).toBe(true)
    expect(meta.loading.value).toBe(true)
    await flushPromises()
    expect(getSourceSchemas).not.toHaveBeenCalled()
    expect(getSourceTables).not.toHaveBeenCalled()
    expect(resolveEtlDataSource.mock.calls).toEqual([['Target']])
    expect(getSourceColumns.mock.calls.map(args => args.slice(0, 3))).toEqual([
      [1, 'Sales', 'Orders'], [2, 'Sales', 'Orders'], [3, 'Sales', 'Orders']
    ])
    const field = id => [{ name: `OrderID_${id}`, type: 'VarChar', nullable: false }]
    expect(meta.columnsByNode.value).toEqual({ a: field(1), b: field(2), copy: field(1), sink: field(3), sink2: field(3) })
    expect(meta.columns.value).toEqual([])
    expect(meta.loading.value).toBe(false)
    meta.active.value = 'sink'
    await flushPromises()
    expect(getSourceSchemas).toHaveBeenCalledWith(3, expect.objectContaining({ silent: true }))
    expect(getSourceTables).toHaveBeenCalledWith(3, 'Sales', expect.objectContaining({ silent: true }))
    expect(meta.schemas.value).toEqual(['Sales', 'sales'])
    expect(meta.tables.value).toEqual(['Orders', 'orders'])
    expect(meta.columns.value).toEqual(field(3))
    expect(JSON.stringify(meta.graph.value.nodes)).toBe(original)
    meta.graph.value = JSON.parse(JSON.stringify(meta.graph.value))
    meta.graph.value.nodes[0].config.whereCondition = 'id > 5'
    await flushPromises()
    expect(getSourceColumns).toHaveBeenCalledTimes(3)
    expect(resolveEtlDataSource).toHaveBeenCalledTimes(1)
  })

  it('空草稿、无效绑定、QUERY 及非 JDBC 不读取；选中后分级加载，不替用户选库表', async () => {
    const meta = open([source('a', null, '', ''), source('bad', -1), byRef('blank', ''),
      { ...source('file', 2), kind: 'FILE_SOURCE' }, { id: 'q', kind: 'JDBC_SOURCE', config: { dataSourceId: 1, sourceMode: 'QUERY' } }])
    await flushPromises()
    expect(meta.loading.value).toBe(false)
    for (const api of [getSourceSchemas, getSourceTables, getSourceColumns, resolveEtlDataSource]) expect(api).not.toHaveBeenCalled()
    const config = meta.graph.value.nodes[0].config
    config.dataSourceId = 5
    await flushPromises()
    expect(getSourceSchemas).toHaveBeenCalledTimes(1)
    expect(getSourceTables).not.toHaveBeenCalled()
    expect(config.schema).toBe('')
    config.schema = 'Public'
    await flushPromises()
    expect(getSourceTables).toHaveBeenCalledTimes(1)
    expect(getSourceColumns).not.toHaveBeenCalled()
    expect(config.table).toBe('')
    config.table = 'T'
    await flushPromises()
    expect(getSourceColumns).toHaveBeenCalledWith(5, 'Public', 'T', expect.objectContaining({ silent: true }))
    expect(getSourceSchemas).toHaveBeenCalledTimes(1)
    expect(getSourceTables).toHaveBeenCalledTimes(1)
  })

  it('切换节点、改表、删除节点后不串入晚到的成功或失败；保留其他节点的列', async () => {
    const oldSchemas = pending(), oldTables = pending(), oldColumns = pending()
    getSourceSchemas.mockReturnValueOnce(oldSchemas.promise)
    getSourceTables.mockReturnValueOnce(oldTables.promise)
    getSourceColumns.mockReturnValueOnce(oldColumns.promise)
    const meta = open([source('a', 1), source('b', 2)])
    await flushPromises()
    meta.active.value = 'b'
    await flushPromises()
    expect(meta.columns.value[0].name).toBe('OrderID_2')
    expect(meta.loading.value).toBe(false)
    expect(getSourceSchemas.mock.calls[0][1].signal.aborted).toBe(true)
    expect(getSourceColumns.mock.calls[0][3].signal.aborted).toBe(false)
    meta.graph.value.nodes[0].config.table = 'NewOrders'
    await flushPromises()
    expect(getSourceColumns.mock.calls[0][3].signal.aborted).toBe(true)
    oldSchemas.resolve(['Wrong'])
    oldTables.reject(new Error('stale'))
    oldColumns.resolve([column('Wrong')])
    await flushPromises()
    expect(meta.error.value).toBe('')
    expect(meta.schemas.value).toEqual(['Sales', 'sales'])
    expect(meta.columnsByNode.value.a[0].name).toBe('OrderID_1')
    meta.graph.value.nodes = [meta.graph.value.nodes[1]]
    await flushPromises()
    expect(Object.keys(meta.columnsByNode.value)).toEqual(['b'])
    expect(getSourceColumns).toHaveBeenCalledTimes(3)
  })

  it('REF→ID→REF 忽略旧解析；响应不是同一引用时拒读，刷新重新解析且不持久化物理 ID', async () => {
    const first = pending()
    resolveEtlDataSource.mockReturnValueOnce(first.promise).mockResolvedValueOnce(resolved('other', 7))
    const meta = open([byRef('a', 'Target')])
    await flushPromises()
    meta.graph.value.nodes[0].config = source('a', 2).config
    await flushPromises()
    expect(meta.columns.value[0].name).toBe('OrderID_2')
    meta.graph.value.nodes[0].config = byRef('a', 'Target').config
    await flushPromises()
    first.resolve(resolved('Target', 9))
    await flushPromises()
    expect(getSourceColumns).toHaveBeenCalledTimes(1)
    expect(meta.columns.value).toEqual([])
    expect(meta.error.value).toBeTruthy()
    meta.reload()
    await flushPromises()
    expect(meta.error.value).toBe('')
    expect(meta.columns.value[0].name).toBe('OrderID_3')
    expect(meta.graph.value.nodes[0].config).toEqual(byRef('a', 'Target').config)
    expect(resolveEtlDataSource).toHaveBeenCalledTimes(3)
  })

  it('权限收回及时清空，恢复后重读；停用与组件卸载均阻止晚到的 REF 继续发请求', async () => {
    const later = pending(), afterUnmount = pending()
    resolveEtlDataSource.mockReturnValueOnce(later.promise).mockReturnValueOnce(afterUnmount.promise)
    const meta = open([source('a', 1), byRef('b', 'Target')], 'a', true)
    meta.reload()
    await flushPromises()
    for (const api of [getSourceSchemas, getSourceTables, getSourceColumns, resolveEtlDataSource]) expect(api).not.toHaveBeenCalled()
    meta.locked.value = false
    await flushPromises()
    expect(meta.columns.value[0].name).toBe('OrderID_1')
    meta.locked.value = true
    expect(meta.columnsByNode.value).toEqual({})
    expect(meta.schemas.value).toEqual([])
    expect(meta.tables.value).toEqual([])
    expect(meta.columns.value).toEqual([])
    expect(meta.loading.value).toBe(false)
    meta.locked.value = false
    await flushPromises()
    later.resolve(resolved('Target', 8))
    await flushPromises()
    expect(getSourceColumns.mock.calls.map(([id]) => id)).toEqual([1, 1])
    scope.stop()
    afterUnmount.resolve(resolved('Target', 8))
    await flushPromises()
    expect(getSourceColumns).toHaveBeenCalledTimes(2)
  })

  it('父组件同步替换定义并锁定的中间态不发请求；组件销毁后遗留的刷新也不发请求', async () => {
    const plugin = createI18n({ legacy: false, locale: 'en-US', messages: i18n.global.messages.value })
    const failed = pending()
    getSourceColumns.mockReturnValueOnce(failed.promise)
    let meta
    const wrapper = mount({
      props: ['definition', 'disabled'],
      setup(props) {
        meta = useDagMetadata(computed(() => props.definition), ref('a'), computed(() => props.disabled))
        return () => h('span', meta.error.value)
      }
    }, { props: { definition: { nodes: [source('a', 1)] }, disabled: false }, global: { plugins: [plugin] } })
    try {
      await flushPromises()
      failed.reject({ code: 403 })
      await flushPromises()
      expect(wrapper.text()).toMatch(/permission/i)
      await wrapper.setProps({ definition: { nodes: [source('a', 2)] }, disabled: true })
      await flushPromises()
      expect(wrapper.text()).toBe('')
      expect(getSourceSchemas.mock.calls.map(([id]) => id)).toEqual([1])
      await wrapper.setProps({ disabled: false })
      await flushPromises()
      expect(meta.columns.value[0].name).toBe('OrderID_2')
    } finally {
      wrapper.unmount()
    }
    meta.reload()
    await flushPromises()
    expect(getSourceColumns.mock.calls.map(([id]) => id)).toEqual([1, 2])
  })

  it('同一物理表的 ID 与 REF 复用在途请求，刷新后忽略已取消的旧错误', async () => {
    const stale = pending()
    getSourceColumns.mockReturnValueOnce(stale.promise)
    const meta = open([source('a', 3), byRef('b', 'Target')])
    await flushPromises()
    expect(getSourceColumns).toHaveBeenCalledTimes(1)
    meta.reload()
    await flushPromises()
    expect(getSourceColumns).toHaveBeenCalledTimes(2)
    expect(getSourceColumns.mock.calls[0][3].signal.aborted).toBe(true)
    stale.reject({ code: 403 })
    await flushPromises()
    expect(meta.error.value).toBe('')
    expect(meta.columnsByNode.value.a[0].name).toBe('OrderID_3')
    expect(meta.columnsByNode.value.b[0].name).toBe('OrderID_3')
  })

  it('权限失败不显示该库的数据或原始异常；正常库不受影响，切语言和重试可用', async () => {
    getSourceSchemas.mockRejectedValueOnce({ response: { status: 403 }, message: 'private detail' })
    const meta = open([source('a', 1), source('b', 2)])
    await flushPromises()
    expect(Object.keys(meta.columnsByNode.value)).toEqual(['b'])
    expect(meta.tables.value).toEqual([])
    expect(meta.columns.value).toEqual([])
    expect(meta.error.value).toMatch(/权限/)
    i18n.global.locale.value = 'en-US'
    expect(meta.error.value).toMatch(/permission/i)
    expect(meta.error.value).not.toContain('private detail')
    meta.reload()
    await flushPromises()
    expect(meta.columns.value[0].name).toBe('OrderID_1')
    expect(meta.error.value).toBe('')
  })

  it('无效列响应只使对应表的建议失效，不影响手输时读取其他列表', async () => {
    getSourceColumns.mockResolvedValueOnce([{ columnName: 42 }])
    const meta = open([source('a', 1), source('b', 2)])
    await flushPromises()
    expect(meta.error.value).toBeTruthy()
    expect(meta.loading.value).toBe(false)
    expect(meta.tables.value).toEqual(['Orders', 'orders'])
    expect(Object.keys(meta.columnsByNode.value)).toEqual(['b'])
    meta.active.value = 'b'
    await flushPromises()
    expect(meta.error.value).toBe('')
    expect(meta.columns.value[0].name).toBe('OrderID_2')
  })
})
