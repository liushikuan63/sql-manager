<template>
  <div class="visual-flow-canvas" :style="{ height }" data-testid="visual-flow-canvas">
    <div class="vfc-toolbar">
      <div class="vfc-legend" aria-hidden="true">
        <span class="vfc-dot is-source" /><span>{{ t('jobs.canvas.source') }}</span>
        <span class="vfc-dot is-transform" /><span>{{ t('jobs.canvas.transform') }}</span>
        <span class="vfc-dot is-merge" /><span>{{ t('jobs.canvas.merge') }}</span>
        <span class="vfc-dot is-sink" /><span>{{ t('jobs.canvas.sink') }}</span>
      </div>
      <div class="vfc-actions">
        <el-button size="small" data-testid="vfc-auto-layout" @click="resetLayout">
          {{ t('jobs.canvas.autoLayout') }}
        </el-button>
        <el-button size="small" data-testid="vfc-fit-view" @click="fitCanvas">
          {{ t('jobs.canvas.fitView') }}
        </el-button>
      </div>
    </div>
    <div class="vfc-stage">
      <VueFlow
        v-if="canRenderVueFlow"
        :id="canvasId"
        v-model:nodes="flowNodes"
        v-model:edges="flowEdges"
        :nodes-draggable="!readonly"
        :nodes-connectable="interactive && !readonly"
        :elements-selectable="true"
        :fit-view-on-init="true"
        :min-zoom="0.35"
        :max-zoom="1.8"
        @node-click="onNodeClick"
        @node-drag-stop="onNodeDragStop"
        @connect="onConnect"
        @edge-double-click="onEdgeDoubleClick"
      >
        <Background :gap="18" :size="1" pattern-color="#cbd5e1" />
        <Controls position="bottom-left" :show-interactive="false" />
        <MiniMap v-if="showMinimap" position="bottom-right" pannable zoomable />

        <template #node-etl="nodeProps">
          <div
            class="vfc-node"
            :class="[`role-${nodeProps.data.role}`, { 'is-selected': nodeProps.id === selectedId }]"
            :data-node-id="nodeProps.id"
          >
            <Handle
              v-if="nodeProps.data.inputs.length === 1"
              :id="nodeProps.data.inputs[0]"
              type="target"
              :position="Position.Left"
              class="vfc-handle"
            />
            <template v-else-if="nodeProps.data.inputs.length > 1">
              <Handle
                v-for="(port, idx) in nodeProps.data.inputs"
                :key="port"
                :id="port"
                type="target"
                :position="Position.Left"
                :style="{ top: `${Math.round(((idx + 1) / (nodeProps.data.inputs.length + 1)) * 100)}%` }"
                class="vfc-handle"
                :title="port"
              />
            </template>

            <div class="vfc-node-head">
              <span class="vfc-node-kind">{{ nodeProps.data.kind }}</span>
              <span v-if="nodeProps.data.badge" class="vfc-node-badge">{{ nodeProps.data.badge }}</span>
            </div>
            <div class="vfc-node-title" :title="nodeProps.data.label">{{ nodeProps.data.label }}</div>
            <div v-if="nodeProps.data.summary" class="vfc-node-summary" :title="nodeProps.data.summary">
              {{ nodeProps.data.summary }}
            </div>

            <Handle
              v-if="nodeProps.data.outputs.length === 1"
              :id="nodeProps.data.outputs[0]"
              type="source"
              :position="Position.Right"
              class="vfc-handle"
            />
            <template v-else-if="nodeProps.data.outputs.length > 1">
              <Handle
                v-for="(port, idx) in nodeProps.data.outputs"
                :key="port"
                :id="port"
                type="source"
                :position="Position.Right"
                :style="{ top: `${Math.round(((idx + 1) / (nodeProps.data.outputs.length + 1)) * 100)}%` }"
                class="vfc-handle is-route-port"
                :title="port"
              />
            </template>
          </div>
        </template>
      </VueFlow>
      <div v-else class="vfc-fallback" data-testid="visual-flow-fallback">
        <button
          v-for="n in nodes"
          :key="n.id"
          type="button"
          class="vfc-fallback-node"
          :class="{ 'is-selected': selectedId === n.id }"
          @click="emit('select', n.id)"
        >
          <span>{{ n.kind }}</span>
          <strong>{{ n.label || n.id }}</strong>
        </button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Handle, MarkerType, Position, VueFlow, useVueFlow } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import { MiniMap } from '@vue-flow/minimap'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import '@vue-flow/controls/dist/style.css'
