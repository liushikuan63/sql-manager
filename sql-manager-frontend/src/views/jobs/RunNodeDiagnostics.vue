<template>
  <section class="node-diagnostics" data-testid="node-diagnostics" :aria-label="t('jobs.diagnostics.title')">
    <h3>{{ t('jobs.diagnostics.title') }}</h3>
    <p v-if="observation.state !== 'available'" role="status" class="diagnostic-hint">{{ t(observation.state === 'unsupported' ? 'jobs.diagnostics.unsupported' : 'jobs.diagnostics.unavailable') }}</p>
    <template v-else>
      <p class="diagnostic-hint">{{ t('jobs.diagnostics.hint') }}</p>
      <div :ref="observeTableRegion" class="diagnostic-scroll" role="region" :aria-label="t('jobs.diagnostics.counters')" tabindex="0" @focus="scrollTableStartIntoView">
        <table :aria-label="t('jobs.diagnostics.counters')">
          <thead><tr><th scope="col">{{ t('jobs.workspace.node') }}</th><th scope="col">{{ t('jobs.workspace.nodeType') }}</th><th v-for="key in counters" :key="key" scope="col" class="numeric">{{ t(`jobs.diagnostics.${key}`) }}</th><th scope="col">{{ t('jobs.diagnostics.error') }}</th></tr></thead>
          <tbody><tr v-for="node in observation.nodes" :key="node.nodeId"><th scope="row"><code>{{ node.nodeId }}</code></th><td>{{ node.kind }}</td><td v-for="key in counters" :key="key" class="numeric">{{ node[key] }}</td><td>{{ node.error ? errorLabel(node.error) : '—' }}</td></tr></tbody>
        </table>
      </div>
      <details class="diagnostic-events" :open="observation.events.length > 0">
        <summary>{{ t('jobs.diagnostics.events', { count: observation.events.length }) }}</summary>
        <p v-if="!observation.events.length" class="diagnostic-hint">{{ t('jobs.diagnostics.noEvents') }}</p>
        <ol v-else>
          <li v-for="event in observation.events" :key="event.seq"><code v-if="event.nodeId !== null">{{ event.nodeId }}</code><span>{{ errorLabel(event) }}</span><span class="diagnostic-hint">{{ t('jobs.diagnostics.elapsed', { milliseconds: event.elapsedMillis }) }}</span></li>
        </ol>
        <p v-if="observation.eventsTruncated" role="status" class="diagnostic-hint">{{ t('jobs.diagnostics.truncated') }}</p>
      </details>
    </template>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { diagnosticCodeKeys, readNodeDiagnostics } from './runNodeDiagnostics'
const props = defineProps({ diagnostics: { type: Object, default: null } })
const { t } = useI18n()
const counters = ['input', 'output', 'dropped', 'rejected']
const observation = computed(() => readNodeDiagnostics(props.diagnostics))
let tableRegion = null
let tableResizeObserver = null
function observeTableRegion(element) {
  if (element === tableRegion) return
  tableResizeObserver?.disconnect()
  tableRegion = element
  if (!element || typeof ResizeObserver === 'undefined') return
  // The responsive sidebar changes the preceding content's height while focus
  // stays in this table. Keep its headers visible after each resulting reflow.
  tableResizeObserver = new ResizeObserver(() => {
    if (element === element.ownerDocument.activeElement) revealTableStart(element)
  })
  tableResizeObserver.observe(element)
}
function revealTableStart(element) {
  element.scrollIntoView({ block: 'start', inline: 'nearest' })
}
function scrollTableStartIntoView(event) {
  revealTableStart(event.currentTarget)
}
function errorLabel(error) {
  const parts = [t(`jobs.diagnostics.codes.${diagnosticCodeKeys[error.code]}`)]
  if (error.ruleIndex !== null) parts.push(t('jobs.diagnostics.rule', { index: error.ruleIndex }))
  if (error.fieldIndex !== null) parts.push(t('jobs.diagnostics.field', { index: error.fieldIndex }))
  return parts.join(' · ')
}
</script>

<style scoped>
.node-diagnostics { min-width: 0; margin-block: 20px; }
h3 { margin: 0 0 8px; font-size: var(--workbench-font-section); }
.diagnostic-hint { color: var(--workbench-text-muted); line-height: 1.6; overflow-wrap: anywhere; }
/* Keep the column headers below the wrapped sticky toolbar when keyboard focus scrolls this region into view. */
.diagnostic-scroll { max-width: 100%; overflow-x: auto; border: 1px solid var(--workbench-border); border-radius: 4px; scroll-margin-block-start: 200px; scroll-margin-block-end: 16px; }
.diagnostic-scroll:focus-visible, summary:focus-visible { outline: 2px solid var(--workbench-accent); outline-offset: 2px; }
table { width: 100%; min-width: 750px; border-collapse: collapse; font-size: 12px; }
th, td { padding: 10px 12px; text-align: start; border-bottom: 1px solid var(--workbench-border); overflow-wrap: anywhere; }
thead th { font-weight: 500; color: var(--workbench-text-muted); background: var(--workbench-panel-muted); }
tbody th { font-weight: 400; min-width: 130px; max-width: 220px; }
tbody tr:last-child th, tbody tr:last-child td { border-bottom: 0; }
.numeric { text-align: end; font-variant-numeric: tabular-nums; min-width: 60px; }
.diagnostic-events { margin-top: 12px; }
summary { cursor: pointer; }
ol { margin: 8px 0; padding-inline-start: 24px; }
li { padding: 4px 0; overflow-wrap: anywhere; }
li > * + * { margin-inline-start: 10px; }
</style>
