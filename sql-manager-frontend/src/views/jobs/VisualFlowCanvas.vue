<template>
  <div class="visual-flow-canvas" :style="{ height }" data-testid="visual-flow-canvas">
    <div class="vfc-toolbar">
      <div class="vfc-legend" aria-hidden="true">
        <span class="vfc-dot is-source" /><span>{{ t('jobs.canvas.source') }}</span>
        <span class="vfc-dot is-transform" /><span>{{ t('jobs.canvas.transform') }}</span>
        <span class="vfc-dot is-route" /><span>{{ t('jobs.canvas.route') }}</span>
        <span class="vfc-dot is-merge" /><span>{{ t('jobs.canvas.merge') }}</span>
        <span class="vfc-dot is-subflow" /><span>{{ t('jobs.canvas.subflow') }}</span>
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
        <Background :gap="18" :size="1" pattern-color="var(--workbench-border, #cbd5e1)" />
        <Controls position="bottom-left" :show-interactive="false" />
        <MiniMap v-if="showMinimap" position="bottom-right" pannable zoomable />

        <template #node-etl="nodeProps">
          <div
            class="vfc-node"
            :class="[`role-${nodeProps.data.role}`, { 'is-selected': nodeProps.id === selectedId, 'has-multi-ports': nodeProps.data.outputs.length > 1 || nodeProps.data.inputs.length > 1 }]"
            :style="nodeMinHeightStyle(nodeProps.data)"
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
            <div v-if="nodeProps.data.outputDetails.length > 1" class="vfc-route-ports">
              <span
                v-for="port in nodeProps.data.outputDetails"
                :key="port.id"
                class="vfc-route-port-chip"
                :title="port.label"
              >
                {{ port.label }}
              </span>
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
                v-for="(port, idx) in nodeProps.data.outputDetails"
                :key="port.id"
                :id="port.id"
                type="source"
                :position="Position.Right"
                :style="{ top: `${Math.round(((idx + 1) / (nodeProps.data.outputDetails.length + 1)) * 100)}%` }"
                class="vfc-handle is-route-port"
                :title="port.label"
              />
            </template>
          </div>
        </template>
      </VueFlow>
      <div v-else class="vfc-fallback" data-testid="visual-flow-fallback">
        <div class="vfc-fallback-nodes">
          <button
            v-for="n in nodes"
            :key="n.id"
            type="button"
            class="vfc-fallback-node"
            :class="[`role-${nodeRole(n.kind)}`, { 'is-selected': selectedId === n.id }]"
            :data-vfc-node-id="n.id"
            @click="emit('select', n.id)"
          >
            <span class="vfc-node-kind">{{ n.kind }}</span>
            <strong class="vfc-node-title">{{ n.label || n.id }}</strong>
            <span v-if="n.summary" class="vfc-node-summary">{{ n.summary }}</span>
          </button>
        </div>
        <div v-if="flowEdges.length" class="vfc-fallback-edges" data-testid="visual-flow-fallback-edges">
          <span
            v-for="edge in flowEdges"
            :key="edge.id"
            class="vfc-fallback-edge"
            :data-vfc-edge-id="edge.id"
          >
            {{ edge.source }} → {{ edge.target }}<template v-if="edge.label"> ({{ edge.label }})</template>
          </span>
        </div>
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

function detectVueFlowSupport() {
  if (typeof window === 'undefined' || typeof document === 'undefined') return false
  if (typeof SVGGraphicsElement !== 'undefined' && typeof SVGGraphicsElement.prototype?.getBBox === 'function') {
    return true
  }
  if (typeof SVGElement !== 'undefined' && typeof SVGElement.prototype?.getBBox === 'function') {
    return true
  }
  try {
    const probe = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
    return typeof probe?.getBBox === 'function'
  } catch {
    return false
  }
}

const canRenderVueFlow = detectVueFlowSupport()

const manualPositions = reactive({})
const flowNodes = ref([])
const flowEdges = ref([])

const SINK_KINDS = new Set(['JDBC_SINK', 'FILE_SINK', 'KAFKA_SINK', 'RABBITMQ_SINK', 'ROCKETMQ_SINK', 'HTTP_SINK', 'ELASTICSEARCH_SINK', 'REDIS_SINK', 'OBJECT_STORAGE_SINK'])
const SOURCE_KINDS = new Set(['JDBC_SOURCE', 'FILE_SOURCE', 'HTTP_SOURCE'])
const PREDICATE_SYMBOLS = {
  EQ: '=',
  NE: '!=',
  GT: '>',
  GE: '>=',
  GTE: '>=',
  LT: '<',
  LE: '<=',
  LTE: '<=',
  IS_NULL: 'IS NULL',
  IS_NOT_NULL: 'IS NOT NULL',
  CONTAINS: '~',
  STARTS_WITH: '^=',
  ENDS_WITH: '$='
}