import '@vue-flow/minimap/dist/style.css'

const props = defineProps({
  nodes: { type: Array, default: () => [] },
  edges: { type: Array, default: () => [] },
  selectedId: { type: String, default: '' },
  interactive: { type: Boolean, default: false },
  readonly: { type: Boolean, default: false },
  height: { type: String, default: '360px' },
  showMinimap: { type: Boolean, default: true }
})

const emit = defineEmits(['select', 'connect', 'remove-edge'])
const { t } = useI18n()
const canvasId = `vfc-${Math.random().toString(36).slice(2, 10)}`
const { fitView } = useVueFlow(canvasId)
const canRenderVueFlow = typeof SVGElement !== 'undefined' && typeof SVGElement.prototype.getBBox === 'function'

const manualPositions = reactive({})
const flowNodes = ref([])
const flowEdges = ref([])

const SINK_KINDS = new Set(['JDBC_SINK', 'FILE_SINK', 'KAFKA_SINK', 'RABBITMQ_SINK', 'ROCKETMQ_SINK', 'HTTP_SINK', 'ELASTICSEARCH_SINK', 'REDIS_SINK', 'OBJECT_STORAGE_SINK'])

function nodeRole(kind) {
  if (kind === 'JDBC_SOURCE' || kind === 'FILE_SOURCE' || kind === 'HTTP_SOURCE') return 'source'
  if (SINK_KINDS.has(kind)) return 'sink'
  if (kind === 'ROUTE') return 'route'
  if (kind === 'JOIN' || kind === 'LOOKUP' || kind === 'UNION_ALL') return 'merge'
  if (kind === 'SUBFLOW') return 'subflow'
  return 'transform'
}

function outputPorts(node) {
  if (SINK_KINDS.has(node.kind)) return []
  if (node.kind === 'ROUTE') {
    const cases = Array.isArray(node.outputs) && node.outputs.length ? node.outputs : ['case_0', 'default']
    return cases
  }
  return ['out']
}

function inputPorts(kind) {
  if (kind === 'JDBC_SOURCE' || kind === 'FILE_SOURCE' || kind === 'HTTP_SOURCE') return []
  if (kind === 'JOIN') return ['left', 'right']
  if (kind === 'LOOKUP') return ['main', 'lookup']
  if (kind === 'UNION_ALL') return ['in0', 'in1', 'in2', 'in3']
  return ['in']
}

function computeTopologicalPositions(nodes, edges) {
  const incoming = new Map(nodes.map(n => [n.id, []]))
  for (const edge of edges) {
    if (incoming.has(edge.target)) incoming.get(edge.target).push(edge.source)
  }
  const layers = new Map()
  const visit = (id, stack = new Set()) => {
    if (layers.has(id)) return layers.get(id)
    if (stack.has(id)) return 0
    stack.add(id)
    const parents = incoming.get(id) || []
    const depth = parents.length ? Math.max(...parents.map(p => visit(p, stack))) + 1 : 0
    stack.delete(id)
    layers.set(id, depth)
    return depth
  }
  const counts = new Map()
  const positions = {}
  for (const node of nodes) {
    const layer = visit(node.id)
    const row = counts.get(layer) || 0
    counts.set(layer, row + 1)
    positions[node.id] = { x: 36 + layer * 260, y: 36 + row * 124 }
  }
  return positions
}

