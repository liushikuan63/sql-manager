<template>
  <el-drawer
    :model-value="visible"
    :title="t('ecosystem.rejectDrawerTitle', { runId })"
    @close="$emit('update:visible', false)"
    size="64%"
    data-testid="reject-replay-drawer"
  >
    <div class="reject-toolbar">
      <el-input
        v-model="overrideKey"
        size="small"
        style="width: 160px"
        :placeholder="t('ecosystem.overrideField')"
      />
      <el-input
        v-model="overrideValue"
        size="small"
        style="width: 180px"
        :placeholder="t('ecosystem.overrideValue')"
      />
      <el-button
        size="small"
        type="primary"
        :loading="replaying"
        :disabled="!userStore.canOperate || selectedRows.length === 0 || replaying || replayBlocked"
        data-testid="reject-replay-btn"
        @click="handleReplay"
      >
        {{ t('ecosystem.replaySelected') }}
      </el-button>
      <el-button size="small" :loading="loading" @click="refreshAll">
        {{ t('common.refresh') }}
      </el-button>
    </div>

    <el-alert
      v-if="lastReplayResult"
      :type="lastReplayResult.status === 'SUCCEEDED' ? 'success' : ['UNKNOWN', 'APPLYING'].includes(lastReplayResult.status) ? 'warning' : 'error'"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="t('ecosystem.replaySummary', lastReplayResult)"
    >
      <span data-testid="reject-replay-receipt-id">{{ lastReplayResult.replayReceiptId || '—' }}</span>
      <p v-if="lastReplayResult.status === 'UNKNOWN'">{{ t('ecosystem.replayUnknown') }}</p>
      <p v-else-if="lastReplayResult.status === 'FAILED_KNOWN'">{{ t('ecosystem.replayFailedKnown') }}</p>
      <div
        v-if="userStore.isAdmin && lastReplayResult.status === 'UNKNOWN' && lastReplayResult.replayReceiptId && lastReplayResult.replayReceiptId !== '—'"
        class="resolve-actions"
      >
        <el-button
          size="small"
          type="warning"
          plain
          :loading="resolving"
          data-testid="reject-resolve-failed-btn"
          @click="handleResolveReceipt('FAILED_KNOWN')"
        >
          {{ t('ecosystem.resolveMarkFailed') }}
        </el-button>
        <el-button
          size="small"
          type="success"
          plain
          :loading="resolving"
          data-testid="reject-resolve-succeeded-btn"
          @click="handleResolveReceipt('SUCCEEDED')"
        >
          {{ t('ecosystem.resolveMarkSucceeded') }}
        </el-button>
      </div>
    </el-alert>

    <el-table v-loading="loading" :data="rows" size="small" border max-height="460" @selection-change="selectedRows = $event">
      <el-table-column type="selection" width="48" />
      <el-table-column prop="lineNumber" :label="t('ecosystem.lineNo')" width="80" />
      <el-table-column prop="reason" :label="t('ecosystem.reason')" width="180" show-overflow-tooltip />
      <el-table-column :label="t('ecosystem.payload')">
        <template #default="scope">
          <code class="payload-code">{{ JSON.stringify(scope?.row?.payload || scope?.row || {}) }}</code>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :description="t('common.noData')" :image-size="60" />
      </template>
    </el-table>
  </el-drawer>
</template>

<script setup>
import { ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ecosystemApi } from '@/api/ecosystem'
import { useUserStore } from '@/stores/user'

const props = defineProps({
  visible: { type: Boolean, default: false },
  runId: { type: [String, Number], default: '' }
})
const emit = defineEmits(['update:visible', 'replayed'])
const { t } = useI18n()
const userStore = useUserStore()

const loading = ref(false)
const replaying = ref(false)
const resolving = ref(false)
const confirming = ref(false)
const rows = ref([])
const selectedRows = ref([])
const pendingReplay = ref(null)
const replayBlocked = ref(false)
let loadGeneration = 0
let receiptGeneration = 0
const overrideKey = ref('')
const overrideValue = ref('')
const lastReplayResult = ref(null)
let replayGeneration = 0
let viewGeneration = 0

