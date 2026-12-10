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
        <dt>{{ t('jobs.checkpoint.cursor') }}</dt>
        <dd><code>{{ checkpointCursorText(observation.committed) }}</code></dd>
        <dt>{{ t('jobs.checkpoint.committedRun') }}</dt>
        <dd><code>{{ observation.committed.committedRunId }}</code></dd>
        <dt>{{ t('jobs.checkpoint.committedAt') }}</dt>
        <dd>{{ observation.committed.committedAt }}</dd>
        <dt>{{ t('jobs.checkpoint.generation') }}</dt>
        <dd>{{ observation.committed.committedGeneration }}</dd>
        <dt>{{ t('jobs.checkpoint.stateVersion') }}</dt>
        <dd>{{ observation.committed.stateVersion }}</dd>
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
    observation.value = readCheckpointObservation(result)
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
.run-checkpoint { display: grid; justify-items: start; min-width: 0; gap: var(--workbench-space-1); margin-block: var(--workbench-space-2); }
h3, p, dl, dd { margin: 0; }
h3 { font-size: var(--workbench-font-section); }
p, dd { line-height: 1.6; overflow-wrap: anywhere; }
.field-hint { color: var(--workbench-text-muted); }
dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 4px 16px; max-width: 100%; }
dt { color: var(--workbench-text-muted); }
dd code { overflow-wrap: anywhere; }
</style>
