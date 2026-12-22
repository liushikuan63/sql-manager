import { computed, getCurrentInstance, onScopeDispose, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getSourceColumns, getSourceSchemas, getSourceTables } from '@/api/datasource'
import { resolveEtlDataSource } from '@/api/etl'
import { translate } from '@/i18n'
import { errorStatus, unboundAiRef, validDataSourceRefText } from './flowDefinition'

const validId = id => Number.isSafeInteger(id) && id > 0
const named = name => typeof name === 'string' && name.trim().length > 0

function endpoint({ id, config = {} }, selected) {
  const { dataSourceId, dataSourceRef, bindingMode, schema, table } = config
  const byRef = bindingMode === 'REF' || (bindingMode !== 'ID' && named(dataSourceRef))
  const binding = byRef
    ? named(dataSourceRef) && validDataSourceRefText(dataSourceRef) && !unboundAiRef(dataSourceRef) && dataSourceRef
    : validId(dataSourceId) && dataSourceId
  return { id, binding, schema, table, selected, planned: !!config.tableCreation }
}

async function resolve(name) {
  const result = await resolveEtlDataSource(name)
  if (result?.ref !== name || !validId(result.dataSource?.id) || !named(result.dataSource.name)) throw new TypeError()
  return result.dataSource.id
}

function names(rows) {
  if (!Array.isArray(rows) || !rows.every(named)) throw new TypeError()
  return [...new Set(rows)]
}

async function listTables(id, schema, options) {
  const rows = await getSourceTables(id, schema, options)
  return names(rows.filter(row => row.schema == null || row.schema === schema).map(row => row.tableName))
}

async function listColumns(id, schema, table, options) {
  const rows = await getSourceColumns(id, schema, table, options)
  if (names(rows.map(row => row.columnName)).length !== rows.length) throw new TypeError()
  return rows.map(row => ({
    name: row.columnName,
    type: typeof row.typeName === 'string' ? row.typeName : '',
    nullable: typeof row.nullable === 'boolean' ? row.nullable : null
  }))
}

/** Only suggestions: never select a schema, change a binding or write back to the DAG. */
export function useDagMetadata(definitionRef, selectedIdRef, disabledRef) {
  const t = getCurrentInstance() ? useI18n().t : translate
  const endpoints = computed(() => {
    if (disabledRef.value) return []
    const nodes = definitionRef.value?.nodes
    if (!Array.isArray(nodes)) return []
    return nodes.filter(node => node?.config && ['JDBC_SOURCE', 'JDBC_SINK'].includes(node.kind) && node.config.sourceMode !== 'QUERY')
      .map(node => endpoint(node, node.id === selectedIdRef.value))
  })

  // Editor-local only. A resource can be in use by several endpoints, including
  // a physical ID and a resolved REF. Keep it only while a consumer remains.
  let disposed = false
  const resources = new Map()
  const denied = new Set()
  const views = shallowRef([])
  const active = computed(() => views.value.find(view => view.selected))

  async function read(task, load) {
    const { signal } = task.controller
    // Props are assigned one by one. Invalidate synchronously but dispatch only
    // once the whole patch (including disabled) is visible to the watcher.
    await Promise.resolve()
    if (signal.aborted) return
    try {
      task.data = await load({ silent: true, signal })
    } catch (failure) {
      if (signal.aborted) return
      if ([401, 403].includes(errorStatus(failure))) {
        task.error = 'denied'
        if (task.connectionId) denied.add(task.connectionId)
      } else {
        task.error = task.connectionId ? 'unavailable' : 'unresolved'
      }
    }
    if (signal.aborted) return
    task.pending = false
    refresh()
  }

  function remove(task) {
    resources.delete(task.key)
    task.controller.abort()
  }

  function refresh() {
    const required = new Set(), connections = new Set()
    const next = endpoints.value.map(({ id, binding, selected, schema, table, planned }) => {
      const view = { id, selected, tasks: [] }
      if (!binding || (!selected && !(named(schema) && named(table)))) return view
      function request(parts, load) {
        const key = JSON.stringify(parts)
        let task = resources.get(key)
        if (!task) {
          task = { key, connectionId: view.connectionId, controller: new AbortController(), pending: true }
          resources.set(key, task)
          void read(task, load)
        }
        required.add(key)
        view.tasks.push(task)
        return task.data
      }

      const connectionId = typeof binding === 'string' ? request(['ref', binding], () => resolve(binding)) : binding
      if (!connectionId) return view
      view.connectionId = connectionId
      connections.add(connectionId)
      if (denied.has(connectionId)) {
        view.denied = true
        return view
      }
      if (selected) view.schemas = request(['schemas', connectionId], async options => names(await getSourceSchemas(connectionId, options)))
      if ((selected || planned) && named(schema)) {
        view.tables = request(['tables', connectionId, schema], options => listTables(connectionId, schema, options))
      }
      // A new target name is not a known table. This filters suggestions only;
      // the server preview, never the catalogue list, determines existence.
      if (named(schema) && named(table) && (!planned || view.tables?.includes(table))) {
        view.columns = request(['columns', connectionId, schema, table], options => listColumns(connectionId, schema, table, options))
      }
      return view
    })
    for (const task of resources.values()) if (!required.has(task.key)) remove(task)
    for (const id of denied) if (!connections.has(id)) denied.delete(id)
    views.value = next
  }

  function clear() {
    for (const task of resources.values()) remove(task)
    denied.clear()
    views.value = []
  }

  function reload() {
    if (disposed || disabledRef.value) return
    if (active.value) {
      for (const task of active.value.tasks) remove(task)
      denied.delete(active.value.connectionId)
    } else clear()
    refresh()
  }

  watch(endpoints, refresh, { immediate: true, flush: 'sync' })
  onScopeDispose(() => {
    disposed = true
    clear()
  })

  const visible = computed(() => active.value ? [active.value] : views.value)
  const error = computed(() => {
    const tasks = visible.value.flatMap(view => view.tasks)
    if (visible.value.some(view => view.denied) || tasks.some(task => task.error === 'denied')) return t('dfDagMeta.denied')
    if (tasks.some(task => task.error === 'unresolved')) return t('dfDagMeta.unresolved')
    return tasks.some(task => task.error) ? t('dfDagMeta.unavailable') : ''
  })
  return {
    columnsByNode: computed(() => Object.fromEntries(views.value.filter(view => view.columns).map(view => [view.id, view.columns]))),
    schemas: computed(() => active.value?.schemas ?? []),
    tables: computed(() => active.value?.tables ?? []),
    columns: computed(() => active.value?.columns ?? []),
    loading: computed(() => visible.value.some(view => view.tasks.some(task => task.pending))),
    error,
    reload
  }
}
