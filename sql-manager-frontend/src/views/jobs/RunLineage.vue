<template>
  <section class="run-lineage" data-testid="run-lineage" :aria-label="t('jobs.lineage.title')" :aria-busy="loading">
    <header class="lineage-heading">
      <h3>{{ t('jobs.lineage.title') }}</h3>
      <button type="button" class="lineage-refresh" :disabled="loading" data-testid="run-lineage-refresh" @click="load">
        {{ t('jobs.lineage.refresh') }}
      </button>
    </header>
    <p v-if="loading" role="status" class="field-hint" data-testid="run-lineage-loading">{{ t('jobs.lineage.loading') }}</p>
    <p v-else-if="error" role="alert" class="inline-error" data-testid="run-lineage-error">{{ error }}</p>
    <template v-else-if="observation.state === 'STATIC_DERIVED'">
      <p class="field-hint">{{ t('jobs.lineage.hint') }}</p>
      <div class="lineage-meta">
        <p data-testid="run-lineage-count">{{ t('jobs.lineage.count', { total: observation.total }) }}</p>
        <p v-if="observation.runStatus" data-testid="run-lineage-run-status">
          {{ t('jobs.lineage.runStatus') }}: <strong>{{ runStatusLabel }}</strong>
        </p>
      </div>
      <p v-if="observation.truncated" role="status" class="field-hint" data-testid="run-lineage-truncated">{{ t('jobs.lineage.truncated') }}</p>
      <p v-if="observation.committed === false" class="field-hint" data-testid="run-lineage-not-committed">{{ t('jobs.lineage.notCommitEvidence') }}</p>
      <div v-if="observation.records.length" class="lineage-scroll" role="region" :aria-label="t('jobs.lineage.title')" tabindex="0">
        <table :aria-label="t('jobs.lineage.title')">
          <thead>
            <tr>
              <th scope="col">{{ t('jobs.lineage.fromNode') }}</th>
              <th scope="col">{{ t('jobs.lineage.fromField') }}</th>
              <th scope="col">{{ t('jobs.lineage.toNode') }}</th>
              <th scope="col">{{ t('jobs.lineage.toField') }}</th>
              <th scope="col">{{ t('jobs.lineage.edgeKind') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(record, index) in observation.records" :key="index">
              <td><code>{{ record.fromNode }}</code></td>
              <td><code>{{ record.fromField }}</code></td>
              <td><code>{{ record.toNode }}</code></td>
              <td><code>{{ record.toField }}</code></td>
              <td>{{ edgeKindLabel(record.edgeKind) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="field-hint" data-testid="run-lineage-empty">{{ t('jobs.lineage.empty') }}</p>
    </template>
    <p v-else role="status" class="field-hint" data-testid="run-lineage-unavailable">{{ unavailableText }}</p>
  </section>
</template>

<script setup>
import { computed, onActivated, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getEtlRunLineage } from '@/api/etl'

const props = defineProps({ run: { type: Object, default: null } })
const { t, te } = useI18n()
const loading = ref(false)
const error = ref('')
const observation = shallowRef(unavailableState(null))
let disposed = false
let readSeq = 0

/** A lineage read is optional: an unreachable reader degrades to the unavailable hint, never to invented edges. */
function lineageReader() {
  try {
    return typeof getEtlRunLineage === 'function' ? getEtlRunLineage : null
  } catch {
    return null
  }
}
function unavailableState(reason) {
  return { state: 'UNAVAILABLE', reason: reason === 'PLAN_UNRESOLVABLE' ? 'PLAN_UNRESOLVABLE' : null,
    records: [], total: 0, truncated: false, runStatus: null, committed: null }
}
const identity = value => typeof value === 'string' && value.length > 0 && value.length <= 128

/**
 * Read the read-only lineage payload defensively: arrays and strings only, and
 * anything unexpected becomes the unavailable state instead of a partial table.
 */
function readLineage(value) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return unavailableState(null)
  if (value.state === 'UNAVAILABLE') return unavailableState(value.reason)
  if (value.state !== 'STATIC_DERIVED') return unavailableState(null)
  const records = value.records
  if (!Array.isArray(records) || records.length > 100) return unavailableState(null)
  const total = Number.isSafeInteger(value.total) && value.total >= 0 ? value.total : records.length
  if (!records.length && total > 0) return unavailableState(null)
  const rows = []
  for (const record of records) {
    if (record === null || typeof record !== 'object' || Array.isArray(record)) return unavailableState(null)
    const { fromNode, fromField, toNode, toField, edgeKind } = record
    if (!identity(fromNode) || !identity(fromField) || !identity(toNode) || !identity(toField) || !identity(edgeKind)) {
      return unavailableState(null)
    }
    rows.push({ fromNode, fromField, toNode, toField, edgeKind })
  }
  return { state: 'STATIC_DERIVED', reason: null, records: rows, total,
    truncated: value.truncated === true,
    runStatus: typeof value.runStatus === 'string' && value.runStatus ? value.runStatus : null,
    committed: typeof value.committed === 'boolean' ? value.committed : null }
}

const unavailableText = computed(() => observation.value.reason === 'PLAN_UNRESOLVABLE'
  ? `${t('jobs.lineage.unavailable')} ${t('jobs.lineage.planUnresolvable')}`
  : t('jobs.lineage.unavailable'))
const runStatusLabel = computed(() => {
  const status = observation.value.runStatus
  if (!status) return ''
  return te(`jobs.status.${status}`) ? t(`jobs.status.${status}`) : status
})

function edgeKindLabel(kind) {
  return te(`jobs.lineage.kinds.${kind}`) ? t(`jobs.lineage.kinds.${kind}`) : kind
}

async function load() {
  const runId = props.run?.id
  const reader = lineageReader()
  if (loading.value) return
  if (typeof runId !== 'string' || !runId || !reader) {
    ++readSeq
    observation.value = unavailableState(null)
    error.value = ''
    loading.value = false
    return
  }
  const seq = ++readSeq
  const active = () => !disposed && seq === readSeq
  loading.value = true
  error.value = ''
  try {
    const result = await reader(runId, { direction: 'down', page: 1, pageSize: 100 })
    if (!active()) return
    const wrongRun = result?.runId != null && result.runId !== runId
    const wrongGeneration = result?.executionGeneration != null && props.run?.executionGeneration != null
      && result.executionGeneration !== props.run.executionGeneration
    observation.value = wrongRun || wrongGeneration ? unavailableState(null) : readLineage(result)
  } catch {
    if (!active()) return
    observation.value = unavailableState(null)
    error.value = t('common.loadingFailed')
  } finally {
    if (active()) loading.value = false
  }
}

watch([() => props.run?.id, () => props.run?.executionGeneration, () => props.run?.status], () => {
  if (disposed) return
  observation.value = unavailableState(null)
  error.value = ''
  loading.value = false
  load()
})
onMounted(load)
onActivated(load)
onBeforeUnmount(() => { disposed = true; ++readSeq })
</script>

<style scoped>
.run-lineage {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-1);
  margin-block: var(--workbench-space-2);
  padding-top: var(--workbench-space-2);
  border-top: 1px solid var(--workbench-border);
  overflow-wrap: anywhere;
}
h3 { margin: 0; font-size: var(--workbench-font-section); font-weight: 650; }
p { margin: 0; font-size: 13px; line-height: 1.6; }
.field-hint { color: var(--workbench-text-muted); }
.lineage-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--workbench-space-1);
}
.inline-error { color: var(--el-color-danger); }
.lineage-refresh {
  max-width: 100%;
  min-height: 34px;
  padding: 5px 12px;
  border: 1px solid var(--workbench-control-border);
  border-radius: 7px;
  background: var(--workbench-panel);
  color: var(--workbench-text-regular);
  font-size: 13px;
  font-weight: 550;
  cursor: pointer;
  scroll-margin-block-start: 200px;
}
.lineage-refresh:hover:enabled {
  border-color: var(--workbench-accent);
  background: var(--workbench-accent-soft);
  color: var(--workbench-accent);
}
.lineage-refresh:disabled { cursor: not-allowed; opacity: .6; }
.lineage-meta {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px var(--workbench-space-2);
  font-variant-numeric: tabular-nums;
}
.lineage-meta p:first-child { font-weight: 600; color: var(--workbench-accent); }
.lineage-scroll {
  overflow: auto;
  max-height: clamp(144px, 46vh, 400px);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  scroll-margin-block: 200px 16px;
}
.lineage-scroll:focus-visible, .lineage-refresh:focus-visible {
  outline: 2px solid var(--workbench-focus);
  outline-offset: 2px;
}
table { width: 100%; min-width: 620px; table-layout: fixed; border-spacing: 0; text-align: start; font-size: 13px; }
th, td { padding: 9px 10px; border-bottom: 1px solid var(--workbench-border); text-align: start; vertical-align: top; }
thead th {
  position: sticky;
  top: 0;
  color: var(--workbench-text-regular);
  background: var(--workbench-panel-muted);
  font-weight: 600;
}
tbody tr:last-child > * { border-bottom: 0; }
tbody tr:hover { background: var(--workbench-accent-soft); }
@media (max-width: 1024px) {
  .lineage-scroll, .lineage-refresh { scroll-margin-block-start: 16px; }
}
tr > :nth-child(3) { border-inline-start: 1px solid var(--workbench-border); }
tbody td:last-child { color: var(--workbench-text-regular); font-weight: 550; }
</style>