function nodeRole(kind) {
  if (SOURCE_KINDS.has(kind)) return 'source'
  if (SINK_KINDS.has(kind)) return 'sink'
  if (kind === 'ROUTE') return 'route'
  if (kind === 'JOIN' || kind === 'LOOKUP' || kind === 'UNION_ALL') return 'merge'
  if (kind === 'SUBFLOW') return 'subflow'
  return 'transform'
}

function truncateText(text, maxLen = 34) {
  const normalized = String(text || '').trim()
  if (normalized.length <= maxLen) return normalized
  return `${normalized.slice(0, maxLen - 1)}…`
}

function formatPredicate(predicate) {
  if (!predicate || typeof predicate !== 'object') return ''
  const op = String(predicate.op || '').toUpperCase()
  const children = Array.isArray(predicate.args) ? predicate.args : (Array.isArray(predicate.items) ? predicate.items : null)
  if ((op === 'AND' || op === 'OR') && children) {
    const parts = children.map(item => formatPredicate(item)).filter(Boolean)
    return parts.join(` ${op} `)
  }
  const innerNode = predicate.arg || predicate.item
  if (op === 'NOT' && innerNode) {
    const inner = formatPredicate(innerNode)
    return inner ? `NOT (${inner})` : ''
  }
  const field = String(predicate.field || '').trim()
  if (!field || !op) return ''
  const symbol = PREDICATE_SYMBOLS[op] || op
  if (op === 'IS_NULL' || op === 'IS_NOT_NULL') {
    return `${field} ${symbol}`
  }
  const rawValue = predicate.value
  const formattedValue = rawValue === undefined || rawValue === null ? '' : String(rawValue)
  return formattedValue ? `${field} ${symbol} ${formattedValue}` : `${field} ${symbol}`
}

function outputPorts(node) {
  if (SINK_KINDS.has(node.kind)) return []
  if (node.kind === 'ROUTE') {
    if (Array.isArray(node.outputs) && node.outputs.length) return node.outputs
    const cases = Array.isArray(node.cases) ? node.cases : Array.isArray(node.config?.cases) ? node.config.cases : []
    const defaultPort = node.defaultPort || node.config?.defaultPort || 'default'
    const ports = cases.map(item => item?.port).filter(Boolean)
    if (!ports.length) return ['case_0', defaultPort]
    return ports.includes(defaultPort) ? ports : [...ports, defaultPort]
  }
  if (Array.isArray(node.outputs) && node.outputs.length) return node.outputs
  return ['out']
}

function resolvePortLabel(sourceNode, sourcePort) {
  if (!sourcePort || sourcePort === 'out') return ''
  if (sourceNode?.portLabels && sourceNode.portLabels[sourcePort]) {
    return truncateText(sourceNode.portLabels[sourcePort])
  }
  if (sourceNode?.kind === 'ROUTE') {
    const cases = Array.isArray(sourceNode.cases)
      ? sourceNode.cases
      : Array.isArray(sourceNode.config?.cases)
        ? sourceNode.config.cases
        : []
    const matched = cases.find(item => item?.port === sourcePort)
    if (matched) {
      if (matched.label && String(matched.label).trim()) {
        return truncateText(matched.label)
      }
      const pred = formatPredicate(matched.predicate)
      if (pred) return truncateText(`${sourcePort}: ${pred}`)
      return sourcePort
    }
    const defaultPort = sourceNode.defaultPort || sourceNode.config?.defaultPort || 'default'
    if (sourcePort === defaultPort) {
      return t('jobs.canvas.defaultBranch')
    }
  }
  return truncateText(sourcePort)
}

function inputPorts(node, edges) {
  if (Array.isArray(node.inputs) && node.inputs.length) return node.inputs
  const kind = node.kind
  if (SOURCE_KINDS.has(kind)) return []
  if (kind === 'JOIN') return ['left', 'right']
  if (kind === 'LOOKUP') return ['main', 'lookup']
  if (kind === 'UNION_ALL') {
    let highestIndex = -1
    for (const edge of edges) {
      if (edge.target !== node.id) continue
      const match = /^in(\d+)$/.exec(String(edge.targetPort || ''))
      if (match) highestIndex = Math.max(highestIndex, Number(match[1]))
    }
    const baseCount = Math.max(2, highestIndex + 1)
    const count = props.interactive && !props.readonly && baseCount < 8 ? baseCount + 1 : Math.min(8, baseCount)
    return Array.from({ length: count }, (_, idx) => `in${idx}`)
  }
  return ['in']
}

