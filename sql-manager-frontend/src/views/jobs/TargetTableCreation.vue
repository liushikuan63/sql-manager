<template>
  <section class="creation" :aria-label="t('dfTableCreation.strategy')">
    <label class="field">{{ t('dfTableCreation.strategy') }}
      <select :value="mode" :disabled="disabled" data-testid="table-creation-mode" @change="changeMode($event.target.value)">
        <option value="EXISTING">{{ t('dfTableCreation.existing') }}</option>
        <option value="BEFORE_PUBLISH">{{ t('dfTableCreation.beforePublish') }}</option>
        <option value="ON_RUN">{{ t('dfTableCreation.onRun') }}</option>
      </select>
    </label>
    <template v-if="mode !== 'EXISTING'">
      <p>{{ t(mode === 'ON_RUN' ? 'dfTableCreation.runHint' : 'dfTableCreation.manualHint') }}</p>
      <label class="field">{{ t('dfTableCreation.keys') }}
        <input v-model="keyText" data-testid="table-primary-keys" :disabled="disabled" autocomplete="off" spellcheck="false"
          :aria-invalid="issue === 'dfTableCreation.keysInvalid'" :aria-describedby="helpId">
      </label>
      <div :id="helpId">
        <p>{{ t('dfTableCreation.keysHint') }}</p>
        <p v-if="issue" class="warning" role="status">{{ t(issue) }}</p>
      </div>
      <div v-if="names.length" class="choices" role="group" :aria-label="t('dfTableCreation.keys')">
        <button v-for="name in names" :key="name" type="button" :aria-pressed="keys.includes(name)"
          :disabled="disabled || (!keys.includes(name) && keys.length >= 16)" @click="toggleKey(name)">
          {{ keys.includes(name) ? `${keys.indexOf(name) + 1}. ` : '' }}{{ name }}
        </button>
      </div>
      <template v-if="actions?.canOperate">
        <p v-if="!actions.ready && !status?.pending">{{ t(actions.environmentCode ? 'dfTableCreation.saveFirst' : 'dfTableCreation.needEnvironment') }}</p>
        <button type="button" data-testid="table-preview" :aria-busy="!!status?.pending" :disabled="!canPreview" @click="preview">
          {{ t(status?.pending ? 'dfTableCreation.pending' : 'dfTableCreation.preview') }}
        </button>
        <p v-if="status?.error" role="alert" class="warning" data-testid="table-error">{{ status.error }}</p>
        <p v-if="status?.created" role="status" data-testid="table-created">{{ t('dfTableCreation.created', { target }) }}</p>
        <div v-if="plan" class="plan">
          <strong>{{ actions.environmentCode }} · {{ plan.dialect }} · {{ target }}</strong>
          <p>{{ t('dfTableCreation.keys') }}: <code>{{ plan.primaryKeys.join(', ') }}</code></p>
          <p v-if="plan.exists" role="status" data-testid="table-exists">{{ t('dfTableCreation.exists') }}</p>
          <pre v-if="plan.ddl" data-testid="table-ddl" role="region" tabindex="0" :aria-label="t('dfTableCreation.preview')">{{ plan.ddl }}</pre>
          <details>
            <summary>{{ t('dfTableCreation.columns', { count: plan.columns.length }) }}</summary>
            <ul tabindex="0" :aria-label="t('dfTableCreation.columns', { count: plan.columns.length })">
              <li v-for="column in plan.columns" :key="column.name">
                <code>{{ column.name }} · {{ column.type }}</code> · {{ t(column.nullable ? 'jobs.file.nullableYes' : 'jobs.file.nullableNo') }}
              </li>
            </ul>
          </details>
          <template v-if="!plan.exists && mode === 'BEFORE_PUBLISH'">
            <label class="ack"><input v-model="acknowledged" type="checkbox" data-testid="table-ack" :disabled="!canPreview">
              {{ t('dfTableCreation.ack', { target }) }}
            </label>
            <button type="button" class="confirm" data-testid="table-create" :disabled="!canPreview || !acknowledged"
              @click="actions.create(nodeId, plan, acknowledged)">{{ t('dfTableCreation.create') }}</button>
          </template>
        </div>
      </template>
    </template>
  </section>
</template>

