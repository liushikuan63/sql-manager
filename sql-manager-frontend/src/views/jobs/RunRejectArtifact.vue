<template>
  <section class="reject-artifact" data-testid="reject-artifact" :aria-label="t('jobs.rejectArtifact.title')" :aria-busy="loading || downloading">
    <div class="artifact-heading">
      <h3>{{ t('jobs.rejectArtifact.title') }}</h3>
      <el-button native-type="button" :disabled="!scopeKey || downloading" :loading="loading" data-testid="load-reject-artifact" @click="loadObservation">
        {{ t(loaded ? 'jobs.rejectArtifact.refresh' : 'jobs.rejectArtifact.load') }}
      </el-button>
    </div>
    <p class="field-hint">{{ t('jobs.rejectArtifact.hint') }}</p>
    <p v-if="loading" role="status" class="field-hint">{{ t('jobs.rejectArtifact.loading') }}</p>
    <p v-if="readError" role="alert" class="inline-error">{{ readError }}</p>
    <p v-if="!loaded && !loading && !readError" class="field-hint">{{ t('jobs.rejectArtifact.notLoaded') }}</p>
    <p v-if="loaded && observation.state !== 'available'" role="status" class="field-hint">{{ t(observation.state === 'unavailable' ? 'jobs.rejectArtifact.unavailable' : 'jobs.rejectArtifact.unsupported') }}</p>
    <template v-if="loaded && observation.state === 'available'">
      <div class="artifact-summary">
        <p role="status" class="reject-status" :data-status="observation.status" data-testid="reject-status">{{ statusLabel }}</p>
        <p v-if="observation.status === 'CONFIRMED'" data-testid="reject-count">
          {{ t('jobs.rejectArtifact.size', { rows: observation.artifact.rowCount, size: observation.artifact.sizeBytes }) }}
        </p>
      </div>
      <template v-if="observation.status === 'CONFIRMED'">
        <code class="artifact-id" dir="ltr">{{ observation.artifact.artifactId }}</code>
        <p v-if="observation.artifact.rowCount === 0" class="field-hint">{{ t('jobs.rejectArtifact.empty') }}</p>
        <div class="artifact-actions">
          <el-button native-type="button" :disabled="!scopeKey || loading" :loading="downloading" data-testid="download-reject-artifact" @click="downloadArtifact">
            {{ t('jobs.rejectArtifact.download') }}
          </el-button>
          <el-button ref="drawerOpener" native-type="button" type="primary" plain :disabled="!scopeKey || loading"
            aria-haspopup="dialog" :aria-expanded="replayDrawerVisible" data-testid="open-reject-replay-drawer"
            @click="replayDrawerVisible = true">{{ t('dfDrawer.open') }}</el-button>
        </div>
      </template>
      <p v-else class="field-hint">{{ t(observation.status === 'UNKNOWN' ? 'jobs.rejectArtifact.unknownHint' : 'jobs.rejectArtifact.notPublishedHint') }}</p>
    </template>
    <p v-if="downloading" role="status" class="field-hint">{{ t('jobs.rejectArtifact.downloading') }}</p>
    <p v-if="downloadError" role="alert" class="inline-error">{{ downloadError }}</p>
    <RejectReplayDrawer v-if="replayDrawerVisible && scopeKey && observation.status === 'CONFIRMED'"
      :visible="replayDrawerVisible" :run-id="props.run.id" :artifact-id="observation.artifact.artifactId"
      :row-count="observation.artifact.rowCount" @update:visible="closeDrawer" @replayed="loadObservation" />
  </section>
</template>

<script setup>
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { getEtlRunRejectArtifact, downloadEtlRejectArtifact } from '@/api/etl'
import { readRejectObservation, rejectRunKey } from './runRejectArtifact'
const RejectReplayDrawer = defineAsyncComponent(() => import('./RejectReplayDrawer.vue'))

