<template>
  <el-card shadow="never" class="file-dag-editor" data-testid="file-dag-editor">
    <template #header>
      <div class="dag-heading">
        <h2>{{ t('jobs.dag.title') }}</h2>
        <div class="dag-history" role="group" :aria-label="t('jobs.dag.history')">
          <el-button :disabled="disabled || !canUndo" data-testid="dag-undo" @click="undo">{{ t('jobs.dag.undo') }}</el-button>
          <el-button :disabled="disabled || !canRedo" data-testid="dag-redo" @click="redo">{{ t('jobs.dag.redo') }}</el-button>
        </div>
      </div>
    </template>
    <div class="dag-overview">
      <dl class="dag-counts" data-testid="dag-counts">
        <div><dt>{{ t('jobs.dag.nodeCount') }}</dt><dd>{{ definition.nodes.length }}<span> / 32</span></dd></div>
        <div><dt>{{ t('jobs.dag.edgeCount') }}</dt><dd>{{ definition.edges.length }}<span> / 64</span></dd></div>
        <div><dt>{{ t('jobs.dag.sourceCount') }}</dt><dd>{{ sourceCount }}<span> / 8</span></dd></div>
      </dl>
      <p class="dag-status" :class="{ invalid: !editorValid }" role="status" data-testid="dag-status">{{ t(editorValid ? 'jobs.dag.topologyValid' : 'jobs.dag.needsAttention') }}</p>
    </div>
    <p v-if="!topologyValid" class="dag-error" role="alert" data-testid="dag-topology-error">{{ t('jobs.dag.invalidTopology') }}</p>
    <div class="dag-workspace">
    <div class="dag-canvas-stack">
      <VisualFlowCanvas
        :nodes="canvasNodes"
        :edges="definition.edges"
        :selected-id="selectedId"
        :interactive="true"
        :readonly="disabled"
        height="360px"
        @select="selectedId = $event"
        @connect="connectEdge"
        @remove-edge="removeEdgeById"
      />
      <details class="dag-a11y-diagram">
        <summary>{{ t('jobs.dag.diagram') }}</summary>
        <div class="dag-canvas" tabindex="0" role="region" :aria-label="t('jobs.dag.diagram')">
          <svg :width="layout.width" :height="layout.height" :viewBox="`0 0 ${layout.width} ${layout.height}`" :aria-label="t('jobs.dag.diagram')" role="group">
            <defs><marker id="file-dag-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z" fill="currentColor" /></marker></defs>
            <path v-for="edge in diagramEdges" :key="edge.id" :d="edge.path" fill="none" stroke="currentColor" stroke-width="1.5" marker-end="url(#file-dag-arrow)" class="dag-line" />
            <g v-for="node in definition.nodes" :key="node.id" :transform="`translate(${layout.positions[node.id].x}, ${layout.positions[node.id].y})`" role="button" tabindex="0" :class="['dag-node-group', { 'is-source': isAnyDagSource(node.kind), 'is-sink': isAnyDagSink(node.kind) }]" :aria-label="`${node.id}: ${node.kind}`" :aria-pressed="selectedId === node.id" @click="selectedId = node.id" @keydown.enter.prevent="selectedId = node.id" @keydown.space.prevent="selectedId = node.id">
              <title>{{ node.id }} · {{ node.kind }}</title>
              <rect width="190" height="66" rx="6" class="dag-node" :class="{ selected: selectedId === node.id }" />
              <path d="M 1 10 V 56" class="dag-node-rail" />
              <text x="14" y="26" class="dag-node-id">{{ node.id.length > 23 ? `${node.id.slice(0, 20)}…` : node.id }}</text>
              <text x="14" y="48" class="dag-node-kind">{{ node.kind }}</text>
            </g>
          </svg>
        </div>
      </details>
    </div>
    <fieldset :disabled="disabled" class="dag-controls">
      <legend>{{ t('jobs.dag.nodes') }}</legend>
      <div class="dag-toolbar">
        <label>{{ t('jobs.dag.nodeKind') }}<select v-model="newKind" data-testid="dag-new-kind"><option v-for="kind in addKinds" :key="kind" :value="kind">{{ kind }}</option></select></label>
        <el-button :disabled="disabled || definition.nodes.length >= 32 || (isAnyDagSource(newKind) && sourceCount >= 8) || (isAnyDagSink(newKind) && sinkCount >= maxSinks)" data-testid="dag-add-node" @click="addNode">{{ t('jobs.dag.addNode') }}</el-button>
        <label>{{ t('jobs.dag.selectedNode') }}<select v-model="selectedId" data-testid="dag-selected-node"><option v-for="node in definition.nodes" :key="node.id" :value="node.id">{{ node.id }} · {{ node.kind }}</option></select></label>
      </div>
      <section v-if="selectedNode" class="dag-node-panel" :aria-label="selectedNode.id">
        <div class="dag-toolbar"><h3><code>{{ selectedNode.id }}</code> · {{ selectedNode.kind }}</h3><el-button :disabled="disabled || (isAnyDagSink(selectedNode.kind) && sinkCount <= 1)" data-testid="dag-remove-node" @click="removeNode">{{ t('common.delete') }}</el-button></div>
        <template v-if="selectedNode.kind === 'FILE_SOURCE'">
          <div class="dag-input-grid">
            <label>{{ t('jobs.file.assetId') }}<input :value="selectedNode.config.assetId || ''" data-testid="dag-file-asset" autocomplete="off" @input="updateConfig('assetId', $event.target.value)"></label>
            <label>{{ t('jobs.file.format') }}<select :value="selectedNode.config.format || 'CSV'" data-testid="dag-file-format" @change="updateConfig('format', $event.target.value)"><option v-for="format in sourceFormats" :key="format" :value="format">{{ format }}</option></select></label>
          </div>
          <p class="dag-hint">{{ t('jobs.dag.assetsHint') }}</p>
          <slot name="source-upload" :node-id="selectedNode.id" />
          <label>{{ t('jobs.dag.fieldsJson') }}<textarea :value="jsonText(selectedNode, 'fields')" rows="9" spellcheck="false" data-testid="dag-fields-json" :aria-invalid="!!parseErrors[`${selectedNode.id}:fields`]" :aria-describedby="parseErrors[`${selectedNode.id}:fields`] ? jsonErrorId : undefined" @input="updateJson(selectedNode, 'fields', $event.target.value)" /></label>
        </template>
        <template v-else-if="selectedNode.kind === 'JDBC_SOURCE'">
          <div class="dag-source-search" :aria-busy="sourcesLoading">
            <label>{{ t('jobs.dag.searchSources') }}<input :value="sourceQuery" type="search" data-testid="dag-jdbc-source-search" autocomplete="off" :aria-describedby="sourcesError ? sourceErrorId : undefined" @input="searchSources($event.target.value)"></label>
            <p v-if="sourcesLoading" class="dag-hint" role="status">{{ t('jobs.dag.sourcesLoading') }}</p>
            <p v-if="sourcesError" :id="sourceErrorId" class="dag-error" role="alert">{{ sourcesError }}</p>
          </div>
          <div class="dag-input-grid">
            <label>{{ t('jobs.dag.jdbcSourceConnection') }}<select :value="selectedNode.config.dataSourceId ?? ''" data-testid="dag-jdbc-source-id" @change="updateConfig('dataSourceId', $event.target.value === '' ? null : Number($event.target.value))"><option value="">—</option><option v-if="selectedNode.config.dataSourceId != null && !sources.some(source => source.id === selectedNode.config.dataSourceId)" :value="selectedNode.config.dataSourceId">{{ t('jobs.dag.currentSource', { id: selectedNode.config.dataSourceId }) }}</option><option v-for="source in sources" :key="source.id" :value="source.id">{{ source.name }} · {{ source.dbType }}</option></select></label>
            <label>{{ t('jobs.dag.schema') }}<input :value="selectedNode.config.schema || ''" data-testid="dag-jdbc-source-schema" @input="updateConfig('schema', $event.target.value)"></label>
            <label>{{ t('jobs.dag.jdbcSourceTable') }}<input :value="selectedNode.config.table || ''" data-testid="dag-jdbc-source-table" @input="updateConfig('table', $event.target.value)"></label>
            <label>{{ t('jobs.dag.whereCondition') }}<input :value="selectedNode.config.whereCondition || ''" data-testid="dag-jdbc-source-where" @input="updateConfig('whereCondition', $event.target.value)"></label>
          </div>
        </template>
        <template v-else-if="selectedNode.kind === 'JDBC_SINK'">
          <div class="dag-source-search" :aria-busy="sourcesLoading">
            <label>{{ t('jobs.dag.searchSources') }}<input :value="sourceQuery" type="search" data-testid="dag-source-search" autocomplete="off" :aria-describedby="sourcesError ? sourceErrorId : undefined" @input="searchSources($event.target.value)"></label>
            <p v-if="sourcesLoading" class="dag-hint" role="status" data-testid="dag-sources-loading">{{ t('jobs.dag.sourcesLoading') }}</p>
            <p v-if="sourcesError" :id="sourceErrorId" class="dag-error" role="alert" data-testid="dag-sources-error">{{ sourcesError }}</p>
            <p class="dag-hint" data-testid="dag-sources-hint">{{ t('jobs.dag.sourcesHint', { count: sources.length, total: sourcesTotal ?? sources.length }) }}</p>
          </div>
          <div class="dag-input-grid">
            <label>{{ t('jobs.dag.connection') }}<select :value="selectedNode.config.dataSourceId ?? ''" data-testid="dag-sink-source" @change="updateConfig('dataSourceId', $event.target.value === '' ? null : Number($event.target.value))"><option value="">—</option><option v-if="selectedNode.config.dataSourceId != null && !sources.some(source => source.id === selectedNode.config.dataSourceId)" :value="selectedNode.config.dataSourceId">{{ t('jobs.dag.currentSource', { id: selectedNode.config.dataSourceId }) }}</option><option v-for="source in sources" :key="source.id" :value="source.id">{{ source.name }} · {{ source.dbType }}</option></select></label>
            <label>{{ t('jobs.dag.schema') }}<input :value="selectedNode.config.schema || ''" data-testid="dag-sink-schema" @input="updateConfig('schema', $event.target.value)"></label>
            <label>{{ t('jobs.dag.table') }}<input :value="selectedNode.config.table || ''" data-testid="dag-sink-table" @input="updateConfig('table', $event.target.value)"></label>
            <label>{{ t('jobs.writeMode') }}<select :value="selectedNode.config.writeMode || 'INSERT'" data-testid="dag-sink-write-mode" @change="updateConfig('writeMode', $event.target.value)"><option value="INSERT">{{ t('jobs.writeModes.INSERT') }}</option></select></label>
          </div>
          <details class="dag-limits"><summary>{{ t('jobs.workspace.limits') }}</summary><div class="dag-input-grid">
            <label v-for="key in budgetKeys" :key="key">{{ t(`jobs.budget.${key}`) }}<input type="number" :value="selectedNode.config[key]" min="1" step="1" :data-testid="`dag-budget-${key}`" @input="updateConfig(key, Number($event.target.value))"></label>
          </div></details>
          <p class="dag-hint">{{ selectedNode.config.writeMode || 'INSERT' }} · {{ t('jobs.dag.preflightHint') }}</p>
        </template>
        <p v-else-if="selectedNode.kind === 'UNION_ALL'" class="dag-hint">{{ t('jobs.dag.unionHint') }}</p>
        <template v-else-if="rowEditors.length">
          <p v-if="selectedNode.kind === 'LOOKUP'" class="dag-hint" data-testid="dag-lookup-hint">{{ t('jobs.dag.lookupHint') }}</p>
          <p v-else-if="selectedNode.kind === 'JOIN'" class="dag-hint" data-testid="dag-join-hint">{{ t('jobs.dag.joinHint') }}</p>
          <p v-else class="dag-hint" data-testid="dag-subflow-hint">{{ t('jobs.dag.subflowHint') }}</p>
          <div v-for="editor in rowEditors" :key="editor.key" class="dag-block" :data-testid="`${editor.prefix}-block`">
            <h4>{{ t(editor.title) }}</h4>
            <div class="dag-rows">
              <div v-for="(row, index) in configRows(editor.key)" :key="`${editor.key}_${index}`" class="dag-row">
                <label v-for="field in editor.fields" :key="field.name">
                  {{ t(field.label) }}
                  <input :value="row[field.name]" autocomplete="off" :aria-label="`${t(field.label)} ${index + 1}`" :data-testid="`${field.testid}-${index}`" @input="updateRow(editor.key, index, field.name, $event.target.value)">
                </label>
                <el-button :disabled="disabled || configRows(editor.key).length <= editor.minimum" :aria-label="`${t(editor.remove)} ${index + 1}`" :data-testid="`${editor.prefix}-remove-${index}`" @click="removeRow(editor.key, index, editor.minimum)">{{ t('common.delete') }}</el-button>
              </div>
            </div>
            <div class="dag-row-actions">
              <el-button :disabled="disabled || configRows(editor.key).length >= editor.maximum" :aria-label="t(editor.add)" :data-testid="`${editor.prefix}-add`" @click="addRow(editor.key, editor.row, editor.maximum)">{{ t(editor.add) }}</el-button>
            </div>
          </div>
          <div v-if="selectedNode.kind === 'LOOKUP'" class="dag-input-grid">
            <label>{{ t('jobs.dag.onMissing') }}<select :value="selectedNode.config.onMissing || 'FAIL'" :aria-label="t('jobs.dag.onMissing')" data-testid="dag-lookup-on-missing" @change="updateConfig('onMissing', $event.target.value)"><option v-for="action in lookupMissingActions" :key="action" :value="action">{{ t(`jobs.dag.missing.${action}`) }}</option></select></label>
            <label>{{ t('jobs.dag.maxRows') }}<input type="number" min="1" max="100000" step="1" :value="selectedNode.config.maxRows" :aria-label="t('jobs.dag.maxRows')" data-testid="dag-lookup-max-rows" @input="updateConfig('maxRows', Number($event.target.value))"></label>
            <label>{{ t('jobs.dag.maxBufferBytes') }}<input type="number" min="1024" max="67108864" step="1" :value="selectedNode.config.maxBufferBytes" :aria-label="t('jobs.dag.maxBufferBytes')" data-testid="dag-lookup-max-buffer-bytes" @input="updateConfig('maxBufferBytes', Number($event.target.value))"></label>
          </div>
          <div v-if="selectedNode.kind === 'JOIN'" class="dag-input-grid">
            <label>{{ t('jobs.dag.joinType') }}<select :value="selectedNode.config.type || 'INNER'" :aria-label="t('jobs.dag.joinType')" data-testid="dag-join-type" @change="updateConfig('type', $event.target.value)"><option v-for="type in joinTypes" :key="type" :value="type">{{ t(`jobs.dag.joinTypes.${type}`) }}</option></select></label>
            <label>{{ t('jobs.dag.maxOutputRows') }}<input type="number" min="1" max="100000" step="1" :value="selectedNode.config.maxOutputRows" :aria-label="t('jobs.dag.maxOutputRows')" data-testid="dag-join-max-output-rows" @input="updateConfig('maxOutputRows', Number($event.target.value))"></label>
            <label>{{ t('jobs.dag.maxBufferBytes') }}<input type="number" min="1024" max="67108864" step="1" :value="selectedNode.config.maxBufferBytes" :aria-label="t('jobs.dag.maxBufferBytes')" data-testid="dag-join-max-buffer-bytes" @input="updateConfig('maxBufferBytes', Number($event.target.value))"></label>
            <label>{{ t('jobs.dag.maxFanoutPerKey') }}<input type="number" min="1" max="1000" step="1" :value="selectedNode.config.maxFanoutPerKey" :aria-label="t('jobs.dag.maxFanoutPerKey')" data-testid="dag-join-max-fanout" @input="updateConfig('maxFanoutPerKey', Number($event.target.value))"></label>
          </div>
          <div v-if="selectedNode.kind === 'SUBFLOW'" class="dag-input-grid">
            <label>{{ t('jobs.dag.subflowFlowId') }}<input :value="selectedNode.config.flowId || ''" autocomplete="off" maxlength="36" :aria-label="t('jobs.dag.subflowFlowId')" data-testid="dag-subflow-flow-id" @input="updateConfig('flowId', $event.target.value)"></label>
            <label>{{ t('jobs.dag.subflowVersionNo') }}<input type="number" min="1" step="1" :value="selectedNode.config.versionNo" :aria-label="t('jobs.dag.subflowVersionNo')" data-testid="dag-subflow-version-no" @input="updateConfig('versionNo', Number($event.target.value))"></label>
          </div>
        </template>
        <template v-else>
          <DagNodeConfigForm
            :node="selectedNode"
            :disabled="disabled"
            :secrets="secrets"
            :force-json="Boolean(parseErrors[`${selectedNode.id}:config`])"
            @update:config="replaceSelectedConfig"
          >
            <template #json-fallback>
              <label>{{ t('jobs.dag.configJson') }}<textarea :value="jsonText(selectedNode, 'config')" rows="10" spellcheck="false" data-testid="dag-config-json" :aria-invalid="!!parseErrors[`${selectedNode.id}:config`]" :aria-describedby="parseErrors[`${selectedNode.id}:config`] ? jsonErrorId : undefined" @input="updateJson(selectedNode, 'config', $event.target.value)" /></label>
              <p class="dag-hint">{{ t('jobs.dag.configHint') }}</p>
              <p v-if="selectedNode.kind === 'STRING'" class="dag-hint" data-testid="dag-string-hint">{{ t('jobs.dag.stringHint') }}</p>
            </template>
          </DagNodeConfigForm>
        </template>
        <p v-if="Object.keys(parseErrors).some(key => key.startsWith(`${selectedNode.id}:`))" :id="jsonErrorId" class="dag-error" role="alert">{{ t('jobs.dag.invalidJson') }}</p>
      </section>
    </fieldset>
    </div>
    <details class="dag-connections">
      <summary>{{ t('jobs.dag.edges') }} · {{ definition.edges.length }}</summary>
      <fieldset :disabled="disabled" class="dag-controls">
      <div class="dag-toolbar"><el-button :disabled="disabled || definition.edges.length >= 64" data-testid="dag-add-edge" @click="addEdge">{{ t('jobs.dag.addEdge') }}</el-button></div>
      <ul class="dag-edges">
        <li v-for="(edge, index) in definition.edges" :key="edge.id" class="dag-edge" :data-edge-id="edge.id">
          <code>{{ edge.id }}</code>
          <label>{{ t('jobs.dag.from') }}<select :value="edge.source" :aria-label="`${t('jobs.dag.from')} ${edge.id}`" @change="updateEdge(index, 'source', $event.target.value)"><option value="">—</option><option v-for="node in definition.nodes.filter(item => !isAnyDagSink(item.kind))" :key="node.id" :value="node.id">{{ node.id }}</option></select></label>
          <label v-if="sourcePorts(edge.source).length > 1">{{ t('jobs.route.branchPort') }}<select :value="edge.sourcePort || 'default'" :aria-label="`${t('jobs.route.branchPort')} ${edge.id}`" @change="updateEdge(index, 'sourcePort', $event.target.value)"><option v-for="port in sourcePorts(edge.source)" :key="port" :value="port">{{ port }}</option></select></label>
          <label>{{ t('jobs.dag.to') }}<select :value="edge.target" :aria-label="`${t('jobs.dag.to')} ${edge.id}`" @change="updateEdge(index, 'target', $event.target.value)"><option value="">—</option><option v-for="node in definition.nodes.filter(item => !isAnyDagSource(item.kind))" :key="node.id" :value="node.id">{{ node.id }}</option></select></label>
          <label>{{ t('jobs.dag.port') }}<select :value="edge.targetPort" :aria-label="`${t('jobs.dag.port')} ${edge.id}`" @change="updateEdge(index, 'targetPort', $event.target.value)"><option v-for="port in ports(edge.target)" :key="port" :value="port">{{ port }}</option></select></label>
          <el-button :disabled="disabled" :aria-label="`${t('common.delete')} ${edge.id}`" @click="removeEdge(index)">{{ t('common.delete') }}</el-button>
        </li>
      </ul>
      </fieldset>
    </details>
    <details class="dag-help"><summary>{{ t('jobs.workspace.capabilities') }}</summary><p class="dag-hint">{{ t('jobs.dag.hint') }}</p></details>
  </el-card>