function syncGraph() {
  const autoPos = computeTopologicalPositions(props.nodes, props.edges)
  flowNodes.value = props.nodes.map(node => ({
    id: node.id,
    type: 'etl',
    position: manualPositions[node.id] || autoPos[node.id] || { x: 36, y: 36 },
    data: {
      kind: node.kind,
      label: node.label || node.id,
      summary: node.summary || '',
      badge: node.badge || '',
      role: nodeRole(node.kind),
      inputs: inputPorts(node.kind),
      outputs: outputPorts(node)
    }
  }))
  flowEdges.value = props.edges.map(edge => ({
    id: edge.id,
    source: edge.source,
    target: edge.target,
    sourceHandle: edge.sourcePort || 'out',
    targetHandle: edge.targetPort || 'in',
    label: [edge.sourcePort && edge.sourcePort !== 'out' ? edge.sourcePort : '', edge.targetPort && edge.targetPort !== 'in' ? edge.targetPort : ''].filter(Boolean).join(' → '),
    animated: edge.source === props.selectedId || edge.target === props.selectedId,
    markerEnd: MarkerType.ArrowClosed,
    style: { stroke: edge.source === props.selectedId || edge.target === props.selectedId ? '#4f46e5' : '#64748b', strokeWidth: 1.8 }
  }))
}

watch([() => props.nodes, () => props.edges, () => props.selectedId], syncGraph, { deep: true, immediate: true })

function onNodeClick({ node }) {
  if (node?.id) emit('select', node.id)
}

function onNodeDragStop({ node }) {
  if (node?.id && node.position) {
    manualPositions[node.id] = { x: Math.round(node.position.x), y: Math.round(node.position.y) }
  }
}

function onConnect(params) {
  if (!props.interactive || props.readonly) return
  if (!params?.source || !params?.target || params.source === params.target) return
  emit('connect', {
    source: params.source,
    target: params.target,
    sourcePort: params.sourceHandle || 'out',
    targetPort: params.targetHandle || 'in'
  })
}

function onEdgeDoubleClick({ edge }) {
  if (!props.interactive || props.readonly || !edge?.id) return
  emit('remove-edge', edge.id)
}

function resetLayout() {
  for (const key of Object.keys(manualPositions)) delete manualPositions[key]
  syncGraph()
  fitCanvas()
}

function fitCanvas() {
  try {
    fitView({ padding: 0.2, duration: 200 })
  } catch {
    // JSDOM / headless unit tests without layout engine safely ignore fitView
  }
}
</script>

<style scoped>
.visual-flow-canvas {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--el-border-color, #dcdfe6);
  border-radius: 10px;
  overflow: hidden;
  background: #f8fafc;
}
.vfc-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 12px;
  background: #ffffff;
  border-bottom: 1px solid var(--el-border-color-lighter, #ebeef5);
  flex-wrap: wrap;
}
.vfc-legend {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  color: #475569;
}
.vfc-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  display: inline-block;
}
.vfc-dot.is-source { background: #2563eb; }
.vfc-dot.is-transform { background: #4f46e5; }
.vfc-dot.is-merge { background: #7c3aed; }
.vfc-dot.is-sink { background: #059669; }
.vfc-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.vfc-stage {
  flex: 1;
  min-height: 260px;
  position: relative;
}
.vfc-node {
  min-width: 196px;
  max-width: 230px;
  padding: 10px 12px;
  border-radius: 8px;
  background: #ffffff;
  border: 1.5px solid #cbd5e1;
  border-left-width: 4px;
  box-shadow: 0 2px 6px rgba(15, 23, 42, 0.06);
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
  cursor: pointer;
}
.vfc-node.role-source { border-left-color: #2563eb; }
.vfc-node.role-transform { border-left-color: #4f46e5; }
.vfc-node.role-merge { border-left-color: #7c3aed; }
.vfc-node.role-subflow { border-left-color: #d97706; }
.vfc-node.role-route { border-left-color: #ea580c; }
.vfc-node.role-sink { border-left-color: #059669; }
.vfc-node.is-selected {
  border-color: #4f46e5;
  box-shadow: 0 0 0 3px rgba(79, 70, 229, 0.18);
}
.vfc-node-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  margin-bottom: 4px;
}
.vfc-node-kind {
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.04em;
  color: #64748b;
  text-transform: uppercase;
}
.vfc-node-badge {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 999px;
  background: #eef2ff;
  color: #4338ca;
  font-weight: 600;
}
.vfc-node-title {
  font-size: 13px;
  font-weight: 600;
  color: #0f172a;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-node-summary {
  margin-top: 3px;
  font-size: 11px;
  color: #64748b;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-handle {
  width: 9px;
  height: 9px;
  background: #4f46e5;
  border: 2px solid #ffffff;
}
</style>
