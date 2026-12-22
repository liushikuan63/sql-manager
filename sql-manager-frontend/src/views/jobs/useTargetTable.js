import { computed, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { createTargetTable, previewTargetTable } from '@/api/etl'
import { idempotencyKey, uncertainFailure } from './flowDefinition'
import { matchesTablePlan } from './tableCreation'

// The designer owns the write lock and its outcome, even if the dialog closes.
// A preview, in contrast, belongs only to the currently open sink dialog.
export function useTargetTable({ flow, environment, userStore, ready, currentScope, busy, operationError, noticeMessage, invalidateChecks }) {
  const { t, te } = useI18n()
  const state = shallowRef(null)
  let writeError
  let writeOwner
  function clear() { state.value = null }
  watch([flow, environment, () => userStore.sessionRevision, () => userStore.canOperate], clear, { flush: 'sync' })
  watch(ready, allowed => { if (!allowed) clear() }, { flush: 'sync' })

  function scope(nodeId) {
    if (!ready.value || !userStore.canOperate || !environment.value?.code || !flow.value || busy.value) return
    const current = currentScope()
    const node = flow.value.definition.nodes.find(n => n.id === nodeId && n.kind === 'JDBC_SINK')
    if (!current() || !node?.config.tableCreation) return
    const saved = flow.value, deployment = environment.value
    return { config: node.config, flowId: saved.id,
      body: { nodeId, expectedRevision: saved.revision, environmentCode: deployment.code },
      active: () => current() && userStore.canOperate && flow.value === saved && deployment === environment.value }
  }
  function failureMessage(error, writing) {
    const payload = error?.response?.data || error?.payload
    const key = payload?.messageKey || error?.messageKey
    const message = typeof key === 'string' && key.startsWith('etl.error.')
      ? key.slice('etl.error.'.length) : payload?.message || error?.message
    if (typeof message === 'string' && /^ETL_TABLE_[A-Z_]+$/.test(message) && te(`dfTableCreation.${message}`)) return t(`dfTableCreation.${message}`)
    if (writing && uncertainFailure(error)) return t('dfTableCreation.ETL_TABLE_CREATION_UNCERTAIN')
    return t('dfTableCreation.checkAgain')
  }
  async function preview(nodeId) {
    const request = scope(nodeId)
    if (!request || state.value?.pending) return
    const pending = { nodeId, pending: true }
    state.value = pending
    try {
      const plan = await previewTargetTable(request.flowId, request.body)
      if (!request.active() || state.value !== pending) return
      if (!matchesTablePlan(plan, nodeId, request.config)) throw new Error('ETL_TABLE_PLAN_CHANGED')
      if (writeError?.saved === flow.value && writeError.nodeId === nodeId && operationError.value === writeError.message) {
        operationError.value = ''
        writeError = null
      }
      state.value = { nodeId, plan }
    } catch (error) {
      if (request.active() && state.value === pending) state.value = { nodeId, error: failureMessage(error, false) }
    }
  }
  async function create(nodeId, plan, acknowledged) {
    const request = scope(nodeId)
    if (!request || acknowledged !== true || !plan || state.value?.plan !== plan || plan.mode !== 'BEFORE_PUBLISH'
      || plan.exists || !matchesTablePlan(plan, nodeId, request.config)) return
    writeOwner = request
    busy.value = 'createTargetTable'
    const pending = { nodeId, pending: true }
    state.value = pending
    operationError.value = ''
    noticeMessage.value = null
    try {
      invalidateChecks()
      const result = await createTargetTable(request.flowId, { ...request.body, planHash: plan.planHash, confirm: true }, idempotencyKey())
      if (!request.active()) return
      if (!matchesTablePlan(result, nodeId, request.config, true) || result.planHash !== plan.planHash) throw new Error('ETL_TABLE_CREATION_UNCERTAIN')
      noticeMessage.value = { key: 'dfTableCreation.created', params: { target: `${result.namespace}.${result.table}` } }
      if (state.value === pending) state.value = { nodeId, created: true }
    } catch (error) {
      if (!request.active()) return
      const message = failureMessage(error, true)
      if (state.value === pending) state.value = { nodeId, error: message }
      writeError = { nodeId, message, saved: flow.value }
      operationError.value = message
    } finally {
      if (writeOwner === request) {
        writeOwner = null
        if (busy.value === 'createTargetTable') busy.value = ''
      }
    }
  }
  return computed(() => ({ state: state.value, canOperate: userStore.canOperate, environmentCode: environment.value?.code,
    ready: ready.value && !!environment.value?.code, clear, preview, create }))
}