const props = defineProps({ run: { type: Object, required: true }, flowId: { type: String, required: true }, active: { type: Boolean, default: false } })
const { t } = useI18n()
const user = useUserStore()
const loaded = ref(false)
const observation = shallowRef({ state: 'unavailable' })
const loading = ref(false)
const downloading = ref(false)
const readError = ref('')
const downloadError = ref('')
const replayDrawerVisible = ref(false)
const drawerOpener = ref(null)
let pendingFocus = null
function cancelFocus() {
  pendingFocus = null
  document.removeEventListener('focusin', cancelFocus, true)
}
function restoreFocus() {
  if (!pendingFocus || loading.value) return
  const { opener, key, artifactId } = pendingFocus
  cancelFocus()
  if (activeScope(key) && !replayDrawerVisible.value && opener?.isConnected && opener === drawerOpener.value?.$el
    && artifactId === observation.value.artifact?.artifactId && document.activeElement === document.body) opener.focus()
}
async function closeDrawer() {
  const target = { opener: drawerOpener.value?.$el, key: scopeKey.value, artifactId: observation.value.artifact?.artifactId }
  replayDrawerVisible.value = false
  await nextTick()
  if (!activeScope(target.key) || replayDrawerVisible.value || document.activeElement !== document.body) return
  // A write refreshes the descriptor, temporarily disabling the opener. Any new focus cancels restoration.
  pendingFocus = target
  if (loading.value) document.addEventListener('focusin', cancelFocus, true)
  else restoreFocus()
}
watch(loading, restoreFocus, { flush: 'post' })
const storageRevision = ref(0)
let disposed = false
let readSeq = 0
let downloadSeq = 0
let readController = null
let downloadController = null
const objectUrls = new Map()
const scopeKey = computed(() => {
  // Storage events revoke pending work even for an A→B→A token transition.
  const revision = storageRevision.value
  const runKey = rejectRunKey(props.run, props.flowId)
  return props.active && user.canOperate && user.isIdentityReady && !!user.token
    && user.token === localStorage.getItem('token') && ['ADMIN', 'DBA'].includes(user.userRole) && runKey
    ? JSON.stringify([runKey, user.token, user.sessionRevision, user.userInfo?.id, user.userRole, revision]) : ''
})
const statusLabel = computed(() => t(observation.value.status === 'CONFIRMED' ? 'jobs.rejectArtifact.confirmed'
  : observation.value.status === 'UNKNOWN' ? 'jobs.rejectArtifact.unknown' : 'jobs.rejectArtifact.notPublished'))

