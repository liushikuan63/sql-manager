<template>
  <el-drawer
    :model-value="visible"
    :title="t('dfDrawer.title', { runId })"
    :aria-describedby="`reject-progress-${artifactId}`"
    append-to-body size="min(100%, 64rem)" class="reject-replay-drawer" data-testid="reject-replay-drawer"
    @opened="pageStatus?.focus()" @close="invalidate" @closed="emit('update:visible', false)"
  >
    <section ref="content" class="reject-content" :aria-busy="busy">
      <div class="reject-toolbar page-overview">
        <p ref="pageStatus" :id="`reject-progress-${artifactId}`" tabindex="-1" role="status" data-testid="reject-page-status">
          {{ loading ? t('jobs.rejectArtifact.loading') : t('dfDrawer.progress', {
            count: rows.length, total: page?.total ?? rowCount ?? '—',
            first: rows[0]?.lineNumber ?? '—', last: rows.at(-1)?.lineNumber ?? '—'
          }) }}
        </p>
        <el-button native-type="button" :disabled="busy" data-testid="reject-refresh" @click="refreshAll">
          {{ t('common.refresh') }}
        </el-button>
      </div>
      <p v-if="pageError" role="alert" class="reject-error">{{ t('dfDrawer.pageError') }}</p>
      <p v-if="receiptError" role="alert" class="reject-error">{{ t('dfDrawer.receiptError') }}</p>
      <p v-if="actionError" role="alert" class="reject-error">{{ actionError }}</p>
      <p v-if="page && !supported" role="status" class="read-only" data-testid="reject-read-only">
        {{ t('dfDrawer.readOnly') }} <code v-if="page.reason">{{ page.reason }}</code>
      </p>
      <p v-if="supported && !hasDigest" role="alert" class="reject-error">{{ t('dfDrawer.noDigest') }}</p>
      <div v-if="lastReplayResult" role="status" class="receipt-summary" :data-status="lastReplayResult.status">
        <p>{{ t('ecosystem.replaySummary', lastReplayResult) }}</p>
        <code data-testid="reject-replay-receipt-id">{{ lastReplayResult.replayReceiptId }}</code>
        <p v-if="lastReplayResult.status === 'UNKNOWN'">{{ t('ecosystem.replayUnknown') }}</p>
        <p v-else-if="lastReplayResult.status === 'APPLYING'">{{ t('dfDrawer.applying') }}</p>
        <p v-else-if="lastReplayResult.status === 'FAILED_KNOWN'">{{ t('ecosystem.replayFailedKnown') }}</p>
        <div v-if="canResolve" class="reject-toolbar">
          <el-button native-type="button" type="warning" plain :disabled="busy" data-testid="reject-resolve-failed-btn"
            @click="handleResolveReceipt('FAILED_KNOWN')">{{ t('ecosystem.resolveMarkFailed') }}</el-button>
          <el-button native-type="button" type="success" plain :disabled="busy" data-testid="reject-resolve-succeeded-btn"
            @click="handleResolveReceipt('SUCCEEDED')">{{ t('ecosystem.resolveMarkSucceeded') }}</el-button>
        </div>
      </div>
      <details v-if="receipts.length" class="receipt-history">
        <summary>{{ t('dfDrawer.history', { count: receipts.length }) }}</summary>
        <ul tabindex="0" :aria-label="t('dfDrawer.history', { count: receipts.length })">
          <li v-for="receipt in receipts" :key="receipt.replayId">
            <template v-if="receipt.writtenToTarget != null || receipt.failed != null">
              {{ t('ecosystem.replaySummary', receiptSummary(receipt)) }}
            </template>
            <template v-else><code>{{ receipt.replayId }}</code> · {{ receipt.state }}</template>
            <time>{{ receipt.updatedAt || receipt.createdAt }}</time>
            <p v-if="receipt.selectedLines?.length">{{ t('dfDrawer.line') }}: {{ receipt.selectedLines.join(', ') }}</p>
          </li>
        </ul>
      </details>
      <form v-if="page?.nextAfterLine != null" class="reject-toolbar page-navigation" :aria-label="t('dfDrawer.rows')" @submit.prevent="jumpToLine">
        <div class="reject-toolbar">
          <el-button native-type="button" :disabled="busy || !previous.length" data-testid="reject-prev" @click="navigate('prev')">
            {{ t('dfDrawer.previous') }}
          </el-button>
          <el-button native-type="button" :disabled="busy || !page.hasMore" data-testid="reject-next" @click="navigate('next')">
            {{ t('dfDrawer.next') }}
          </el-button>
        </div>
        <div class="reject-toolbar jump-controls">
          <label>{{ t('dfDrawer.line') }}
            <input v-model="jumpLine" type="number" inputmode="numeric" min="1" :max="page.total" step="1" required data-testid="reject-jump-line" />
          </label>
          <button type="submit" :disabled="busy || !page.total" data-testid="reject-jump">{{ t('dfDrawer.go') }}</button>
        </div>
      </form>
      <div v-if="rows.length" :key="afterLine" class="reject-rows" tabindex="0" role="region" :aria-label="t('dfDrawer.rows')">
        <table>
          <thead><tr>
            <th scope="col">{{ t('ecosystem.lineNo') }}</th>
            <th scope="col">{{ t('ecosystem.reason') }}</th>
            <th scope="col">{{ t('ecosystem.payload') }}</th>
          </tr></thead>
          <tbody>
            <tr v-for="row in rows" :key="rowKey(row.lineNumber)">
              <th scope="row">
                <label v-if="supported">
                  <input type="checkbox" :id="selectId(row.lineNumber)" :data-testid="`reject-select-${row.lineNumber}`"
                    :aria-label="t('dfDrawer.select', { runId, line: row.lineNumber })"
                    :checked="selected.has(rowKey(row.lineNumber))"
                    :disabled="!canEdit || (selected.size >= 200 && !selected.has(rowKey(row.lineNumber)))"
                    @change="toggleRow(row.lineNumber, $event.target.checked)" />
                  {{ row.lineNumber }}
                </label>
                <template v-else>{{ row.lineNumber }}</template>
              </th>
              <td><bdi>{{ row.reason }}</bdi></td>
              <td><code dir="ltr">{{ stringifyEtlJson(row.payload ?? {}) }}</code></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else-if="page && !loading" role="status">{{ t('common.noData') }}</p>
      <template v-if="supported">
        <p role="status" class="selection-status">{{ t('dfDrawer.selected', { count: selected.size }) }}</p>
        <fieldset v-for="draft in drafts" :key="rowKey(draft.lineNumber)" :disabled="!canEdit">
          <legend>{{ t('dfDrawer.patch', { line: draft.lineNumber }) }}</legend>
          <div v-for="(edit, index) in draft.edits" :key="edit.id" class="reject-edit" role="group"
            :aria-label="t('dfDrawer.fieldGroup', { line: draft.lineNumber, index: index + 1 })">
            <div class="reject-toolbar edit-controls">
              <label class="edit-field">{{ t('dfDrawer.field') }}
                <select v-model="edit.field" :id="editId(edit)" :data-testid="`reject-field-${suffix(draft, index)}`"
                  :title="edit.field || undefined"
                  :aria-invalid="fieldError(draft, edit)" :aria-describedby="fieldError(draft, edit) ? errorId(edit) : undefined"
                  @change="resetValue(edit)">
                  <option disabled value="">{{ t('dfDrawer.choose') }}</option>
                  <option v-for="field in page.fields" :key="field.name" :value="field.name"
                    :disabled="field.name !== edit.field && chosen.get(draft.lineNumber).has(field.name)">
                    {{ field.name }} · {{ field.type }}
                  </option>
                </select>
              </label>
              <label class="edit-field">{{ t('ecosystem.overrideValue') }}
                <select v-if="fieldFor(edit)?.type === 'BOOLEAN'" v-model="edit.value" :disabled="edit.setNull"
                  :data-testid="`reject-value-${suffix(draft, index)}`" :aria-invalid="valueError(edit)"
                  :aria-describedby="valueError(edit) ? errorId(edit) : undefined">
                  <option disabled value="">{{ t('dfDrawer.choose') }}</option>
                  <option value="true">true</option><option value="false">false</option>
                </select>
                <input v-else v-model="edit.value" type="text" :disabled="!edit.field || edit.setNull || edit.setEmpty" autocomplete="off"
                  :data-testid="`reject-value-${suffix(draft, index)}`" :aria-invalid="valueError(edit)"
                  :aria-describedby="valueError(edit) ? errorId(edit) : undefined" />
              </label>
              <label v-if="fieldFor(edit)?.type === 'STRING'" class="edit-flag">
                <input v-model="edit.setEmpty" type="checkbox" :disabled="edit.setNull" :data-testid="`reject-empty-${suffix(draft, index)}`" />
                {{ t('dfDrawer.setEmpty') }}
              </label>
              <label v-if="fieldFor(edit)?.nullable" class="edit-flag">
                <input v-model="edit.setNull" type="checkbox" :disabled="edit.setEmpty" :data-testid="`reject-null-${suffix(draft, index)}`" />
                {{ t('dfDrawer.setNull') }}
              </label>
              <button v-if="draft.edits.length > 1" type="button" :data-testid="`reject-remove-${draft.lineNumber}-${index + 1}`"
                @click="removeField(draft, index)">{{ t('dfDrawer.removeField') }}</button>
            </div>
            <p v-if="fieldError(draft, edit) || valueError(edit)" :id="errorId(edit)" class="reject-error" role="alert">
              {{ t(edit.field && fieldError(draft, edit) ? 'dfDrawer.duplicate' : 'dfDrawer.invalid') }}
            </p>
          </div>
          <div class="reject-toolbar">
            <button v-if="page.fields.length > 1" type="button" :disabled="draft.edits.length >= page.fields.length"
              :data-testid="`reject-add-${draft.lineNumber}`" @click="addField(draft)">{{ t('dfDrawer.addField') }}</button>
            <button type="button" :data-testid="`reject-deselect-${draft.lineNumber}`"
              @click="deselect(draft)">{{ t('dfDrawer.remove') }}</button>
          </div>
        </fieldset>
        <el-button class="write-button" native-type="button" type="primary" :loading="replaying" :disabled="!canEdit || !selected.size"
          data-testid="reject-replay-btn" @click="handleReplay">{{ t('dfDrawer.write', { count: selected.size }) }}</el-button>
      </template>
    </section>
  </el-drawer>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { readRejectPage, replayPatchValue } from './runRejectArtifact'
