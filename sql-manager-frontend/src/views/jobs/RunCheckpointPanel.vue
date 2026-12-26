<template>
  <section v-if="observation.state !== 'absent'" class="run-checkpoint" data-testid="run-checkpoint"
           :aria-label="t('jobs.checkpoint.title')" :aria-busy="loading">
    <h3>{{ t('jobs.checkpoint.title') }}</h3>
    <p v-if="observation.state === 'unavailable'" role="status" class="field-hint">{{ t('jobs.checkpoint.unavailable') }}</p>
    <template v-else>
      <p class="field-hint">{{ t('jobs.checkpoint.hint') }}</p>
      <p v-if="!observation.loaded && !observation.committed" role="status" class="field-hint" data-testid="checkpoint-empty">
        {{ t('jobs.checkpoint.empty') }}
      </p>
      <dl v-if="observation.committed" data-testid="checkpoint-committed">
        <div class="checkpoint-cursor">
          <dt>{{ t('jobs.checkpoint.cursor') }}</dt>
          <dd><code>{{ checkpointCursorText(observation.committed) }}</code></dd>
        </div>
        <div>
          <dt>{{ t('jobs.checkpoint.committedRun') }}</dt>
          <dd><code>{{ observation.committed.committedRunId }}</code></dd>
        </div>
        <div>
          <dt>{{ t('jobs.checkpoint.committedAt') }}</dt>
          <dd>{{ observation.committed.committedAt }}</dd>
        </div>
        <div>
          <dt>{{ t('jobs.checkpoint.generation') }}</dt>
          <dd>{{ observation.committed.committedGeneration }}</dd>
        </div>
        <div>
          <dt>{{ t('jobs.checkpoint.stateVersion') }}</dt>
          <dd>{{ observation.committed.stateVersion }}</dd>
        </div>
      </dl>
      <p v-else-if="observation.loaded" class="field-hint" data-testid="checkpoint-loaded">
        {{ t('jobs.checkpoint.loadedOnly') }}
      </p>
    </template>
  </section>
</template>

<script setup>
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getEtlRunCheckpoint } from '@/api/etl'
import { checkpointCursorText, readCheckpointObservation } from './runCheckpoint'

const props = defineProps({ run: { type: Object, required: true }, active: { type: Boolean, default: false } })
const { t } = useI18n()
const observation = shallowRef({ state: 'absent' })
const loading = ref(false)
let disposed = false
let seq = 0
let controller = null

function reset() {
  ++seq
  controller?.abort()
  controller = null
  loading.value = false
  observation.value = { state: 'absent' }
}

async function load() {
  if (disposed || !props.active || !props.run?.id) return
  const runId = props.run.id
  const current = ++seq
  controller?.abort()
  controller = new AbortController()
  loading.value = true
  try {
    const result = await getEtlRunCheckpoint(runId, { signal: controller.signal })
    if (disposed || current !== seq || props.run?.id !== runId) return
    // request() unwraps Result.data, while the checkpoint parser expects the envelope.
    observation.value = readCheckpointObservation(typeof result?.watermark === 'boolean' ? { data: result } : result)
  } catch (error) {
    if (disposed || current !== seq) return
    if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') return
    observation.value = { state: 'unavailable' }
  } finally {
    if (!disposed && current === seq) loading.value = false
  }
}

watch(() => [props.active, props.run?.id, props.run?.status], () => {
  reset()
  if (props.active) load()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  reset()
})
</script>

<style scoped>
.run-checkpoint {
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
.run-checkpoint { container-type: inline-size; }
dl {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px var(--workbench-space-2);
  padding: 12px;
  margin: 0;
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel-muted);
  font-variant-numeric: tabular-nums;
}
dt { color: var(--workbench-text-regular); font-size: var(--workbench-font-meta); }
dd { margin: 3px 0 0; font-size: 13px; }
.checkpoint-cursor { grid-column: 1 / -1; }
.checkpoint-cursor code { font-weight: 600; white-space: pre-wrap; }
@container (min-width: 420px) {
  dl { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@container (min-width: 850px) {
  dl { grid-template-columns: 2fr 1.5fr 1fr 1fr; }
}
</style>