function nodeMinHeightStyle(data) {
  const maxPorts = Math.max(data.inputs.length, data.outputs.length)
  if (maxPorts <= 2) return undefined
  return { minHeight: `${Math.max(84, maxPorts * 26 + 24)}px` }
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
  const grouped = new Map()
  for (const node of nodes) {
    const layer = visit(node.id)
    if (!grouped.has(layer)) grouped.set(layer, [])
    grouped.get(layer).push(node.id)
  }
  const maxRows = Math.max(1, ...[...grouped.values()].map(items => items.length))
  const layerGap = 276
  const rowGap = 136
  const positions = {}
  for (const [layer, ids] of grouped.entries()) {
    const offsetY = ((maxRows - ids.length) * rowGap) / 2
    ids.forEach((id, row) => {
      positions[id] = { x: 36 + layer * layerGap, y: Math.round(36 + offsetY + row * rowGap) }
    })
  }
  return positions
}

function buildEdgeLabel(edge, nodeMap) {
  if (typeof edge.label === 'string' && edge.label.trim()) {
    return truncateText(edge.label)
  }
  const sourceNode = nodeMap.get(edge.source)
  const sourceLabel = resolvePortLabel(sourceNode, edge.sourcePort)
  const targetLabel = edge.targetPort && edge.targetPort !== 'in' ? edge.targetPort : ''
  return [sourceLabel, targetLabel].filter(Boolean).join(' → ')
}