<script setup>
import { computed, getCurrentInstance, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { tableCreationError } from './tableCreation'

const props = defineProps({
  config: { type: Object, required: true },
  nodeId: { type: String, required: true },
  fields: { type: Array, default: () => [] },
  actions: { type: Object, default: null },
  dialect: { type: String, default: '' },
  active: Boolean,
  disabled: Boolean
})
const emit = defineEmits(['change'])
const { t } = useI18n()
const helpId = `table-key-help-${getCurrentInstance().uid}`
const mode = computed(() => props.config.tableCreation?.mode || 'EXISTING')
const keys = computed(() => props.config.tableCreation?.primaryKeys || [])
const names = computed(() => [...new Set(props.fields.filter(Boolean))])
const issue = computed(() => tableCreationError(props.config, props.dialect))
const target = computed(() => `${props.config.schema}.${props.config.table}`)
const status = computed(() => props.active && props.actions?.state?.nodeId === props.nodeId ? props.actions.state : null)
const plan = computed(() => status.value?.plan)
const canPreview = computed(() => props.active && !props.disabled && !issue.value && props.actions?.ready && !status.value?.pending)
const acknowledged = ref(false)
watch(plan, () => { acknowledged.value = false }, { flush: 'sync' })
function clear() { props.actions?.clear() }
watch([() => props.active, () => props.nodeId], clear, { flush: 'sync' })
onBeforeUnmount(clear)
function changeMode(value) {
  if (props.disabled || mode.value === value) return
  emit('change', value === 'EXISTING' ? null : { mode: value, primaryKeys: [...keys.value] })
}
function updateKeys(primaryKeys) {
  if (!props.disabled) emit('change', { mode: mode.value, primaryKeys })
}
const keyText = computed({
  get: () => keys.value.join(','),
  set: value => updateKeys(value ? value.split(/[,，]/).map(name => name.trim()) : [])
})
function toggleKey(name) {
  const selected = keys.value.filter(Boolean)
  updateKeys(selected.includes(name) ? selected.filter(key => key !== name) : [...selected, name])
}
function preview() {
  if (canPreview.value) void props.actions.preview(props.nodeId)
}
</script>

<style scoped>
.creation {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  justify-items: start;
  gap: var(--workbench-space-1);
  min-width: 0;
  margin-block: var(--workbench-space-2);
  padding: var(--workbench-space-2);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel-muted);
  color: var(--workbench-text-regular);
  font-size: var(--workbench-font-body);
  line-height: 1.55;
  overflow-wrap: anywhere;
}
.creation > *, .plan > * { min-width: 0; max-width: 100%; }
.field, .plan { display: grid; gap: 6px; width: 100%; grid-template-columns: minmax(0, 1fr); }
.field, .plan strong { color: var(--workbench-text); font-weight: 600; }
.plan { gap: var(--workbench-space-1); padding-top: 12px; border-top: 1px solid var(--workbench-border); }
.field select, .field input, button {
  min-height: 36px;
  max-width: 100%;
  min-width: 0;
  padding: 6px 10px;
  border: 1px solid var(--workbench-control-border);
  border-radius: var(--el-border-radius-base);
  background: var(--workbench-panel);
  color: inherit;
  font: inherit;
  font-weight: 400;
}
.field select { text-overflow: ellipsis; }
.field input[aria-invalid=true] { border-color: var(--el-color-danger); }
button, summary { width: fit-content; max-width: 100%; cursor: pointer; overflow-wrap: anywhere; }
summary { padding-block: 6px; font-weight: 500; }
summary:hover { text-decoration: underline; text-underline-offset: 3px; }
button { color: var(--workbench-accent); font-weight: 500; }
button:enabled:hover { border-color: var(--workbench-accent); box-shadow: 0 0 0 2px var(--workbench-accent-soft); }
button[aria-pressed=true], .confirm {
  border-color: var(--workbench-accent);
  background: var(--workbench-accent);
  color: var(--workbench-on-accent);
  font-weight: 600;
}
:disabled { opacity: .65; cursor: not-allowed; }
:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.choices { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); max-height: 10rem; overflow-y: auto; padding: 4px; scroll-padding: 4px; }
.ack { display: flex; align-items: flex-start; gap: var(--workbench-space-1); margin-block: 4px; cursor: pointer; }
.ack input { flex: none; width: 1rem; height: 1rem; margin: 3px 0 0; accent-color: var(--workbench-accent); }
p, pre, ul { margin: 0; font-size: 13px; }
.warning { color: var(--el-color-danger); }
code, pre { font-family: var(--workbench-font-mono, monospace); }
pre, ul {
  max-height: min(36dvh, 16rem);
  overflow: auto;
  border: 1px solid var(--workbench-border);
  border-radius: var(--el-border-radius-base);
  background: var(--workbench-panel);
  color: var(--workbench-text);
}
pre { padding: 12px; white-space: pre-wrap; tab-size: 2; }
ul { padding-inline-start: 2rem; }
li { padding: 6px 8px; }
li + li { border-top: 1px solid var(--workbench-border); }
@media (max-width: 480px) {
  .creation { padding: var(--workbench-space-1); }
  .creation > button, .confirm { width: 100%; }
}
</style>
