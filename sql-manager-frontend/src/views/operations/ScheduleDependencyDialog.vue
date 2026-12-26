<template>
  <el-dialog
    class="workbench-form-dialog"
    v-model="visible" :title="t('schedules.dependencies.title')" width="min(560px, 94vw)"
    :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving"
    destroy-on-close
  >
    <p v-if="target" class="target"><strong>{{ target.name }}</strong><code>{{ target.id }}</code></p>
    <p v-if="loading" role="status">{{ t('dfSchedule.loading') }}</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <template v-if="preview">
      <p v-if="edge" class="dependency-edge">
        <strong>{{ edge.add ? t('observability.addEdge') : t('observability.removeEdge') }}</strong>
        <span>{{ edge.name }} → {{ target.name }}</span>
      </p>
      <el-form v-else class="dependencies-form" label-position="top" @submit.prevent>
        <el-form-item :label="t('schedules.dependencies.upstreamLabel')">
          <el-select
            v-model="selected" multiple filterable fit-input-width :disabled="saving" :multiple-limit="32"
            style="width: 100%" :placeholder="t('schedules.dependencies.placeholder')"
          >
            <el-option v-for="item in options" :key="item.id" class="schedule-option" :label="item.label" :value="item.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <p class="dependency-impact" data-testid="deps-impact" aria-live="polite">
        <strong>{{ t('dfSchedule.impact', { affected, frozen: preview.impact.frozen }) }}</strong>
        <span>{{ removing ? t('dfSchedule.removing') : t('dfSchedule.noRemoval') }}</span>
      </p>
      <fieldset v-if="affected" :disabled="saving">
        <legend>{{ t('dfSchedule.action') }}</legend>
        <label><input v-model="action" type="radio" name="slot-action" value="PAUSE" />{{ t('dfSchedule.pause') }}</label>
        <label><input v-model="action" type="radio" name="slot-action" value="CANCEL" />{{ t('dfSchedule.cancel') }}</label>
        <label>
          <input v-model="action" type="radio" name="slot-action" value="RELEASE" :disabled="!preview.enabled" />
          {{ t('dfSchedule.release', { count: releaseCount, remaining: affected - releaseCount }) }}
        </label>
        <p v-if="!preview.enabled" class="disabled-hint">{{ t('dfSchedule.disabled') }}</p>
        <label v-if="action !== 'PAUSE'" class="confirmation">
          <input v-model="confirmed" type="checkbox" data-testid="deps-confirm" />
          {{ action === 'CANCEL' ? t('dfSchedule.ackCancel', { count: affected }) : t('dfSchedule.ackRelease', { count: releaseCount }) }}
        </label>
      </fieldset>
    </template>
    <template #footer>
      <div class="dependency-actions">
        <el-button :disabled="saving" @click="visible = false">{{ t('common.cancel') }}</el-button>
        <el-button v-if="error" :disabled="loading || saving" data-testid="reload-deps-btn" @click="reload">{{ t('common.refresh') }}</el-button>
        <el-button :type="action === 'CANCEL' ? 'danger' : 'primary'" :disabled="!canSave" :loading="saving" data-testid="save-deps-btn" @click="save">
          {{ t('common.save') }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { getScheduleDependencies } from '@/api/schedule'
import { isSchedulePreview, matchesScheduleDecision, saveScheduleDecision } from '@/api/scheduleDecision'

const props = defineProps({ schedules: { type: Array, required: true } })
const emit = defineEmits(['saved'])
const { t } = useI18n()
const user = useUserStore()
const visible = ref(false)
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const target = ref(null)
const edge = ref(null)
const preview = ref(null)
const selected = ref([])
const action = ref('PAUSE')
const confirmed = ref(false)
let revision = 0

const options = computed(() => {
  const labels = new Map(props.schedules.filter(item => item.id !== target.value?.id)
    .map(item => [item.id, `${item.name} (${item.flowName || item.flowId})`]))
  // Preserve and allow removal of existing upstream ids not in the loaded list page.
  for (const id of preview.value?.upstream || []) if (!labels.has(id)) labels.set(id, id)
  return Array.from(labels, ([id, label]) => ({ id, label }))
})
const removing = computed(() => preview.value?.upstream.some(id => !selected.value.includes(id)))
const affected = computed(() => removing.value ? preview.value.impact.ordinary : preview.value?.impact.paused || 0)
const releaseCount = computed(() => Math.min(affected.value, preview.value?.impact.releaseLimit || 0))
const canSave = computed(() => visible.value && user.canOperate && !!preview.value && !loading.value && !saving.value
  && (action.value === 'PAUSE' || (affected.value > 0 && confirmed.value
    && (action.value === 'CANCEL' || (action.value === 'RELEASE' && preview.value.enabled)))))

watch(selected, () => { action.value = 'PAUSE'; confirmed.value = false }, { deep: true, flush: 'sync' })
watch(action, () => { confirmed.value = false }, { flush: 'sync' })
watch(() => [user.canOperate, user.sessionRevision, user.token], () => { visible.value = false }, { flush: 'sync' })
watch(visible, open => {
  if (open) return
  revision++
  preview.value = null
  selected.value = []
  target.value = null
  edge.value = null
  error.value = ''
  loading.value = saving.value = false
}, { flush: 'sync' })
onBeforeUnmount(() => { revision++ })

function open(schedule, edit = null) {
  if (!user.canOperate || saving.value || !schedule?.id) return
  target.value = { id: schedule.id, name: schedule.name }
  edge.value = edit
  visible.value = true
  reload()
}
defineExpose({ open })

async function reload() {
  if (!visible.value || !user.canOperate || saving.value) return
  const current = ++revision
  const id = target.value.id
  loading.value = true
  preview.value = null
  selected.value = []
  error.value = ''
  try {
    const result = await getScheduleDependencies(id)
    if (current !== revision) return
    if (!isSchedulePreview(result, id)) throw new Error(t('schedules.invalidResponse'))
    const ids = new Set(result.upstream)
    if (edge.value) {
      if (edge.value.add === ids.has(edge.value.id)) throw new Error(t('dfSchedule.edgeChanged'))
      if (edge.value.add) ids.add(edge.value.id)
      else ids.delete(edge.value.id)
    }
    preview.value = result
    selected.value = Array.from(ids)
  } catch (failure) {
    if (current === revision) error.value = failure?.message || t('common.loadingFailed')
  } finally {
    if (current === revision) loading.value = false
  }
}

async function save() {
  if (!canSave.value) return
  const current = ++revision
  const before = preview.value
  const upstream = [...selected.value]
  const choice = action.value
  const count = affected.value
  saving.value = true
  error.value = ''
  try {
    const result = await saveScheduleDecision(before.scheduleId, upstream, choice, before.dependencyVersion)
    if (current !== revision) return
    if (!matchesScheduleDecision(result, before, upstream, choice, count)) throw new Error(t('dfSchedule.unknown'))
    emit('saved', { ...result.decision, name: target.value.name })
    visible.value = false
  } catch (failure) {
    if (current !== revision) return
    // A lost response can mean the decision already committed. Require a new preview and consent.
    preview.value = null
    selected.value = []
    const status = failure?.response?.status ?? failure?.code
    if (status === 409) error.value = t('dfSchedule.stale')
    else if (status === 422) error.value = failure?.message || t('schedules.dependencies.saveFailed')
    else error.value = t('dfSchedule.unknown')
  } finally {
    if (current === revision) saving.value = false
  }
}
</script>

<style scoped>
.target, .dependency-edge, .dependency-impact {
  display: grid;
  gap: 4px;
  overflow-wrap: anywhere;
  line-height: 1.55;
}
.target, .dependency-edge { margin-bottom: var(--workbench-space-2); }
.target strong, .dependency-edge strong, .dependency-impact strong, legend {
  color: var(--workbench-text);
  font-weight: 600;
}
.target code {
  color: var(--workbench-text-muted);
  font: var(--workbench-font-meta)/1.5 'IBM Plex Mono', 'Cascadia Code', Consolas, monospace;
  user-select: all;
}
.error, .dependency-impact {
  padding: 12px;
  border-radius: var(--workbench-radius);
  background: var(--workbench-accent-soft);
  color: var(--workbench-text-regular);
}
.error { overflow-wrap: anywhere; color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.dependencies-form :deep(.el-form-item__label) {
  height: auto;
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.schedule-option {
  height: auto;
  padding-block: var(--workbench-space-1);
  line-height: 1.5;
  white-space: normal;
  overflow-wrap: anywhere;
}
fieldset {
  margin-top: var(--workbench-space-2);
  min-width: 0;
  padding: var(--workbench-space-1);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
}
legend { max-width: 100%; padding: 0 4px; line-height: 1.5; overflow-wrap: anywhere; }
label {
  display: flex;
  align-items: flex-start;
  gap: var(--workbench-space-1);
  padding: var(--workbench-space-1);
  line-height: 1.55;
  border-radius: var(--el-border-radius-base);
  cursor: pointer;
}
label:has(:checked) { background: var(--workbench-panel-muted); color: var(--workbench-text); }
label:has(:disabled) { color: var(--workbench-text-muted); cursor: not-allowed; }
input { flex: none; width: 16px; height: 16px; margin-top: 3px; accent-color: var(--workbench-accent); }
.disabled-hint { color: var(--el-color-warning); padding-inline: var(--workbench-space-1); }
.confirmation {
  margin-top: var(--workbench-space-1);
  font-weight: 600;
  border: 1px solid var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning);
}
.dependency-actions { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: var(--workbench-space-1); }
.dependency-actions .el-button { margin: 0; }
</style>