function syncGraph() {
  const nodeIds = new Set(props.nodes.map(node => node.id))
  for (const key of Object.keys(manualPositions)) {
    if (!nodeIds.has(key)) delete manualPositions[key]
  }
  const nodeMap = new Map(props.nodes.map(node => [node.id, node]))
  const autoPos = computeTopologicalPositions(props.nodes, props.edges)
  flowNodes.value = props.nodes.map(node => {
    const outputs = outputPorts(node)
    return {
      id: node.id,
      type: 'etl',
      position: manualPositions[node.id] || autoPos[node.id] || { x: 36, y: 36 },
      data: {
        kind: node.kind,
        label: node.label || node.id,
        summary: node.summary || '',
        badge: node.badge || '',
        role: nodeRole(node.kind),
        inputs: inputPorts(node, props.edges),
        outputs,
        outputDetails: outputs.map(port => ({
          id: port,
          label: resolvePortLabel(node, port) || port
        }))
      }
    }
  })
  flowEdges.value = props.edges.map(edge => {
    const sourceNode = nodeMap.get(edge.source)
    const isHighlighted = edge.source === props.selectedId || edge.target === props.selectedId
    const isRouteEdge = sourceNode?.kind === 'ROUTE'
    const stroke = isHighlighted
      ? 'var(--workbench-accent, #4f46e5)'
      : isRouteEdge
        ? '#ea580c'
        : 'var(--workbench-text-muted, #64748b)'
    return {
      id: edge.id,
      source: edge.source,
      target: edge.target,
      sourceHandle: edge.sourcePort || 'out',
      targetHandle: edge.targetPort || 'in',
      label: buildEdgeLabel(edge, nodeMap),
      labelBgPadding: [6, 3],
      labelBgBorderRadius: 4,
      animated: isHighlighted,
      markerEnd: MarkerType.ArrowClosed,
      style: { stroke, strokeWidth: isHighlighted || isRouteEdge ? 2 : 1.8 }
    }
  })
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
  border: 1px solid var(--workbench-border, var(--el-border-color, #dcdfe6));
  border-radius: 10px;
  overflow: hidden;
  background: var(--workbench-page, #f8fafc);
  color: var(--workbench-text, #0f172a);
}
.vfc-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 12px;
  background: var(--workbench-panel, #ffffff);
  border-bottom: 1px solid var(--workbench-border, var(--el-border-color-lighter, #ebeef5));
  flex-wrap: wrap;
}
.vfc-legend {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 10px;
  font-size: 12px;
  color: var(--workbench-text-muted, #475569);
}
.vfc-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  display: inline-block;
}
.vfc-dot.is-source { background: #2563eb; }
.vfc-dot.is-transform { background: #4f46e5; }
.vfc-dot.is-route { background: #ea580c; }
.vfc-dot.is-merge { background: #7c3aed; }
.vfc-dot.is-subflow { background: #d97706; }
.vfc-dot.is-sink { background: #059669; }
.vfc-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.vfc-stage {
  flex: 1;
  min-height: 0;
  position: relative;
}
.vfc-stage :deep(.vue-flow) {
  width: 100%;
  height: 100%;
  background: var(--workbench-page, #f8fafc);
}
.vfc-stage :deep(.vue-flow__edge-textbg) {
  fill: var(--workbench-panel, #ffffff);
  stroke: var(--workbench-border, #cbd5e1);
  stroke-width: 1;
}
.vfc-stage :deep(.vue-flow__edge-text) {
  fill: var(--workbench-text-regular, #334155);
  font-size: 11px;
  font-weight: 500;
}
.vfc-stage :deep(.vue-flow__controls) {
  background: var(--workbench-panel, #ffffff);
  border: 1px solid var(--workbench-border, #cbd5e1);
  border-radius: 6px;
  box-shadow: var(--workbench-shadow, 0 2px 6px rgba(15, 23, 42, 0.08));
  overflow: hidden;
}
.vfc-stage :deep(.vue-flow__controls-button) {
  background: var(--workbench-panel, #ffffff);
  color: var(--workbench-text, #0f172a);
  border-bottom: 1px solid var(--workbench-border, #e2e8f0);
  fill: currentColor;
}
.vfc-stage :deep(.vue-flow__controls-button:hover) {
  background: var(--workbench-panel-hover, #f1f5f9);
}
.vfc-stage :deep(.vue-flow__minimap) {
  background: var(--workbench-panel, #ffffff);
  border: 1px solid var(--workbench-border, #cbd5e1);
  border-radius: 6px;
}
.vfc-node {
  min-width: 196px;
  max-width: 240px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--workbench-panel, #ffffff);
  border: 1.5px solid var(--workbench-border, #cbd5e1);
  border-left-width: 4px;
  box-shadow: var(--workbench-shadow, 0 2px 6px rgba(15, 23, 42, 0.06));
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
  border-color: var(--workbench-accent, #4f46e5);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--workbench-accent, #4f46e5) 22%, transparent);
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
  color: var(--workbench-text-muted, #64748b);
  text-transform: uppercase;
}
.vfc-node-badge {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--workbench-accent-soft, #eef2ff);
  color: var(--workbench-accent, #4338ca);
  font-weight: 600;
}
.vfc-node-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--workbench-text, #0f172a);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-node-summary {
  margin-top: 3px;
  font-size: 11px;
  color: var(--workbench-text-muted, #64748b);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-route-ports {
  margin-top: 6px;
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 3px;
}
.vfc-route-port-chip {
  max-width: 100%;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10px;
  line-height: 1.4;
  background: var(--workbench-panel-muted, #f1f5f9);
  color: var(--workbench-text-regular, #334155);
  border: 1px solid var(--workbench-border, #e2e8f0);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-handle {
  width: 9px;
  height: 9px;
  background: var(--workbench-accent, #4f46e5);
  border: 2px solid var(--workbench-panel, #ffffff);
}
.vfc-handle.is-route-port {
  background: #ea580c;
}
.vfc-fallback {
  height: 100%;
  padding: 14px;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
  background: var(--workbench-page, #f8fafc);
}
.vfc-fallback-nodes {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: stretch;
}
.vfc-fallback-node {
  min-width: 168px;
  max-width: 220px;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1.5px solid var(--workbench-border, #cbd5e1);
  border-left-width: 4px;
  background: var(--workbench-panel, #ffffff);
  color: var(--workbench-text, #0f172a);
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  text-align: left;
  cursor: pointer;
}
.vfc-fallback-node.role-source { border-left-color: #2563eb; }
.vfc-fallback-node.role-transform { border-left-color: #4f46e5; }
.vfc-fallback-node.role-merge { border-left-color: #7c3aed; }
.vfc-fallback-node.role-subflow { border-left-color: #d97706; }
.vfc-fallback-node.role-route { border-left-color: #ea580c; }
.vfc-fallback-node.role-sink { border-left-color: #059669; }
.vfc-fallback-node.is-selected {
  border-color: var(--workbench-accent, #4f46e5);
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--workbench-accent, #4f46e5) 22%, transparent);
}
.vfc-fallback-edges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.vfc-fallback-edge {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  background: var(--workbench-panel-muted, #f1f5f9);
  border: 1px solid var(--workbench-border, #e2e8f0);
  color: var(--workbench-text-regular, #334155);
}
</style>