function makeIdempotencyKey() {
  if (globalThis.crypto?.randomUUID) return `replay-${globalThis.crypto.randomUUID()}`
  return `replay-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

async function signatureHash(value) {
  if (globalThis.crypto?.subtle) {
    const bytes = new TextEncoder().encode(value)
    const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
    return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('').slice(0, 32)
  }
  const seeds = [2166136261, 2246822519, 3266489917, 668265263]
  const primes = [16777619, 3266489917, 668265263, 374761393]
  const hashes = seeds.map((seed, index) => {
    let hash = seed
    for (let i = 0; i < value.length; i++) hash = Math.imul(hash ^ value.charCodeAt(i), primes[index])
    return (hash >>> 0).toString(16).padStart(8, '0')
  })
  return hashes.join('')
}

async function loadRejects() {
  if (!props.runId) return
  const requestedRunId = props.runId
  const generation = ++loadGeneration
  rows.value = []
  selectedRows.value = []
  loading.value = true
  try {
    const res = await ecosystemApi.listRejects(requestedRunId, { limit: 200 })
    if (generation !== loadGeneration || props.runId !== requestedRunId) return
    rows.value = res?.data?.records || res?.records || []
  } catch (err) {
    if (generation === loadGeneration && props.runId === requestedRunId) ElMessage.error(err?.message || t('ecosystem.loadFailed'))
  } finally {
    if (generation === loadGeneration) loading.value = false
  }
}

async function refreshAll() {
  if (!props.runId) return
  const requestedRunId = props.runId
  await Promise.all([loadRejects(), syncServerReceiptState(requestedRunId)])
}

async function syncServerReceiptState(requestedRunId) {
  if (!requestedRunId || typeof ecosystemApi.listReplayReceipts !== 'function') return
  const generation = ++receiptGeneration
  const currentView = viewGeneration
  try {
    const res = await ecosystemApi.listReplayReceipts(requestedRunId)
    if (generation !== receiptGeneration || currentView !== viewGeneration || props.runId !== requestedRunId) return
    const receipts = res?.data?.receipts || res?.receipts || []
    const unresolved = receipts.find(r => r && !['SUCCEEDED', 'PATCHED_ONLY', 'FAILED_KNOWN'].includes(r.state))
    if (unresolved) {
      const state = unresolved.state === 'APPLYING' ? 'APPLYING' : 'UNKNOWN'
      const summary = {
        replayReceiptId: unresolved.replayId || '—',
        realRunTriggered: false,
        status: state,
        replayed: '—',
        writtenToTarget: '—',
        failed: '—'
      }
      lastReplayResult.value = summary
      replayBlocked.value = true
      sessionStorage.setItem(state === 'APPLYING' ? `reject-replay-pending:${requestedRunId}` : `reject-replay-unknown:${requestedRunId}`, JSON.stringify(summary))
    } else if (receipts.length > 0 && replayBlocked.value) {
      // Server authoritatively confirms all receipts for this parentRunId are terminal
      sessionStorage.removeItem(`reject-replay-unknown:${requestedRunId}`)
      sessionStorage.removeItem(`reject-replay-pending:${requestedRunId}`)
      replayBlocked.value = false
      const latest = receipts[0]
      if (latest) {
        lastReplayResult.value = {
          replayReceiptId: latest.replayId || '—',
          realRunTriggered: false,
          status: latest.state,
          replayed: '—',
          writtenToTarget: '—',
          failed: '—'
        }
      }
    }
  } catch {
    // Keep fail-closed local state if receipt listing is unavailable
  }
}

async function handleResolveReceipt(targetState) {
  const replayId = lastReplayResult.value?.replayReceiptId
  if (!userStore.isAdmin || !props.runId || !replayId || replayId === '—' || resolving.value) return
  const requestedRunId = props.runId
  const confirmationGeneration = viewGeneration
  let reason = ''
  try {
    const promptRes = await ElMessageBox.prompt(t('ecosystem.resolveReasonPrompt'), t('common.confirm'), {
      inputPlaceholder: t('ecosystem.resolveReasonPlaceholder'),
      inputValidator: v => (v && v.trim().length > 0) ? true : t('ecosystem.resolveReasonRequired'),
      type: 'warning'
    })
    reason = (promptRes?.value || '').trim()
  } catch {
    return
  }
  if (!reason || props.runId !== requestedRunId || !props.visible || confirmationGeneration !== viewGeneration) return
  resolving.value = true
  try {
    const res = await ecosystemApi.resolveReplayReceipt(requestedRunId, replayId, { targetState, reason })
    if (props.runId !== requestedRunId || confirmationGeneration !== viewGeneration) return
    const data = res?.data || res || {}
    sessionStorage.removeItem(`reject-replay-unknown:${requestedRunId}`)
    sessionStorage.removeItem(`reject-replay-pending:${requestedRunId}`)
    if (pendingReplay.value?.storageKey) sessionStorage.removeItem(pendingReplay.value.storageKey)
    pendingReplay.value = null
    replayBlocked.value = false
    lastReplayResult.value = {
      replayReceiptId: data.replayId || replayId,
      realRunTriggered: false,
      status: data.state || targetState,
      replayed: '—',
      writtenToTarget: '—',
      failed: '—'
    }
    ElMessage.success(t('ecosystem.resolveSuccess'))
    emit('replayed', lastReplayResult.value)
  } catch (err) {
    if (props.runId === requestedRunId && confirmationGeneration === viewGeneration) {
      ElMessage.error(err?.message || t('common.operationFailed'))
    }
  } finally {
    if (confirmationGeneration === viewGeneration) resolving.value = false
  }
}

async function handleReplay() {
  if (!userStore.canOperate || replayBlocked.value || replaying.value || confirming.value) return
  if (!props.runId || !selectedRows.value.length || !overrideKey.value.trim()) {
    ElMessage.warning(t('ecosystem.patchRequired'))
    return
  }
  const submit = {
    runId: props.runId,
    lineNumbers: selectedRows.value.map(row => row.lineNumber),
    fields: { [overrideKey.value.trim()]: overrideValue.value }
  }
  if (!submit.lineNumbers.length || !Object.keys(submit.fields).length) {
    ElMessage.warning(t('ecosystem.patchRequired'))
    return
  }
  confirming.value = true
  const confirmationGeneration = viewGeneration
  try {
    await ElMessageBox.confirm(t('ecosystem.replayConfirm', { count: submit.lineNumbers.length }), t('common.confirm'), { type: 'warning' })
  } catch (cancelled) {
    if (confirmationGeneration === viewGeneration) confirming.value = false
    return
  }
  if (props.runId !== submit.runId || !props.visible || confirmationGeneration !== viewGeneration) {
    if (confirmationGeneration === viewGeneration) confirming.value = false
    return
  }
  confirming.value = false
  replaying.value = true
  const requestToken = replayGeneration + 1
  replayGeneration = requestToken
  const requestedRunId = submit.runId
  const patches = submit.lineNumbers.map(lineNumber => ({ lineNumber, fields: submit.fields }))
  if (!patches.length) {
    replaying.value = false
    ElMessage.warning(t('ecosystem.patchRequired'))
    return
  }
  try {
    const requestSignature = JSON.stringify([requestedRunId, submit.lineNumbers, submit.fields])
    const storageKey = `reject-replay:${requestedRunId}:${await signatureHash(requestSignature)}`
    const savedPending = sessionStorage.getItem(storageKey)
    const idempotencyKey = pendingReplay.value?.signature === requestSignature
      ? pendingReplay.value.key : savedPending || makeIdempotencyKey()
    pendingReplay.value = { runId: requestedRunId, signature: requestSignature, key: idempotencyKey, storageKey, receiptId: null }
    sessionStorage.setItem(storageKey, idempotencyKey)
    const res = await ecosystemApi.replayRejects(requestedRunId, { overrides: {}, patches }, idempotencyKey)
    if (props.runId !== requestedRunId || requestToken !== replayGeneration) return
    const summary = res?.data || res || {}
    const status = ['SUCCEEDED', 'FAILED_KNOWN', 'UNKNOWN', 'APPLYING'].includes(summary.status) ? summary.status : 'UNKNOWN'
    const resultReceiptId = summary.replayReceiptId || summary.replayRunId || pendingReplay.value?.receiptId || '—'
    lastReplayResult.value = {
      replayReceiptId: resultReceiptId,
      realRunTriggered: Boolean(summary.realRunTriggered),
      status,
      replayed: summary.replayed ?? '—',
      writtenToTarget: summary.writtenToTarget ?? '—',
      failed: summary.failed ?? '—'
    }
    pendingReplay.value = pendingReplay.value ? { ...pendingReplay.value, receiptId: resultReceiptId } : pendingReplay.value
    if (status === 'UNKNOWN') {
      replayBlocked.value = true
      sessionStorage.setItem(`reject-replay-unknown:${requestedRunId}`, JSON.stringify(lastReplayResult.value))
    } else if (status === 'APPLYING') {
      replayBlocked.value = true
      sessionStorage.setItem(`reject-replay-pending:${requestedRunId}`, JSON.stringify(lastReplayResult.value))
    } else {
      sessionStorage.removeItem(storageKey)
      sessionStorage.removeItem(`reject-replay-unknown:${requestedRunId}`)
      sessionStorage.removeItem(`reject-replay-pending:${requestedRunId}`)
      pendingReplay.value = null
    }
    if (status === 'UNKNOWN' || status === 'APPLYING') ElMessage.warning(t('ecosystem.replayUnknown'))
    else if (status === 'SUCCEEDED') ElMessage.success(t('ecosystem.replaySuccess'))
    else ElMessage.error(t('ecosystem.replayFailedKnown'))
    emit('replayed', lastReplayResult.value)
  } catch (err) {
    const staleRequest = props.runId !== requestedRunId || requestToken !== replayGeneration
    const knownClientError = (err?.response && err.response.status < 500)
      || (!err?.response && typeof err?.code === 'number' && err.code > 0 && err.code < 500)
    if (!knownClientError) {
      const unknownResult = {
        replayReceiptId: pendingReplay.value?.receiptId || '—',
        realRunTriggered: false,
        status: 'UNKNOWN', replayed: '—', writtenToTarget: '—', failed: '—'
      }
      sessionStorage.setItem(`reject-replay-unknown:${requestedRunId}`, JSON.stringify(unknownResult))
      if (staleRequest) return
      replayBlocked.value = true
      lastReplayResult.value = unknownResult
      ElMessage.warning(t('ecosystem.replayUnknown'))
    } else {
      if (staleRequest) return
      ElMessage.error(err?.message || t('common.operationFailed'))
    }
  } finally {
    if (requestToken === replayGeneration) replaying.value = false
  }
}

watch(
  () => [props.visible, props.runId],
  ([vis, id]) => {
    viewGeneration = viewGeneration + 1
    replayGeneration = replayGeneration + 1
    confirming.value = false
    if (vis && id) {
      lastReplayResult.value = null
      replayBlocked.value = false
      replaying.value = false
      resolving.value = false
      try {
        let unresolved = sessionStorage.getItem(`reject-replay-unknown:${id}`)
        let unresolvedKind = 'UNKNOWN'
        if (!unresolved) {
          unresolved = sessionStorage.getItem(`reject-replay-pending:${id}`)
          unresolvedKind = 'APPLYING'
        }
        if (unresolved) {
          const result = JSON.parse(unresolved)
          lastReplayResult.value = result
          replayBlocked.value = unresolvedKind === 'UNKNOWN' || unresolvedKind === 'APPLYING'
        }
      } catch (invalidStoredState) {
        replayBlocked.value = true
        lastReplayResult.value = { replayReceiptId: '—', status: 'UNKNOWN', replayed: '—', writtenToTarget: '—', failed: '—' }
      }
      loadRejects()
      syncServerReceiptState(id)
    } else {
      loadGeneration++
      receiptGeneration++
      replayGeneration = replayGeneration + 1
      rows.value = []
      selectedRows.value = []
      replayBlocked.value = false
      replaying.value = false
      resolving.value = false
      loading.value = false
    }
  },
  { immediate: true }
)
</script>

<style scoped>
.reject-toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}
.resolve-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}
.payload-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  word-break: break-all;
}
</style>
