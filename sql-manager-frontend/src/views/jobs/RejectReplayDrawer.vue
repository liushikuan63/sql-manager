<template>
  <el-drawer
    :model-value="visible"
    :title="t('ecosystem.rejectDrawerTitle', { runId })"
    size="64%"
    data-testid="reject-replay-drawer"
    @close="$emit('update:visible', false)"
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
        :disabled="rows.length === 0"
        data-testid="reject-replay-btn"
        @click="handleReplay"
      >
        {{ t('ecosystem.replaySelected') }}
      </el-button>
      <el-button size="small" :loading="loading" @click="loadRejects">
        {{ t('common.refresh') }}
      </el-button>
    </div>

    <el-alert
      v-if="lastReplayResult"
      type="success"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="t('ecosystem.replaySummary', lastReplayResult)"
    />

    <el-table v-loading="loading" :data="rows" size="small" border max-height="460">
      <el-table-column prop="lineNumber" :label="t('ecosystem.lineNo')" width="80" />
      <el-table-column prop="reason" :label="t('ecosystem.reason')" width="180" show-overflow-tooltip />
      <el-table-column :label="t('ecosystem.payload')">
        <template #default="scope">
          <code class="payload-code">{{ JSON.stringify(scope?.row?.payload || scope?.row || {}) }}</code>
        </template>
      </el-table-column>
    </el-table>
  </el-drawer>
</template>

<script setup>
import { ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { ecosystemApi } from '@/api/ecosystem'

const props = defineProps({
  visible: { type: Boolean, default: false },
  runId: { type: [String, Number], default: '' }
})
const emit = defineEmits(['update:visible', 'replayed'])
const { t } = useI18n()

const loading = ref(false)
const replaying = ref(false)
const rows = ref([])
const overrideKey = ref('')
const overrideValue = ref('')
const lastReplayResult = ref(null)

async function loadRejects() {
  if (!props.runId) return
  loading.value = true
  try {
    const res = await ecosystemApi.listRejects(props.runId, { limit: 200 })
    rows.value = res?.data?.records || res?.records || []
  } catch (err) {
    ElMessage.error(err?.message || t('ecosystem.loadFailed'))
  } finally {
    loading.value = false
  }
}

async function handleReplay() {
  if (!props.runId) return
  replaying.value = true
  try {
    const overrides = overrideKey.value.trim()
      ? { [overrideKey.value.trim()]: overrideValue.value }
      : {}
    const res = await ecosystemApi.replayRejects(props.runId, { overrides })
    const summary = res?.data || res || {}
    lastReplayResult.value = {
      replayRunId: summary.replayRunId || '-',
      replayed: summary.replayed ?? rows.value.length,
      failed: summary.failed ?? 0
    }
    ElMessage.success(t('ecosystem.replaySuccess'))
    emit('replayed', lastReplayResult.value)
  } catch (err) {
    ElMessage.error(err?.message || t('common.operationFailed'))
  } finally {
    replaying.value = false
  }
}

watch(
  () => [props.visible, props.runId],
  ([vis, id]) => {
    if (vis && id) {
      lastReplayResult.value = null
      loadRejects()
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
.payload-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  word-break: break-all;
}
</style>