import { stringifyEtlJson } from '@/utils/etlJson'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ecosystemApi } from '@/api/ecosystem'
import { useUserStore } from '@/stores/user'

const props = defineProps({
  visible: { type: Boolean, default: false },
  runId: { type: [String, Number], required: true },
  artifactId: { type: String, required: true },
  rowCount: { type: Number, default: undefined }
})
const emit = defineEmits(['update:visible', 'replayed'])
const { t } = useI18n()
const userStore = useUserStore()

const content = ref(null)
const pageStatus = ref(null)
const page = shallowRef(null)
const rows = computed(() => page.value?.records || [])
const afterLine = ref(0)
const previous = ref([])
const jumpLine = ref('')
const loading = ref(false)
const checking = ref(false)
const confirming = ref(false)
const replaying = ref(false)
const resolving = ref(false)
const pageError = ref(false)
const receiptError = ref(false)
const actionError = ref('')
const attempted = ref(false)
const receipts = ref([])
// A pending local request and a different operator's server receipt can coexist.
const localPending = ref(null)
const latest = ref(null)
const selected = ref(new Map())
const drafts = computed(() => [...selected.value.values()].sort((a, b) => a.lineNumber - b.lineNumber))
const supported = computed(() => Boolean(page.value?.fields.length))
const busy = computed(() => loading.value || checking.value || confirming.value || replaying.value || resolving.value)
const terminal = state => ['SUCCEEDED', 'PATCHED_ONLY', 'FAILED_KNOWN'].includes(state)
const hasDigest = typeof globalThis.crypto?.subtle?.digest === 'function'
const sameArtifact = r => r.artifactId == null || r.artifactId === props.artifactId
const waiting = computed(() => receipts.value.find(r => r.state === 'APPLYING')
  || receipts.value.find(r => r.state === 'UNKNOWN' && sameArtifact(r)) || receipts.value.find(r => !terminal(r.state)))