</template>

<script setup>
import { computed, getCurrentInstance, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { cloneJson, emptyChainStep, emptyFileDagConfig, fileDagNodeKinds, fileDagOrder, isAnyDagSink, isAnyDagSource, isWorkflowV7Dag, joinTypes, lookupMissingActions, parseFileDagJson, sourceFormats, validFileDagConfig } from './flowDefinition'
import VisualFlowCanvas from './VisualFlowCanvas.vue'
import DagNodeConfigForm from './DagNodeConfigForm.vue'

const props = defineProps({
  definition: { type: Object, required: true },
  sources: { type: Array, default: () => [] },
  sourcesLoading: Boolean,
  sourcesError: { type: String, default: '' },
  sourcesTotal: { type: Number, default: undefined },
  secrets: { type: Array, default: () => [] },
  disabled: Boolean
})
const emit = defineEmits(['update:definition', 'validity', 'search-sources'])
const { t } = useI18n()
const instanceId = getCurrentInstance().uid
const jsonErrorId = `dag-json-error-${instanceId}`
const sourceErrorId = `dag-source-error-${instanceId}`
// EXP-11D: a second to fourth JDBC sink is addable; the DAG is created with the first one.
const addKinds = fileDagNodeKinds
const maxSinks = 8
const sinkCount = computed(() => props.definition.nodes.filter(node => isAnyDagSink(node.kind)).length)
const budgetKeys = ['batchSize', 'maxRows', 'timeoutSeconds', 'maxValueBytes']
const historyLimit = 50
const undoStack = ref([])
const redoStack = ref([])
const canUndo = computed(() => undoStack.value.length > 0)
const canRedo = computed(() => redoStack.value.length > 0)
let observedDefinition = cloneJson(props.definition)
const newKind = ref('MAP')
const sourceQuery = ref('')
const selectedId = ref(props.definition.nodes[0]?.id || '')
const jsonBuffers = reactive({})
const parseErrors = reactive({})
const selectedNode = computed(() => props.definition.nodes.find(node => node.id === selectedId.value))
// Structured row editors per contracting kind; labels are i18n keys so both locales stay in sync.
const rowEditors = computed(() => {
  if (selectedNode.value?.kind === 'LOOKUP') return [
    { key: 'match', prefix: 'dag-lookup-match', title: 'jobs.dag.matchKeys', add: 'jobs.dag.addMatch', remove: 'jobs.dag.removeMatch',
      fields: [{ name: 'main', label: 'jobs.dag.lookupMain', testid: 'dag-lookup-main' }, { name: 'lookup', label: 'jobs.dag.lookupLookup', testid: 'dag-lookup-lookup' }],
      row: { main: '', lookup: '' }, minimum: 1, maximum: 4 },
    { key: 'project', prefix: 'dag-lookup-project', title: 'jobs.dag.projectFields', add: 'jobs.dag.addProject', remove: 'jobs.dag.removeProject',
      fields: [{ name: 'lookup', label: 'jobs.dag.projectLookup', testid: 'dag-lookup-project-lookup' }, { name: 'as', label: 'jobs.dag.projectAs', testid: 'dag-lookup-project-as' }],
      row: { lookup: '', as: '' }, minimum: 1, maximum: 16 }
  ]
  if (selectedNode.value?.kind === 'JOIN') return [
    { key: 'keys', prefix: 'dag-join-keys', title: 'jobs.dag.joinKeys', add: 'jobs.dag.addKey', remove: 'jobs.dag.removeKey',
      fields: [{ name: 'left', label: 'jobs.dag.joinLeft', testid: 'dag-join-key-left' }, { name: 'right', label: 'jobs.dag.joinRight', testid: 'dag-join-key-right' }],
      row: { left: '', right: '' }, minimum: 1, maximum: 4 },
    { key: 'project', prefix: 'dag-join-project', title: 'jobs.dag.projectFields', add: 'jobs.dag.addProject', remove: 'jobs.dag.removeProject',
      fields: [{ name: 'right', label: 'jobs.dag.projectRight', testid: 'dag-join-project-right' }, { name: 'as', label: 'jobs.dag.projectAs', testid: 'dag-join-project-as' }],
      row: { right: '', as: '' }, minimum: 0, maximum: 16 }
  ]
  // SUBFLOW keeps both rename maps mandatory and non-empty, so neither list may drop below one row.
  if (selectedNode.value?.kind === 'SUBFLOW') return [
    { key: 'inputMap', prefix: 'dag-subflow-input', title: 'jobs.dag.subflowInputMap', add: 'jobs.dag.addSubflowInput', remove: 'jobs.dag.removeSubflowInput',
      fields: [{ name: 'outer', label: 'jobs.dag.subflowOuter', testid: 'dag-subflow-input-outer' }, { name: 'inner', label: 'jobs.dag.subflowInner', testid: 'dag-subflow-input-inner' }],
      row: { outer: '', inner: '' }, minimum: 1, maximum: 256 },
    { key: 'outputMap', prefix: 'dag-subflow-output', title: 'jobs.dag.subflowOutputMap', add: 'jobs.dag.addSubflowOutput', remove: 'jobs.dag.removeSubflowOutput',
      fields: [{ name: 'inner', label: 'jobs.dag.subflowInner', testid: 'dag-subflow-output-inner' }, { name: 'outer', label: 'jobs.dag.subflowOuter', testid: 'dag-subflow-output-outer' }],
      row: { inner: '', outer: '' }, minimum: 1, maximum: 256 }
  ]
  return []
})
const sourceCount = computed(() => props.definition.nodes.filter(node => isAnyDagSource(node.kind)).length)
const canvasNodes = computed(() => props.definition.nodes.map(node => ({
  id: node.id,
  kind: node.kind,
  label: node.id,
  config: node.config,
  outputs: node.kind === 'ROUTE'
    ? [...(node.config?.cases || []).map(c => c.port), node.config?.defaultPort || 'default']
    : undefined,
  summary: node.kind === 'JDBC_SOURCE'
    ? [node.config?.schema, node.config?.table].filter(Boolean).join('.') || 'JDBC'
    : node.kind === 'HTTP_SOURCE'
      ? (node.config?.url || node.config?.format || 'HTTP')
      : node.kind === 'JDBC_SINK'
        ? [node.config?.schema, node.config?.table].filter(Boolean).join('.') || node.config?.writeMode || 'INSERT'
        : node.kind === 'FILE_SINK'
          ? (node.config?.format || 'CSV')
          : node.kind === 'FILE_SOURCE'
            ? (node.config?.format || 'CSV')
            : node.kind === 'ROUTE'
              ? `${node.config?.matchMode || 'FIRST_MATCH'} · ${(node.config?.cases || []).length} branches`
              : node.kind === 'KAFKA_SINK'
                ? (node.config?.topic || 'Kafka')
                : node.kind === 'RABBITMQ_SINK'
                  ? (node.config?.exchange || 'RabbitMQ')
                  : node.kind === 'ROCKETMQ_SINK'
                    ? (node.config?.topic || 'RocketMQ')
                    : node.kind === 'HTTP_SINK'
                      ? (node.config?.url || 'HTTP')
                      : node.kind === 'ELASTICSEARCH_SINK'
                        ? (node.config?.indexName || 'Elasticsearch')
                        : node.kind === 'REDIS_SINK'
                          ? (node.config?.host ? `${node.config.host}:${node.config?.port ?? 6379}` : 'Redis')
                          : node.kind === 'OBJECT_STORAGE_SINK'
                            ? (node.config?.uri || 'ObjectStorage')
                            : ''
})))

function sourcePorts(nodeId) {
  const node = props.definition.nodes.find(item => item.id === nodeId)
  if (node?.kind === 'ROUTE') {
    const portsList = (node.config?.cases || []).map(c => c.port).filter(Boolean)
    if (typeof node.config?.defaultPort === 'string' && node.config.defaultPort.length) {
      portsList.push(node.config.defaultPort)
    }
    return portsList.length ? portsList : ['default']
  }
  return ['out']
}
const topologyValid = computed(() => fileDagOrder(props.definition) !== null)
const editorValid = computed(() => topologyValid.value && Object.keys(parseErrors).length === 0)
const layout = computed(() => {
  const order = fileDagOrder(props.definition)
  const layers = new Map()
  const counts = new Map()
  const positions = Object.create(null)
  for (const [index, id] of (order || props.definition.nodes.map(node => node.id)).entries()) {
    const parents = props.definition.edges.filter(edge => edge.target === id).map(edge => layers.get(edge.source)).filter(value => value !== undefined)
    const layer = order ? (parents.length ? Math.max(...parents) + 1 : 0) : Math.floor(index / 4)
    const row = counts.get(layer) || 0
    layers.set(id, layer)
    counts.set(layer, row + 1)
    positions[id] = { x: 24 + layer * 240, y: 24 + row * 100 }
  }
  return { positions, width: Math.max(720, (Math.max(0, ...layers.values()) + 1) * 240), height: Math.max(130, ...[...counts.values()].map(count => count * 100 + 24)) }
})
const diagramEdges = computed(() => props.definition.edges.flatMap(edge => {
  const source = layout.value.positions[edge.source]
  const target = layout.value.positions[edge.target]
  if (!source || !target) return []
  return [{ id: edge.id, path: `M ${source.x + 190} ${source.y + 33} C ${source.x + 216} ${source.y + 33}, ${target.x - 26} ${target.y + 33}, ${target.x} ${target.y + 33}` }]
}))
// Observe accepted graph changes, including parent-side uploads. A save that
// echoes the same graph is not an edit and must not erase the undo branch.
watch(() => props.definition, definition => {
  if (sameDefinition(definition, observedDefinition)) return
  remember(undoStack, observedDefinition)
  redoStack.value = []
  const previousNodes = new Map(observedDefinition.nodes.map(node => [node.id, node]))
  const currentNodes = new Map(definition.nodes.map(node => [node.id, node]))
  for (const key of new Set([...Object.keys(jsonBuffers), ...Object.keys(parseErrors)])) {
    const separator = key.lastIndexOf(':')
    const id = key.slice(0, separator)
    const part = key.slice(separator + 1)
    const previous = previousNodes.get(id)
    const current = currentNodes.get(id)
    const value = node => part === 'fields' ? node?.config.fields : node?.config
    if (!current || !sameDefinition(value(previous), value(current))) {
      delete jsonBuffers[key]
      delete parseErrors[key]
    }
  }
  observedDefinition = cloneJson(definition)
}, { deep: true, flush: 'sync' })
watch([() => props.definition, parseErrors], () => {
  if (!props.definition.nodes.some(node => node.id === selectedId.value)) selectedId.value = props.definition.nodes[0]?.id || ''
  emit('validity', editorValid.value)
}, { deep: true, immediate: true })

function sameDefinition(left, right) {
  if (left === right) return true
  if (!left || !right || typeof left !== 'object' || typeof right !== 'object' || Array.isArray(left) !== Array.isArray(right)) return false
  const keys = Object.keys(left)
  return keys.length === Object.keys(right).length
    && keys.every(key => Object.prototype.hasOwnProperty.call(right, key) && sameDefinition(left[key], right[key]))
}
function remember(stack, definition) {
  stack.value.push(cloneJson(definition))
  if (stack.value.length > historyLimit) stack.value.shift()
}
function restore(from, to) {
  if (props.disabled || !from.value.length) return
  remember(to, props.definition)
  const definition = from.value.pop()
  observedDefinition = cloneJson(definition)
  // Text drafts belong to the graph they edited, not the restored snapshot.
  // Clearing them also prevents an invalid hidden draft from shadowing it.
  for (const key of Object.keys(jsonBuffers)) delete jsonBuffers[key]
  for (const key of Object.keys(parseErrors)) delete parseErrors[key]
  emit('update:definition', cloneJson(definition))
}
function undo() { restore(undoStack, redoStack) }
function redo() { restore(redoStack, undoStack) }
function searchSources(query) {
  if (props.disabled) return
  sourceQuery.value = query
  emit('search-sources', query)
}
function change(update) {
  if (props.disabled) return
  const definition = cloneJson(props.definition)
  update(definition)
  if (!sameDefinition(definition, props.definition)) emit('update:definition', definition)
}
function updateConfig(key, value) {
  if (!selectedNode.value) return
  change(definition => {
    const config = definition.nodes.find(node => node.id === selectedId.value).config
    config[key] = value
    // A JDBC sink carries exactly one binding: choosing a local id replaces a name reference.
    if (key === 'dataSourceId' && value != null) delete config.dataSourceRef
  })
}
function jsonText(node, part) {
  return jsonBuffers[`${node.id}:${part}`] ?? JSON.stringify(part === 'fields' ? node.config.fields || [] : node.config, null, 2)
}
function updateJson(node, part, text) {
  if (props.disabled || !props.definition.nodes.some(item => item.id === node.id)) return
  const key = `${node.id}:${part}`
  if (text !== jsonText(node, part)) redoStack.value = []
  jsonBuffers[key] = text
  try {
    const parsed = parseFileDagJson(text)
    const config = part === 'fields' ? { ...cloneJson(node.config), fields: parsed } : parsed
    const allowExtended = isWorkflowV7Dag(props.definition)
    if (!validFileDagConfig(node.kind, config, allowExtended)) throw new TypeError('INVALID_DAG_CONFIG')
    delete parseErrors[key]
    change(definition => { definition.nodes.find(item => item.id === node.id).config = config })
  } catch { parseErrors[key] = true }
}
function nextId(prefix, items) {
  let index = 1
  while (items.some(item => item.id === `${prefix}_${index}`)) index++
  return `${prefix}_${index}`
}
function newNode(id) {
  if (newKind.value === 'JDBC_SINK') {
    // A second sink starts from the first sink's binding so v6 keeps one database; the user picks
    // the distinct schema/table that makes the target unique.
    const sink = props.definition.nodes.find(node => node.kind === 'JDBC_SINK')
    return { id, kind: 'JDBC_SINK', config: { ...cloneJson(sink?.config || {}), table: '' } }
  }
  if (newKind.value === 'FILE_SOURCE') {
    const source = props.definition.nodes.find(node => node.kind === 'FILE_SOURCE')
    return { id, kind: 'FILE_SOURCE', config: { assetId: '', format: 'CSV', fields: cloneJson(source?.config.fields || []) } }
  }
  if (newKind.value === 'UNION_ALL') return { id, kind: 'UNION_ALL', config: {} }
  if (newKind.value === 'STRING') return { id, kind: 'STRING', config: { fields: [{ name: '', action: 'TRIM' }] } }
  // LOOKUP/JOIN/SUBFLOW start from the contract's minimal structural draft, so only the wiring (and,
  // for SUBFLOW, the published flowId) is missing.
  const config = emptyFileDagConfig(newKind.value)
  return config ? { id, kind: newKind.value, config } : { ...emptyChainStep(newKind.value), id }
}
function addNode() {
  if (props.disabled || props.definition.nodes.length >= 32 || (isAnyDagSource(newKind.value) && sourceCount.value >= 8)
    || (isAnyDagSink(newKind.value) && sinkCount.value >= maxSinks)) return
  const id = nextId(newKind.value.toLowerCase(), props.definition.nodes)
  change(definition => { definition.nodes.push(newNode(id)) })
  selectedId.value = id
}
/** Rows of one config list; a JOIN draft may omit the optional `project` list entirely. */
function configRows(key) {
  const rows = selectedNode.value?.config?.[key]
  return Array.isArray(rows) ? rows : []
}
function editSelectedConfig(update) {
  if (props.disabled || !selectedNode.value) return
  change(definition => update(definition.nodes.find(node => node.id === selectedId.value).config))
}
/** `key` is an optional copy of match[].main; edits keep it in step rather than dropping it. */
function syncLookupKey(config) {
  if (Array.isArray(config.key)) config.key = (config.match || []).map(item => item.main)
}
function updateRow(key, index, field, value) {
  editSelectedConfig(config => {
    const row = Array.isArray(config[key]) ? config[key][index] : undefined
    if (!row) return
    row[field] = value
    if (key === 'match') syncLookupKey(config)
  })
}
function addRow(key, row, maximum) {
  editSelectedConfig(config => {
    if (!Array.isArray(config[key])) config[key] = []
    if (config[key].length >= maximum) return
    config[key].push(cloneJson(row))
    if (key === 'match') syncLookupKey(config)
  })
}
function removeRow(key, index, minimum) {
  editSelectedConfig(config => {
    const rows = config[key]
    if (!Array.isArray(rows) || rows.length <= minimum) return
    rows.splice(index, 1)
    // An empty JOIN projection means "all right-side fields", so the optional key goes away.
    if (key === 'project' && !rows.length) delete config.project
    if (key === 'match') syncLookupKey(config)
  })
}
function removeNode() {
  if (props.disabled || !selectedNode.value
    || (isAnyDagSink(selectedNode.value.kind) && sinkCount.value <= 1)) return
  const id = selectedId.value
  change(definition => {
    definition.nodes = definition.nodes.filter(node => node.id !== id)
    definition.edges = definition.edges.filter(edge => edge.source !== id && edge.target !== id)
  })
  if (!props.disabled) {
    for (const key of Object.keys(parseErrors)) if (key.startsWith(`${id}:`)) delete parseErrors[key]
    for (const key of Object.keys(jsonBuffers)) if (key.startsWith(`${id}:`)) delete jsonBuffers[key]
  }
}
function ports(id) {
  const kind = props.definition.nodes.find(node => node.id === id)?.kind
  if (kind === 'UNION_ALL') return Array.from({ length: 8 }, (_, index) => `in${index}`)
  if (kind === 'LOOKUP') return ['main', 'lookup']
  if (kind === 'JOIN') return ['left', 'right']
  return ['in']
}
function addEdge() {
  if (props.definition.edges.length >= 64) return
  change(definition => { definition.edges.push({ id: nextId('edge', definition.edges), source: '', sourcePort: 'out', target: '', targetPort: 'in' }) })
}
function updateEdge(index, key, value) {
  change(definition => {
    definition.edges[index][key] = value
    if (key === 'source') {
      const validSrcPorts = sourcePorts(value)
      definition.edges[index].sourcePort = validSrcPorts[0] || 'out'
    }
    if (key === 'target') definition.edges[index].targetPort = ports(value)[0]
  })
}
function removeEdge(index) { change(definition => { definition.edges.splice(index, 1) }) }
function removeEdgeById(edgeId) {
  const index = props.definition.edges.findIndex(edge => edge.id === edgeId)
  if (index >= 0) removeEdge(index)
}
function connectEdge({ source, target, sourcePort, targetPort }) {
  if (props.disabled || props.definition.edges.length >= 64) return
  if (props.definition.edges.some(edge => edge.source === source && edge.target === target && edge.targetPort === targetPort)) return
  const validSrcPorts = sourcePorts(source)
  const resolvedSourcePort = validSrcPorts.includes(sourcePort) ? sourcePort : (validSrcPorts[0] || 'out')
  const validPorts = ports(target)
  const resolvedPort = validPorts.includes(targetPort) ? targetPort : validPorts[0]
  change(definition => {
    definition.edges.push({
      id: nextId('edge', definition.edges),
      source,
      sourcePort: resolvedSourcePort,
      target,
      targetPort: resolvedPort
    })
  })
}
function replaceSelectedConfig(config) {
  if (!selectedNode.value) return
  change(definition => {
    const target = definition.nodes.find(node => node.id === selectedId.value)
    if (target) target.config = cloneJson(config)
  })
}
</script>

<style scoped>
.file-dag-editor { --dag-cyan: var(--workbench-accent, #5c46d8); --dag-blue: var(--el-color-primary-dark-2, #4330aa); min-width: 0; border-color: var(--workbench-border, var(--el-border-color)); border-radius: 6px; box-shadow: none; }
.file-dag-editor :deep(.el-card__header) { background: var(--workbench-panel-muted, var(--el-fill-color-light)); }
.file-dag-editor :deep(.el-card__body) { padding: 16px; }
h2, h3 { margin: 0; color: var(--workbench-text, var(--el-text-color-primary)); }
h2 { font-size: var(--workbench-font-section, 18px); }
h3 { font-size: 15px; overflow-wrap: anywhere; }
.dag-heading, .dag-overview { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 16px; }
.dag-history { display: flex; flex-wrap: wrap; gap: 8px; }
.dag-history :deep(.el-button + .el-button) { margin-left: 0; }
.dag-hint { color: var(--workbench-text-muted, var(--el-text-color-secondary)); font-size: 13px; line-height: 1.65; margin: 10px 0; overflow-wrap: anywhere; }
.dag-error { color: var(--el-color-danger); font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; }
.dag-overview { border: 1px solid var(--workbench-border, var(--el-border-color-lighter)); border-radius: 6px; padding: 12px 16px; background: var(--workbench-panel-muted, var(--el-fill-color-light)); }
.dag-counts { display: flex; flex-wrap: wrap; gap: 28px; margin: 0; }
.dag-counts dt { color: var(--workbench-text-muted, var(--el-text-color-secondary)); font-size: 12px; }
.dag-counts dd { margin: 4px 0 0; color: var(--workbench-text, var(--el-text-color-primary)); font-size: 16px; font-weight: 600; font-variant-numeric: tabular-nums; }
.dag-counts dd span { font-size: 12px; font-weight: 400; color: var(--workbench-text-muted, var(--el-text-color-secondary)); }
.dag-status { display: flex; align-items: center; gap: 8px; margin: 0; font-size: 13px; font-weight: 500; color: var(--dag-cyan); }
.dag-status::before { content: ''; width: 7px; height: 7px; border-radius: 50%; background: currentColor; flex-shrink: 0; }
.dag-status.invalid { color: var(--el-color-danger); }
.dag-workspace { display: grid; grid-template-columns: minmax(0, 1fr) minmax(320px, 420px); align-items: start; gap: 16px; margin-top: 16px; }
.dag-canvas { position: sticky; top: 90px; box-sizing: border-box; width: 100%; min-height: min(400px, calc(100dvh - 220px)); max-height: calc(100dvh - 220px); overflow: auto; padding-block: 24px; border: 1px solid var(--workbench-border, var(--el-border-color)); border-radius: 6px; background-color: var(--workbench-page, var(--el-fill-color-light)); background-image: radial-gradient(var(--el-border-color) 1px, transparent 1px); background-size: 20px 20px; }
.dag-canvas svg { display: block; margin-inline: auto; color: var(--dag-cyan); }
.dag-line { opacity: .85; stroke-width: 1.75; }
.dag-node { fill: var(--workbench-panel, var(--el-bg-color-overlay)); stroke: var(--workbench-control-border, var(--el-border-color)); stroke-width: 1.5; }
.dag-node.selected { fill: var(--workbench-accent-soft, var(--el-color-primary-light-9)); stroke: var(--dag-cyan); stroke-width: 2.5; }
.dag-node-group:hover .dag-node:not(.selected) { fill: var(--workbench-panel-hover, var(--el-fill-color-light)); }
.dag-node-rail { stroke: var(--dag-blue); stroke-width: 4; stroke-linecap: round; }
.is-source .dag-node-rail { stroke: var(--dag-cyan); }
.is-sink .dag-node { stroke: var(--dag-blue); stroke-dasharray: 4 2; }
.dag-node-id { fill: var(--workbench-text, var(--el-text-color-primary)); font-size: 13px; font-family: var(--workbench-font-mono, monospace); }
.dag-node-kind { fill: var(--workbench-text-muted, var(--el-text-color-secondary)); font-size: 11px; letter-spacing: .3px; }
.dag-canvas g[role="button"] { cursor: pointer; }
.dag-canvas g[role="button"]:focus-visible { outline: none; }
.dag-canvas g[role="button"]:focus-visible .dag-node { stroke: var(--dag-cyan); stroke-width: 3.5; stroke-dasharray: none; }
.dag-canvas:focus-visible, .dag-history :deep(button:focus-visible) { outline: 2px solid var(--dag-blue); outline-offset: 3px; }
.dag-controls { border: 0; padding: 0; margin: 0; min-width: 0; }
.dag-controls legend { font-weight: 600; margin-bottom: 8px; }
.dag-toolbar { display: flex; align-items: end; flex-wrap: wrap; gap: 12px; margin: 12px 0; }
.dag-toolbar > label { flex: 1 1 200px; }
.dag-node-panel { padding: 16px; border: 1px solid var(--workbench-border, var(--el-border-color)); border-radius: 6px; background: var(--workbench-panel-muted, var(--el-fill-color-light)); }
.dag-node-panel > .dag-toolbar { justify-content: space-between; margin-top: 0; }
.dag-input-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 210px), 1fr)); gap: 16px; }
.dag-block { min-width: 0; margin-bottom: 16px; }
.dag-block h4 { margin: 12px 0 8px; font-size: 14px; color: var(--workbench-text, var(--el-text-color-primary)); }
.dag-rows { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; }
/* min(100%, 140px) tracks can never exceed the panel, so a 390px viewport cannot overflow horizontally. */
.dag-row { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 140px), 1fr)); gap: 12px; align-items: end; min-width: 0; padding: 12px; border: 1px solid var(--workbench-border, var(--el-border-color-lighter)); border-radius: 6px; }
.dag-row-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
.dag-source-search { margin-bottom: 16px; }
.dag-limits, .dag-connections, .dag-help { margin-top: 16px; }
.dag-limits summary, .dag-connections summary, .dag-help summary { cursor: pointer; color: var(--workbench-text-regular); font-size: 13px; }
.dag-limits .dag-input-grid { margin-top: 12px; }
label { display: flex; flex-direction: column; gap: 6px; color: var(--workbench-text-regular, var(--el-text-color-regular)); font-size: 14px; min-width: 0; }
input, select, textarea { box-sizing: border-box; width: 100%; min-height: 38px; padding: 8px 10px; border: 1px solid var(--workbench-control-border, var(--el-border-color)); border-radius: 4px; color: var(--workbench-text, var(--el-text-color-primary)); background: var(--workbench-panel, var(--el-fill-color-blank)); font: inherit; }
textarea { font-family: var(--workbench-font-mono, monospace); resize: vertical; line-height: 1.6; tab-size: 2; }
input:focus-visible, select:focus-visible, textarea:focus-visible { outline: 2px solid var(--dag-cyan); outline-offset: 2px; }
[aria-invalid="true"] { border-color: var(--el-color-danger); }
fieldset:disabled input, fieldset:disabled select, fieldset:disabled textarea { background: var(--el-disabled-bg-color); cursor: not-allowed; }
.dag-edges { list-style: none; padding: 0; margin: 0; display: grid; gap: 0; }
.dag-edge { display: grid; grid-template-columns: minmax(100px, 1fr) repeat(3, minmax(110px, 1fr)) auto; gap: 12px; align-items: end; padding: 16px 0; border-top: 1px solid var(--workbench-border, var(--el-border-color-lighter)); }
.dag-edge code { align-self: center; overflow-wrap: anywhere; font-size: 12px; }
:global(html.dark) .file-dag-editor { --dag-cyan: var(--workbench-accent, #b6a7ff); --dag-blue: var(--el-color-primary-dark-2, #d3caff); }
@media (max-width: 1024px) {
  .dag-workspace { grid-template-columns: minmax(0, 1fr); }
  .dag-canvas { position: static; min-height: 220px; max-height: 340px; }
  .dag-edge { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
  .dag-edge code { grid-column: 1 / -1; }
}
@media (max-width: 720px) {
  .file-dag-editor :deep(.el-card__body) { padding: 16px; }
  .dag-counts { gap: 20px; }
  .dag-node-panel { padding: 12px; }
  .dag-row { grid-template-columns: minmax(0, 1fr); }
}
</style>
