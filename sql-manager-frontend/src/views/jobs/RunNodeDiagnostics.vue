<template>
  <section class="node-diagnostics" data-testid="node-diagnostics" :aria-label="t('jobs.diagnostics.title')">
    <h3>{{ t('jobs.diagnostics.title') }}</h3>
    <p v-if="observation.state !== 'available'" role="status" class="diagnostic-hint">{{ t(observation.state === 'unsupported' ? 'jobs.diagnostics.unsupported' : 'jobs.diagnostics.unavailable') }}</p>
    <template v-else>
      <p class="diagnostic-hint">{{ t('jobs.diagnostics.hint') }}</p>
      <div :ref="observeTableRegion" class="diagnostic-scroll" role="region" :aria-label="t('jobs.diagnostics.counters')" tabindex="0" @focus="scrollTableStartIntoView">
        <table :aria-label="t('jobs.diagnostics.counters')">
          <thead>
            <tr>
              <th scope="col">{{ t('jobs.workspace.node') }}</th>
              <th scope="col">{{ t('jobs.workspace.nodeType') }}</th>
              <th v-for="key in counters" :key="key" scope="col" class="numeric">{{ t(`jobs.diagnostics.${key}`) }}</th>
              <th scope="col">{{ t('jobs.diagnostics.error') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="node in observation.nodes" :key="node.nodeId">
              <th scope="row"><code>{{ node.nodeId }}</code></th>
              <td>{{ node.kind }}</td>
              <td v-for="key in counters" :key="key" class="numeric">{{ node[key] }}</td>
              <td :class="{ 'diagnostic-error': node.error }">{{ node.error ? errorLabel(node.error) : '—' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <details class="diagnostic-events" :open="observation.events.length > 0">
        <summary>{{ t('jobs.diagnostics.events', { count: observation.events.length }) }}</summary>
        <p v-if="!observation.events.length" class="diagnostic-hint">{{ t('jobs.diagnostics.noEvents') }}</p>
        <ol v-else>
          <li v-for="event in observation.events" :key="event.seq">
            <div class="event-row">
              <code v-if="event.nodeId !== null">{{ event.nodeId }}</code>
              <span>{{ errorLabel(event) }}</span>
              <span class="diagnostic-hint">{{ t('jobs.diagnostics.elapsed', { milliseconds: event.elapsedMillis }) }}</span>
            </div>
          </li>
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
.node-diagnostics {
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
.diagnostic-hint { color: var(--workbench-text-muted); }
/* Keep keyboard focus clear of the wrapped designer toolbar on desktop. */
.diagnostic-scroll {
  overflow: auto;
  max-height: clamp(144px, 46vh, 400px);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  scroll-margin-block: 200px 16px;
}
.diagnostic-scroll:focus-visible, summary:focus-visible {
  outline: 2px solid var(--workbench-focus);
  outline-offset: 2px;
}
table { width: 100%; min-width: 750px; border-spacing: 0; text-align: start; font-size: 13px; }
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
  .diagnostic-scroll, .diagnostic-events summary { scroll-margin-block-start: 16px; }
}
tbody th { min-width: 130px; max-width: 220px; font-weight: 550; }
tbody td:last-child { min-width: 128px; }
.numeric { text-align: end; font-variant-numeric: tabular-nums; white-space: nowrap; }
.diagnostic-error { color: var(--el-color-danger); }
.diagnostic-events { font-size: 13px; }
summary {
  padding: 8px 10px;
  color: var(--workbench-text-regular);
  background: var(--workbench-panel-muted);
  border-radius: 7px;
  cursor: pointer;
  font-weight: 600;
  scroll-margin-block-start: 200px;
}
summary:hover { color: var(--workbench-accent); background: var(--workbench-accent-soft); }
summary::marker, li::marker { color: var(--workbench-accent); }
ol { margin: 0; padding-inline-start: 28px; }
li { padding: 8px 0; }
li + li { border-top: 1px solid var(--workbench-border); }
.event-row { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 12px; }
.event-row code { font-weight: 550; }
.event-row .diagnostic-hint { margin-inline-start: auto; font-variant-numeric: tabular-nums; }
.diagnostic-events p { padding: 8px 10px; }
</style>