const lastReplayResult = computed(() => waiting.value ? receiptSummary(waiting.value) : localPending.value || latest.value)
const blocked = computed(() => !!localPending.value || !!waiting.value)
const eligible = computed(() => props.visible && userStore.canOperate && supported.value && !pageError.value && !receiptError.value)
const canEdit = computed(() => hasDigest && eligible.value && !busy.value && !blocked.value)
const canResolve = computed(() => eligible.value && userStore.isAdmin && lastReplayResult.value?.status === 'UNKNOWN'
  && receipts.value.some(r => r.state === 'UNKNOWN' && r.replayId === lastReplayResult.value.replayReceiptId
    && sameArtifact(r))
  && !receipts.value.some(r => r.state === 'APPLYING'))
let generation = 0
let controller
const current = stamp => generation === stamp && props.visible && userStore.canOperate
  && userStore.token === localStorage.getItem('token')
const rowKey = line => `${props.artifactId}:${line}`
const selectId = line => `reject-select-${props.artifactId}-${line}`
const editId = edit => `reject-edit-${props.artifactId}-${edit.id}`
const errorId = edit => `${editId(edit)}-error`
const suffix = (draft, index) => index ? `${draft.lineNumber}-${index + 1}` : draft.lineNumber
const fields = computed(() => new Map(page.value?.fields.map(field => [field.name, field])))
const chosen = computed(() => new Map(drafts.value.map(draft => [draft.lineNumber, new Set(draft.edits.map(edit => edit.field))])))
const fieldFor = edit => fields.value.get(edit.field)
const patchValue = edit => replayPatchValue(fieldFor(edit), edit.value, edit.setNull, edit.setEmpty)
const fieldError = (draft, edit) => attempted.value && (!edit.field || draft.edits.find(other => other.field === edit.field) !== edit)
const valueError = edit => attempted.value && !!edit.field && patchValue(edit) === undefined
let editSequence = 0
const newEdit = () => ({ id: ++editSequence, field: '', value: '', setNull: false, setEmpty: false })