function releaseUrl(url) {
  const timer = objectUrls.get(url)
  if (timer !== undefined) window.clearTimeout(timer)
  URL.revokeObjectURL(url)
  objectUrls.delete(url)
}
function invalidateDownload() {
  ++downloadSeq
  downloadController?.abort()
  downloadController = null
  downloading.value = false
  downloadError.value = ''
  for (const url of objectUrls.keys()) releaseUrl(url)
}
function reset() {
  cancelFocus()
  replayDrawerVisible.value = false
  ++readSeq
  readController?.abort()
  readController = null
  invalidateDownload()
  loaded.value = loading.value = false
  observation.value = { state: 'unavailable' }
  readError.value = ''
}
function activeScope(key) {
  return !disposed && !!key && key === scopeKey.value && user.token === localStorage.getItem('token')
}
function failureText(error, download = false) {
  const status = error?.response?.status ?? error?.code
  if (status === 401) return t('jobs.rejectArtifact.errors.auth')
  if (status === 403) return t('jobs.rejectArtifact.errors.forbidden')
  if (status === 404) return t('jobs.rejectArtifact.errors.notFound')
  if (status === 409) return t('jobs.rejectArtifact.errors.unavailable')
  if (status === 503) return t('jobs.rejectArtifact.errors.service')
  return t(download ? 'jobs.rejectArtifact.errors.download' : 'jobs.rejectArtifact.errors.read')
}
async function loadObservation() {
  const key = scopeKey.value
  if (!activeScope(key)) return
  const run = { ...props.run }
  const flowId = props.flowId
  const seq = ++readSeq
  readController?.abort()
  invalidateDownload()
  readController = new AbortController()
  loading.value = true
  readError.value = ''
  const active = () => activeScope(key) && seq === readSeq
  try {
    const result = await getEtlRunRejectArtifact(run.id, { signal: readController.signal })
    if (!active()) return
    const fresh = readRejectObservation(result, run, flowId)
    if (fresh.status !== 'CONFIRMED' || fresh.artifact.artifactId !== observation.value.artifact?.artifactId) {
      replayDrawerVisible.value = false
    }
    observation.value = fresh
    loaded.value = true
  } catch (error) {
    if (active()) readError.value = failureText(error)
  } finally {
    if (active()) loading.value = false
  }
}
async function downloadArtifact() {
  const key = scopeKey.value
  const current = observation.value
  if (!activeScope(key) || loading.value || !loaded.value || current.state !== 'available' || current.status !== 'CONFIRMED') return
  const selected = { ...current.artifact }
  const signature = JSON.stringify(selected)
  const listSeq = readSeq
  const seq = ++downloadSeq
  const runId = props.run.id
  downloadController?.abort()
  downloadController = new AbortController()
  downloading.value = true
  downloadError.value = ''
  const active = () => activeScope(key) && seq === downloadSeq && listSeq === readSeq
    && observation.value.status === 'CONFIRMED' && JSON.stringify(observation.value.artifact) === signature
  try {
    const blob = await downloadEtlRejectArtifact(runId, selected.artifactId, { signal: downloadController.signal })
    if (!active()) return
    if (!(blob instanceof Blob) || blob.type.split(';', 1)[0].trim().toLowerCase() !== 'application/x-ndjson'
      || blob.size !== selected.sizeBytes) throw new Error('ETL_REJECT_ARTIFACT_INVALID_RESPONSE')
    const bytes = await blob.arrayBuffer()
    if (!active()) return
    const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
    if (!active()) return
    const hash = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
    if (hash !== selected.sha256) throw new Error('ETL_REJECT_ARTIFACT_INVALID_RESPONSE')
    const url = URL.createObjectURL(blob)
    objectUrls.set(url, window.setTimeout(() => releaseUrl(url), 60000))
    if (!active()) { releaseUrl(url); return }
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `${selected.artifactId}.ndjson`
    anchor.hidden = true
    try { document.body.appendChild(anchor); anchor.click() } finally { anchor.remove() }
  } catch (error) {
    if (active()) downloadError.value = failureText(error, true)
  } finally {
    if (active()) downloading.value = false
  }
}
function storageChanged(event) {
  if (event.key === 'token' || event.key === null) { ++storageRevision.value; reset() }
}
watch(scopeKey, reset, { flush: 'sync' })
window.addEventListener('storage', storageChanged)
onBeforeUnmount(() => { disposed = true; reset(); window.removeEventListener('storage', storageChanged) })
</script>

<style scoped>
.reject-artifact {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-1);
  min-width: 0;
  margin-block: var(--workbench-space-2);
  padding-block-start: var(--workbench-space-2);
  border-top: 1px solid var(--workbench-border);
  color: var(--workbench-text);
  overflow-wrap: anywhere;
}
.artifact-heading, .artifact-summary, .artifact-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--workbench-space-1);
}
.artifact-heading { justify-content: space-between; }
h3, p { margin: 0; }
h3 { font-size: var(--workbench-font-section); font-weight: 650; line-height: 1.4; }
p { line-height: 1.6; }
.field-hint { color: var(--workbench-text-muted); }
.inline-error { color: var(--el-color-danger); }
.artifact-summary { font-variant-numeric: tabular-nums; font-weight: 600; }
.reject-status {
  padding: 2px 8px;
  font-size: var(--workbench-font-meta);
  color: var(--workbench-text-regular);
  border-radius: var(--el-border-radius-small);
  background: var(--workbench-panel-muted);
}
.reject-status[data-status="CONFIRMED"] { color: var(--el-color-success); background: var(--el-color-success-light-9); }
.reject-status[data-status="UNKNOWN"] { color: var(--el-color-warning); background: var(--el-color-warning-light-9); }
.artifact-id {
  justify-self: start;
  min-width: 0;
  max-width: 100%;
  padding: 6px 8px;
  background: var(--workbench-panel-muted);
  border-radius: var(--el-border-radius-small);
  font-size: 13px;
  line-height: 1.5;
  user-select: all;
}
.reject-artifact .el-button {
  max-width: 100%;
  height: auto;
  min-height: 34px;
  margin: 0;
  white-space: normal;
  line-height: 1.4;
}
.reject-artifact .el-button :deep(span) { min-width: 0; }
.reject-artifact .el-button:focus-visible { scroll-margin-block-start: min(200px, 35vh); }
</style>