function resetValue(edit) {
  edit.value = ''
  edit.setNull = edit.setEmpty = false
}

async function focusControl(id) {
  const stamp = generation
  await nextTick()
  if (current(stamp) && canEdit.value) (document.getElementById(id) || pageStatus.value)?.focus()
}

function addField(draft) {
  if (!canEdit.value || draft.edits.length >= fields.value.size) return
  const edit = newEdit()
  draft.edits.push(edit)
  focusControl(editId(edit))
}

function removeField(draft, index) {
  if (!canEdit.value || draft.edits.length <= 1) return
  draft.edits.splice(index, 1)
  focusControl(editId(draft.edits[index] || draft.edits[index - 1]))
}

function deselect(draft) {
  toggleRow(draft.lineNumber, false)
  focusControl(selectId(draft.lineNumber))
}

function toggleRow(lineNumber, checked) {
  if (!canEdit.value) return
  const key = rowKey(lineNumber)
  if (!checked) selected.value.delete(key)
  else if (!selected.value.has(key) && selected.value.size < 200 && rows.value.some(row => row.lineNumber === lineNumber)) {
    selected.value.set(key, { lineNumber, edits: [newEdit()] })
  }
}

function makeIdempotencyKey() {
  if (globalThis.crypto?.randomUUID) return `replay-${globalThis.crypto.randomUUID()}`
  return `replay-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

async function sha256(value) {
  const bytes = new TextEncoder().encode(value)
  const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
  return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
}

async function loadPage(cursor, trail) {
  const stamp = generation
  const { runId, artifactId } = props
  const params = { limit: 200, afterLine: cursor, artifactId }
  loading.value = true
  pageError.value = false
  try {
    const res = await ecosystemApi.listRejects(runId, params, controller.signal)
    if (!current(stamp)) return
    const next = readRejectPage(res?.data ?? res, { ...params, runId, total: props.rowCount ?? page.value?.total })
    if (!next) throw new Error('ETL_INVALID_REJECT_PAGE')
    if (JSON.stringify(next.fields) !== JSON.stringify(page.value?.fields)) selected.value.clear()
    page.value = next
    previous.value = trail
    afterLine.value = cursor
    jumpLine.value = ''
  } catch {
    if (current(stamp)) {
      pageError.value = true
      selected.value.clear()
      page.value = null
    }
  } finally {
    if (current(stamp)) loading.value = false
  }
}

async function navigate(direction, cursor) {
  if (busy.value || !page.value || !current(generation)) return
  const trail = [...previous.value]
  if (direction === 'prev') cursor = trail.pop()
  else {
    if (direction === 'next') cursor = page.value.hasMore ? page.value.nextAfterLine : undefined
    trail.push(afterLine.value)
  }
  if (cursor == null || cursor === afterLine.value) return
  const stamp = generation
  await loadPage(cursor, trail)
  await nextTick()
  if (current(stamp)) pageStatus.value?.focus()
}

function jumpToLine() {
  if (Number.isSafeInteger(jumpLine.value) && jumpLine.value >= 1 && jumpLine.value <= page.value?.total) {
    navigate('jump', jumpLine.value - 1)
  }
}

function summary(replayReceiptId, status, data = {}) {
  return { replayReceiptId: replayReceiptId || '—', status, realRunTriggered: Boolean(data.realRunTriggered),
    replayed: data.replayed ?? '—', writtenToTarget: data.writtenToTarget ?? '—', failed: data.failed ?? '—' }
}

const receiptCount = value => Number.isSafeInteger(value) && value >= 0 && value <= 100000 ? value : undefined

// Only automatic terminal receipts can prove row outcomes. Never infer a missing count from the selection.
function withReceiptCounts(receipt, source = receipt) {
  const lines = receipt.selectedLines
  const maxLine = Math.min(props.rowCount ?? 100000, 100000)
  const validLines = lines == null || (lines.length > 0 && lines.length <= 200
    && new Set(lines).size === lines.length && lines.every(line => line <= maxLine))
  if (!validLines || !terminal(receipt.state) || !sameArtifact(receipt) || source.corruptedEnvelope
    || source.manualResolution != null || source.interruption != null) {
    return { ...receipt, writtenToTarget: undefined, failed: undefined }
  }
  // Writes are atomic. A contradiction invalidates only that counter, not its independently proven sibling.
  const written = receiptCount(source.writtenToTarget)
  const failed = receiptCount(source.failed)
  const succeeded = receipt.state === 'SUCCEEDED'
  const validWritten = succeeded ? !lines || written === lines.length : written === 0
  const validFailed = succeeded ? failed === 0 : !lines || failed <= lines.length
  return { ...receipt, writtenToTarget: validWritten ? written : undefined, failed: validFailed ? failed : undefined }
}

function receiptSummary(receipt) {
  const state = terminal(receipt.state) || receipt.state === 'APPLYING' ? receipt.state : 'UNKNOWN'
  return summary(receipt.replayId, state, { ...receipt, replayed: receipt.selectedLines?.length })
}

function setPending(result = null, attempt) {
  const pending = `reject-replay-pending:${props.runId}`
  const unknown = `reject-replay-unknown:${props.runId}`
  localPending.value = result && { ...result, attempt }
  if (result) {
    const applying = result.status === 'APPLYING'
    const snapshot = JSON.stringify(localPending.value)
    sessionStorage.setItem(applying ? pending : unknown, snapshot)
    sessionStorage.removeItem(applying ? unknown : pending)
    return snapshot
  } else {
    sessionStorage.removeItem(unknown)
    sessionStorage.removeItem(pending)
  }
}

function matchesAttempt(receipt, attempt) {
  return !receipt.corruptedEnvelope && !!attempt?.idempotencyKeyHash
    && receipt.idempotencyKeyHash === attempt.idempotencyKeyHash
    && receipt.actorId === attempt.actorId && receipt.artifactId === attempt.artifactId
}

function reconcileReceipts() {
  const prior = localPending.value
  // Legacy entries have only a receipt ID. Never downgrade a keyed attempt to this weaker check.
  const matching = prior && receipts.value.find(r => prior.attempt
    ? matchesAttempt(r, prior.attempt) && (!validReceiptId(prior.replayReceiptId) || r.replayId === prior.replayReceiptId)
    : !r.corruptedEnvelope && r.replayId === prior.replayReceiptId)
  if (matching) {
    if (terminal(matching.state)) setPending()
    else setPending(receiptSummary(matching), prior.attempt)
  }
  const receipt = matching || receipts.value[0]
  latest.value = receipt ? receiptSummary(receipt) : null
}

const validReceiptId = id => typeof id === 'string' && /^[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}$/.test(id)
function validReceipt(receipt) {
  return validReceiptId(receipt?.replayId) && typeof receipt.state === 'string' && receipt.state.length > 0
    && (receipt.parentRunId == null || receipt.parentRunId === props.runId)
    && (receipt.selectedLines == null || (Array.isArray(receipt.selectedLines)
      && receipt.selectedLines.every(line => Number.isSafeInteger(line) && line > 0)))
}

async function loadReceipts() {
  const stamp = generation
  const id = props.runId
  checking.value = true
  receiptError.value = false
  try {
    const stored = sessionStorage.getItem(`reject-replay-pending:${id}`) || sessionStorage.getItem(`reject-replay-unknown:${id}`)
    if (stored) {
      const prior = JSON.parse(stored)
      localPending.value = {
        ...summary(prior.replayReceiptId, prior.status === 'APPLYING' ? 'APPLYING' : 'UNKNOWN'),
        attempt: prior.attempt
      }
    }
    const res = await ecosystemApi.listReplayReceipts(id, controller.signal)
    if (!current(stamp)) return
    const data = res?.data ?? res
    if (!Array.isArray(data?.receipts) || (data.runId != null && data.runId !== id)
      || (data.total != null && data.total !== data.receipts.length) || !data.receipts.every(validReceipt)
      || new Set(data.receipts.map(r => r.replayId)).size !== data.receipts.length) {
      throw new Error('ETL_INVALID_RECEIPT_LIST')
    }
    receipts.value = data.receipts.map(receipt => withReceiptCounts(receipt))
    reconcileReceipts()
  } catch {
    if (current(stamp)) receiptError.value = true
  } finally {
    if (current(stamp)) checking.value = false
  }
}

function refreshAll() {
  if (!props.runId || !props.artifactId || busy.value || !current(generation)) return
  actionError.value = ''
  return Promise.all([loadPage(afterLine.value, previous.value), loadReceipts()])
}

function reportError(err) {
  actionError.value = err?.message || t('common.operationFailed')
  ElMessage.error(actionError.value)
}

async function handleResolveReceipt(targetState) {
  if (!canResolve.value || busy.value || !current(generation)) return
  const stamp = generation
  const replayId = lastReplayResult.value.replayReceiptId
  resolving.value = true
  actionError.value = ''
  try {
    const prompt = await ElMessageBox.prompt(t('ecosystem.resolveReasonPrompt'), t('common.confirm'), {
      inputPlaceholder: t('ecosystem.resolveReasonPlaceholder'),
      inputValidator: value => value?.trim() && value.trim().length <= 500 ? true : t('dfDrawer.reasonRequired'),
      type: 'warning'
    }).catch(() => null)
    const reason = prompt?.value?.trim()
    if (!reason || reason.length > 500 || !current(stamp) || !canResolve.value || lastReplayResult.value.replayReceiptId !== replayId) return
    const res = await ecosystemApi.resolveReplayReceipt(props.runId, replayId, { targetState, reason })
    if (!current(stamp)) return
    const data = res?.data ?? res
    if (data?.replayId !== replayId || data.state !== targetState || (data.parentRunId && data.parentRunId !== props.runId)) {
      throw new Error(t('dfDrawer.receiptError'))
    }
    receipts.value = receipts.value.map(r => r.replayId === replayId ? { ...r, state: data.state } : r)
    reconcileReceipts()
    latest.value = summary(replayId, data.state)
    ElMessage.success(t('dfDrawer.resolved'))
    emit('replayed', summary(replayId, data.state))
  } catch (err) {
    if (current(stamp)) reportError(err)
  } finally {
    if (current(stamp)) resolving.value = false
  }
}

function releaseRejectedAttempt(err, code, sent) {
  const payload = err?.response?.data ?? err?.payload
  const rejected = (typeof code === 'number' && code >= 400 && code < 500 && code !== 408 && code !== 409)
    || (code === 409 && payload?.code === code
      && ['etl.error.ETL_IDEMPOTENCY_CONFLICT', 'etl.error.ETL_REJECT_ARTIFACT_UNAVAILABLE'].includes(payload.messageKey))
  // In-progress/unknown can be another writer *or* this key. Only trust the explicit pre-claim marker for a fresh key.
  const unclaimed = sent.newKey && payload?.code === code && payload?.data?.replayClaimed === false
    && ((code === 503 && payload.messageKey === 'etl.error.ETL_REPLAY_OUTCOME_UNKNOWN')
      || (code === 409 && ['etl.error.ETL_REPLAY_IN_PROGRESS', 'etl.error.ETL_TARGET_BUSY',
        'etl.error.ETL_LEGACY_TARGET_UNRESOLVED'].includes(payload.messageKey)))
  if (!rejected && !unclaimed) return
  // Never release a replacement lock. A declined fresh key must not look like a prior write on the next retry.
  if (sessionStorage.getItem(sent.storageKey) !== sent.idempotencyKey
    || sessionStorage.getItem(`reject-replay-unknown:${props.runId}`) !== sent.snapshot
    || sessionStorage.getItem(`reject-replay-pending:${props.runId}`) !== null) return
  if (unclaimed) sessionStorage.removeItem(sent.storageKey)
  setPending()
}

async function handleReplay() {
  if (!canEdit.value || !current(generation) || !selected.value.size || selected.value.size > 200) return
  attempted.value = true
  actionError.value = ''
  if (drafts.value.some(draft => draft.edits.some(edit => fieldError(draft, edit) || valueError(edit)))) {
    await nextTick()
    content.value?.querySelector('fieldset [aria-invalid="true"]')?.focus()
    return
  }
  const { runId, artifactId } = props
  // Stable field order keeps the same corrections idempotent even after reordering edits.
  const patches = drafts.value.map(draft => ({
    lineNumber: draft.lineNumber,
    fields: Object.fromEntries([...draft.edits].sort((a, b) => a.field < b.field ? -1 : a.field > b.field ? 1 : 0)
      .map(edit => [edit.field, patchValue(edit)]))
  }))
  const stamp = generation
  confirming.value = true
  try {
    await ElMessageBox.confirm(t('dfDrawer.confirm', { count: patches.length, lines: patches.map(p => p.lineNumber).join(', ') }),
      t('common.confirm'), { type: 'warning' })
  } catch {
    return
  } finally {
    if (current(stamp)) confirming.value = false
  }
  if (!current(stamp) || !canEdit.value) return
  replaying.value = true
  let sent = null
  try {
    const actorId = userStore.userInfo.id
    const signature = JSON.stringify([actorId, runId, artifactId, patches])
    const slot = (await sha256(signature)).slice(0, 32)
    const storageKey = `reject-replay:${runId}:${slot}`
    if (!current(stamp) || !eligible.value || blocked.value) return
    const stored = sessionStorage.getItem(storageKey)
    const attempt = { slot, artifactId, actorId, idempotencyKeyHash: stored && await sha256(stored) }
    // Only replace a stored key on an explicit retry after verifying the exact failed receipt.
    const newKey = !stored || receipts.value.some(r => r.state === 'FAILED_KNOWN' && matchesAttempt(r, attempt))
    const idempotencyKey = newKey ? makeIdempotencyKey() : stored
    if (newKey) attempt.idempotencyKeyHash = await sha256(idempotencyKey)
    if (!current(stamp) || !eligible.value || blocked.value) return
    sessionStorage.setItem(storageKey, idempotencyKey)
    // Persist uncertainty before sending: closing the drawer must never enable a second write.
    const pending = summary(null, 'UNKNOWN')
    const snapshot = setPending(pending, attempt)
    sent = { storageKey, idempotencyKey, newKey, snapshot }
    const res = await ecosystemApi.replayRejects(runId, { artifactId, patches }, idempotencyKey)
    if (!current(stamp)) return
    const data = res?.data ?? res ?? {}
    const id = data.replayReceiptId
    const trusted = validReceiptId(id) && (data.parentRunId == null || data.parentRunId === runId)
      && !data.corruptedEnvelope && (data.artifactId == null || data.artifactId === artifactId)
      && (data.actorId == null || data.actorId === actorId)
      && (data.idempotencyKeyHash == null || data.idempotencyKeyHash === attempt.idempotencyKeyHash)
      && ['SUCCEEDED', 'FAILED_KNOWN', 'UNKNOWN', 'APPLYING'].includes(data.status)
    const receipt = trusted && withReceiptCounts({ replayId: id, state: data.status, artifactId, actorId,
      realRunTriggered: data.realRunTriggered, idempotencyKeyHash: attempt.idempotencyKeyHash,
      selectedLines: patches.map(p => p.lineNumber) }, data)
    const result = trusted ? receiptSummary(receipt) : pending
    const status = result.status
    if (trusted) {
      latest.value = result
      if (terminal(status)) setPending()
      else setPending(result, attempt)
      receipts.value = [receipt, ...receipts.value.filter(r => r.replayId !== id)]
    }
    if (status === 'FAILED_KNOWN') {
      ElMessage.error(t('ecosystem.replayFailedKnown'))
    } else if (status === 'SUCCEEDED') {
      selected.value.clear()
      attempted.value = false
      ElMessage.success(t('ecosystem.replaySuccess'))
    } else ElMessage.warning(t(status === 'APPLYING' ? 'dfDrawer.applying' : 'ecosystem.replayUnknown'))
    emit('replayed', result)
  } catch (err) {
    if (!current(stamp)) return
    const status = err?.response?.status ?? err?.code
    const rejected = typeof status === 'number' && status >= 400 && status < 500 && status !== 408
    if (sent) {
      releaseRejectedAttempt(err, status, sent)
      await loadReceipts()
      if (!current(stamp)) return
    }
    if (sent && !rejected) ElMessage.warning(t('ecosystem.replayUnknown'))
    else reportError(err)
  } finally {
    if (current(stamp)) replaying.value = false
  }
}

function invalidate() {
  ++generation
  controller?.abort()
  controller = null
  selected.value.clear()
  page.value = latest.value = localPending.value = null
  receipts.value = []
  previous.value = []
  afterLine.value = 0
  jumpLine.value = actionError.value = ''
  attempted.value = pageError.value = receiptError.value = false
  confirming.value = replaying.value = resolving.value = loading.value = checking.value = false
}

watch(() => [props.visible, props.runId, props.artifactId, props.rowCount, userStore.sessionRevision, userStore.canOperate,
  userStore.userInfo?.id, userStore.userRole], () => {
  invalidate()
  controller = new AbortController()
  refreshAll()
}, { immediate: true })
onBeforeUnmount(invalidate)
</script>

<style scoped>
/* The drawer is teleported to body. Its long run identifier must leave room for Close. */
:global(.reject-replay-drawer.el-drawer) { --el-drawer-padding-primary: clamp(12px, 3vw, 24px); }
:global(.reject-replay-drawer .el-drawer__header) {
  margin: 0;
  padding-block: 12px;
  gap: var(--workbench-space-2);
  border-bottom: 1px solid var(--workbench-border);
}
:global(.reject-replay-drawer .el-drawer__title) { min-width: 0; overflow-wrap: anywhere; line-height: 1.45; }
:global(.reject-replay-drawer .el-drawer__close-btn) { flex: none; padding: 6px; }
.reject-content {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-2);
  color: var(--workbench-text);
  line-height: 1.55;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.reject-toolbar, label { display: flex; flex-wrap: wrap; align-items: center; gap: var(--workbench-space-1); min-width: 0; }
.page-overview > p { flex: 1 1 12rem; font-weight: 600; }
.page-navigation { justify-content: space-between; }
.reject-content .el-button { max-width: 100%; min-height: 34px; height: auto; white-space: normal; line-height: 1.4; margin: 0; }
.reject-content .el-button :deep(span) { min-width: 0; }
.write-button { justify-self: end; }
.reject-content :is(input:not([type=checkbox]), select, button:not(.el-button)) {
  color: var(--workbench-text);
  background: var(--workbench-panel);
  padding: 4px 10px;
  min-width: 0;
  max-width: 100%;
  min-height: 34px;
  border: 1px solid var(--workbench-control-border);
  border-radius: var(--el-border-radius-base);
}
.reject-content button:not(.el-button):enabled:hover, .receipt-history summary:hover {
  border-color: var(--workbench-accent);
  color: var(--workbench-accent);
  background: var(--workbench-accent-soft);
}
.reject-content input[type=number] { width: 7rem; }
.reject-content input[type=checkbox] { flex: none; width: 1rem; height: 1rem; accent-color: var(--workbench-accent); }
.reject-content :is(button:not(.el-button), summary, select, input[type=checkbox], label:has(input[type=checkbox])) { cursor: pointer; }
.reject-content :is(input, select, button:not(.el-button)):disabled { cursor: not-allowed; opacity: .65; }
.reject-content :is(input, select)[aria-invalid="true"] { border-color: var(--el-color-danger); }
.receipt-history summary:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.read-only, .reject-error, .receipt-summary {
  padding: 10px 12px;
  border-radius: var(--el-border-radius-base);
  background: var(--workbench-panel-muted);
}
.reject-error { background: var(--el-color-danger-light-9); color: var(--el-color-danger); }
.receipt-summary { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--workbench-space-1); border-inline-start: 3px solid var(--workbench-control-border); }
.receipt-summary[data-status="SUCCEEDED"] { border-color: var(--el-color-success); }
.receipt-summary[data-status="FAILED_KNOWN"] { border-color: var(--el-color-danger); }
.receipt-summary:is([data-status="UNKNOWN"], [data-status="APPLYING"]) {
  border-color: var(--el-color-warning);
  background: var(--el-color-warning-light-9);
}
.receipt-summary code { justify-self: start; min-width: 0; max-width: 100%; user-select: all; }
.receipt-history, .reject-rows, fieldset { min-width: 0; border: 1px solid var(--workbench-border); border-radius: var(--workbench-radius); }
.receipt-history summary { padding: 8px 12px; font-weight: 600; border-radius: inherit; }
.receipt-history ul { margin: 0; padding: 0; list-style: none; }
.receipt-history li { padding: 10px 12px; border-top: 1px solid var(--workbench-border); }
.receipt-history time { display: block; color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); }
.reject-rows, .receipt-history ul { max-height: clamp(9rem, 44vh, 28rem); overflow: auto; }
.reject-rows { scroll-padding-block-start: 4rem; }
.reject-rows table { table-layout: fixed; width: 100%; border-spacing: 0; font-size: 13px; }
.reject-rows th, .reject-rows td { padding: 10px 12px; vertical-align: top; text-align: start; }
.reject-rows thead th {
  position: sticky;
  inset-block-start: 0;
  background: var(--workbench-panel-muted);
  color: var(--workbench-text-regular);
  font-weight: 600;
}
.reject-rows thead th:first-child { width: 7.25rem; }
.reject-rows thead th:nth-child(2) { width: 24%; }
.reject-rows tbody :is(th, td) { border-top: 1px solid var(--workbench-border); }
.reject-rows tbody th { padding-block: 5px; }
.reject-rows label { min-height: 32px; }
.reject-rows code { white-space: pre-wrap; color: var(--workbench-text-regular); }
.reject-rows tbody tr:hover { background: var(--workbench-panel-muted); }
.reject-rows tbody tr:is(:focus-within, :has(input:checked)) { background: var(--workbench-accent-soft); }
.selection-status { color: var(--workbench-text-regular); }
fieldset { padding: 12px; }
legend { max-width: 100%; padding-inline: 6px; font-weight: 650; color: var(--workbench-accent); }
.reject-edit { margin-bottom: 12px; }
.reject-edit + .reject-edit { border-top: 1px solid var(--workbench-border); padding-top: 12px; }
.reject-edit .reject-error { margin-top: var(--workbench-space-1); }
.edit-controls { align-items: flex-end; gap: 8px 12px; }
.edit-field { display: grid; grid-template-columns: minmax(0, 1fr); gap: 4px; flex: 1 1 12rem; }
.edit-field :is(input, select) { width: 100%; text-overflow: ellipsis; }
.edit-flag { min-height: 34px; flex-wrap: nowrap; }

@media (max-width: 560px) {
  .reject-content { gap: 12px; }
  .page-navigation > .reject-toolbar { flex: 1 0 100%; }
  .page-navigation .el-button { flex: 1 1 7rem; }
  .jump-controls label { flex: 1 1 8rem; }
  .jump-controls input[type=number] { flex: 1 1 5rem; min-width: 5rem; }
  .reject-rows thead th:first-child { width: 5.25rem; }
  .reject-rows :is(th, td) { padding-inline: 6px; }
  .reject-rows label { gap: 4px; }
  .edit-field { flex-basis: 100%; }
  .write-button { justify-self: stretch; }
}
@media (max-height: 480px) {
  :global(.reject-replay-drawer .el-drawer__header) { padding-block: 6px; }
  :global(.reject-replay-drawer .el-drawer__body) { padding-block: 10px; }
  .reject-content { gap: 10px; }
}
</style>
