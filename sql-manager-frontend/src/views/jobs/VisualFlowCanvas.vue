<template>
  <div class="visual-flow-canvas" :style="{ height }" data-testid="visual-flow-canvas" @keydown.esc="pending = null">
    <div class="vfc-toolbar">
      <div class="vfc-legend" aria-hidden="true">
        <span class="vfc-dot is-source">{{ t('jobs.canvas.source') }}</span>
        <span class="vfc-dot is-transform">{{ t('jobs.canvas.transform') }}</span>
        <span class="vfc-dot is-route">{{ t('jobs.canvas.route') }}</span>
        <span class="vfc-dot is-merge">{{ t('jobs.canvas.merge') }}</span>
        <span class="vfc-dot is-subflow">{{ t('jobs.canvas.subflow') }}</span>
        <span class="vfc-dot is-sink">{{ t('jobs.canvas.sink') }}</span>
      </div>
      <div class="vfc-guide">
        <span role="status" :title="hint">{{ hint }}</span>
        <button v-if="pending" type="button" @click="pending = null">{{ t('dfDagCanvas.cancel') }}</button>
        <span v-else-if="canRenderVueFlow && editable" class="vfc-instruction">{{ t('dfDagCanvas.instruction') }}</span>
      </div>
      <div v-if="canRenderVueFlow" class="vfc-actions">
        <div class="vfc-zoom">
          <button type="button" data-testid="vfc-zoom-out" :aria-label="t('dfDagCanvas.zoomOut')" :disabled="viewport.zoom <= minZoom" @click="zoomOut()">−</button>
          <button type="button" :title="t('dfDagCanvas.actualSize')" @click="focusNode(selectedId, 1)">{{ Math.round(viewport.zoom * 100) }}%</button>
          <button type="button" data-testid="vfc-zoom-in" :aria-label="t('dfDagCanvas.zoomIn')" :disabled="viewport.zoom >= maxZoom" @click="zoomIn()">+</button>
        </div>
        <button type="button" data-testid="vfc-fit-view" :aria-label="t('jobs.canvas.fitView')" :title="t('jobs.canvas.fitView')" @click="fitCanvas()">
          <FullScreen aria-hidden="true" /><span>{{ t('jobs.canvas.fitView') }}</span>
        </button>
        <button v-if="editable" type="button" data-testid="vfc-auto-layout" :aria-label="t('jobs.canvas.autoLayout')" :title="t('jobs.canvas.autoLayout')" @click="resetLayout">
          <Grid aria-hidden="true" /><span>{{ t('jobs.canvas.autoLayout') }}</span>
        </button>
        <button v-if="showMinimap && interactive" type="button" data-testid="vfc-minimap" :aria-pressed="mapOpen" :aria-label="t('dfDagCanvas.minimap')" :title="t('dfDagCanvas.minimap')" @click="mapOpen = !mapOpen">
          <MapLocation aria-hidden="true" /><span>{{ t('dfDagCanvas.minimap') }}</span>
        </button>
      </div>
    </div>
    <div class="vfc-stage">
      <VueFlow
        v-if="canRenderVueFlow"
        :id="canvasId"
        :nodes="flowNodes"
        :edges="flowEdges"
        :nodes-draggable="editable"
        :nodes-connectable="editable"
        :connect-on-click="false"
        :connection-mode="ConnectionMode.Strict"
        :nodes-focusable="false"
        :edges-focusable="false"
        :delete-key-code="null"
        :pan-activation-key-code="null"
        :min-zoom="minZoom"
        :max-zoom="maxZoom"
        :zoom-on-double-click="false"
        :select-nodes-on-drag="false"
        @init="fitCanvas(true)"
        @pane-click="pending = null"
        @node-click="onNodeClick"
        @node-double-click="onNodeDoubleClick"
        @node-drag-stop="onNodeDragStop"
        @connect="onConnect"
        @edge-double-click="onEdgeDoubleClick"
      >
        <Background :gap="18" :size="1" pattern-color="var(--workbench-border, #cbd5e1)" />
        <template #edge-etl="edge">
          <BaseEdge :id="edge.id" :path="edgePath(edge)" :marker-end="edge.markerEnd" :style="edge.style" />
          <title>{{ edge.data.description }}</title>
        </template>
        <template #node-etl="{ id, data }">
          <div class="vfc-node" :class="[`role-${data.role}`, { 'is-selected': id === selectedId }]" :data-node-id="id">
            <button
              type="button"
              class="vfc-node-body"
              :data-vfc-node-id="id"
              :aria-pressed="id === selectedId"
              aria-haspopup="dialog"
              aria-keyshortcuts="Enter"
              :aria-description="editable ? t('dfDagCanvas.move') : t('dfDagCanvas.configure')"
              @focus="revealNode(id)"
              @keydown.enter.stop.prevent="configureNode(id, $event)"
              @keydown="moveNode($event, id)"
            >
              <span class="vfc-node-head">
                <component :is="roleIcons[data.role]" aria-hidden="true" />
                <span class="vfc-node-kind" :title="data.kind">{{ data.kindLabel || data.kind }}</span>
                <span v-if="data.badge" class="vfc-node-badge">{{ data.badge }}</span>
              </span>
              <strong class="vfc-node-title" :title="data.label">{{ data.label }}</strong>
              <span v-if="data.summary" class="vfc-node-summary" :title="data.summary">{{ data.summary }}</span>
            </button>
            <template v-for="port in data.ports" :key="`${port.type}:${port.id}`">
              <span
                v-if="port.showLabel"
                class="vfc-port-row"
                :class="port.type"
                :style="{ top: `${port.y}px` }"
                :title="port.title"
              >{{ port.label }}</span>
              <Handle
                :id="port.id"
                :type="port.type"
                :position="port.type === 'source' ? Position.Right : Position.Left"
                :style="{ top: `${port.y}px` }"
                class="vfc-handle"
                :class="{ 'is-pending': pending?.source === id && pending.sourceHandle === port.id }"
                :title="port.title"
                :role="editable ? 'button' : undefined"
                :aria-label="port.title"
                :tabindex="editable ? 0 : -1"
                @focus="revealNode(id)"
                @click.stop="choosePort(id, port)"
                @keydown.enter.stop.prevent="choosePort(id, port)"
                @keydown.space.stop.prevent="choosePort(id, port)"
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
            :aria-pressed="n.id === selectedId"
            aria-haspopup="dialog"
            aria-keyshortcuts="Enter"
            :aria-description="t('dfDagCanvas.configure')"
            @click="emit('select', n.id)"
            @dblclick.stop="configureNode(n.id, $event)"
            @keydown.enter.stop.prevent="configureNode(n.id, $event)"
          >
            <span class="vfc-node-kind" :title="n.kind">{{ n.kindLabel || n.kind }}</span>
            <strong class="vfc-node-title" :title="n.label || n.id">{{ n.label || n.id }}</strong>
            <span v-if="n.summary" class="vfc-node-summary" :title="n.summary">{{ n.summary }}</span>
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
      <div v-if="canRenderVueFlow && interactive && showMinimap && mapOpen" class="vfc-map">
        <MiniMap
          :width="138" :height="84" :aria-label="t('dfDagCanvas.minimap')" pannable zoomable
          :node-color="minimapNodeColor" mask-color="color-mix(in srgb, var(--workbench-page) 62%, transparent)"
          mask-stroke-color="var(--workbench-accent)" :mask-stroke-width="2"
        />
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { BaseEdge, ConnectionMode, Handle, MarkerType, Position, VueFlow, getBezierPath, useVueFlow } from '@vue-flow/core'
import { Coin, Connection, DocumentCopy, Download, FullScreen, Grid, MapLocation, Operation, Share } from '@element-plus/icons-vue'
import { Background } from '@vue-flow/background'
import { MiniMap } from '@vue-flow/minimap'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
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

const emit = defineEmits(['select', 'configure', 'connect', 'remove-edge'])
const { t } = useI18n()
const canvasId = `vfc-${Math.random().toString(36).slice(2, 10)}`
const { viewport, dimensions, setViewport, setCenter, zoomIn, zoomOut, findNode, updateNodeInternals } = useVueFlow(canvasId)
const minZoom = 0.02
const maxZoom = 2
const editable = computed(() => props.interactive && !props.readonly)
const mapOpen = ref(false)
const pending = ref(null)
const roleIcons = { source: Coin, transform: Operation, route: Share, merge: Connection, subflow: DocumentCopy, sink: Download }
const hint = computed(() => pending.value
  ? t('dfDagCanvas.pending', { node: pending.value.source, port: pending.value.sourceHandle })
  : t('dfDagCanvas.configure'))

function minimapNodeColor(node) {
  return node.id === props.selectedId ? 'var(--workbench-accent)' : 'var(--workbench-control-border)'
}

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

const manualPositions = reactive(new Map())
const CARD_HEIGHT = 80
const PORT_STEP = 30
const ROW_GAP = 54
const COLUMN_GAP = 78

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
    const cases = node.config?.cases ?? node.cases
    const declared = Array.isArray(cases) ? cases.map(item => item?.port) : []
    // Config is the source of truth: older callers may supply `outputs`
    // with a synthetic default even when the saved branch has none.
    if (!node.config && !node.cases && Array.isArray(node.outputs)) declared.push(...node.outputs)
    const defaultPort = node.config ? node.config.defaultPort : node.defaultPort
    return [...new Set([...declared, defaultPort].filter(port => typeof port === 'string' && port.trim()))]
  }
  if (Array.isArray(node.outputs) && node.outputs.length) return node.outputs
  return ['out']
}

function resolvePortLabel(sourceNode, sourcePort) {
  if (!sourcePort || (sourcePort === 'out' && sourceNode?.kind !== 'ROUTE')) return ''
  if (sourceNode?.portLabels && sourceNode.portLabels[sourcePort]) {
    return truncateText(sourceNode.portLabels[sourcePort])
  }
  if (sourceNode?.kind === 'ROUTE') {
    const declaredCases = sourceNode.config?.cases ?? sourceNode.cases
    const cases = Array.isArray(declaredCases) ? declaredCases : []
    const matched = cases.find(item => item?.port === sourcePort)
    if (matched) {
      if (matched.label && String(matched.label).trim()) {
        return truncateText(matched.label)
      }
      const pred = formatPredicate(matched.predicate)
      if (pred) return truncateText(`${sourcePort}: ${pred}`)
      return sourcePort
    }
    const defaultPort = sourceNode.config ? sourceNode.config.defaultPort : sourceNode.defaultPort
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

function inputLabel(port) {
  if (['left', 'right', 'main', 'lookup'].includes(port)) return `${t(`dfDagCanvas.${port}`)} · ${port}`
  if (/^in[0-7]$/.test(port)) return `${t('dfDagCanvas.append', { index: Number(port.slice(2)) + 1 })} · ${port}`
  return port
}

function createCard(node) {
  const inputs = inputPorts(node, props.edges)
  const outputs = outputPorts(node)
  const outputDetails = outputs.map(id => ({ id, label: resolvePortLabel(node, id) || id }))
  const rows = Math.max(inputs.length > 1 ? inputs.length : 0, outputs.length > 1 || node.kind === 'ROUTE' ? outputs.length : 0)
  const height = CARD_HEIGHT + (rows ? rows * PORT_STEP + 6 : 0)
  const label = node.label || node.id
  function portRow(type, id, text, index, count) {
    const showLabel = count > 1 || (type === 'source' && node.kind === 'ROUTE')
    const key = type === 'target' ? 'dfDagCanvas.input' : 'dfDagCanvas.output'
    // Named branches can share a human label. Keep the port identifier
    // visible on the card; predicate labels already start with that id.
    const port = type === 'source' && text !== id && !text.startsWith(`${id}:`) ? `${id} · ${text}` : text
    return {
      id, type, showLabel, label: port,
      title: t(key, { node: label, port }),
      y: showLabel ? CARD_HEIGHT + (index + 0.5) * PORT_STEP : height / 2
    }
  }
  return {
    id: node.id, type: 'etl', width: rows ? 222 : 182, height,
    // Selection is controlled by the parent. Keep Vue Flow's internal multi-select
    // from moving other nodes when a single card is dragged.
    selectable: false,
    data: {
      kind: node.kind, kindLabel: node.kindLabel, label, summary: node.summary || '', badge: node.badge || '', role: nodeRole(node.kind),
      inputs, outputs, outputDetails,
      ports: [
        ...inputs.map((id, i) => portRow('target', id, inputLabel(id), i, inputs.length)),
        ...outputDetails.map(({ id, label }, i) => portRow('source', id, label, i, outputs.length))
      ]
    }
  }
}

function computeTopologicalPositions(nodes, edges) {
  const byId = new Map(nodes.map(n => [n.id, n]))
  const incoming = new Map(nodes.map(n => [n.id, []]))
  const outgoing = new Map(nodes.map(n => [n.id, []]))
  for (const edge of edges) {
    if (!byId.has(edge.source) || !byId.has(edge.target)) continue
    incoming.get(edge.target).push(edge)
    outgoing.get(edge.source).push(edge)
  }
  const layers = new Map()
  function depth(id, stack = new Set()) {
    if (layers.has(id)) return layers.get(id)
    if (stack.has(id)) return 0 // Invalid drafts must still be inspectable.
    stack.add(id)
    const level = Math.max(0, ...incoming.get(id).map(e => depth(e.source, stack) + 1))
    stack.delete(id)
    layers.set(id, level)
    return level
  }
  const columns = []
  for (const node of nodes) (columns[depth(node.id)] ??= []).push(node)

  // Order both ends of a fork/join by the *other* end's actual port, not
  // by the order in which users added nodes or connected the edges.
  const rank = new Map()
  const indexColumn = column => column.forEach((card, i) => rank.set(card.id, (i + 0.5) / column.length))
  columns.forEach(indexColumn)
  function order(column, backwards) {
    const score = node => {
      const links = (backwards ? outgoing : incoming).get(node.id)
      if (!links.length) return rank.get(node.id)
      return links.reduce((sum, edge) => {
        const id = backwards ? edge.target : edge.source
        const data = byId.get(id).data
        const ports = backwards ? data.inputs : data.outputs
        const index = Math.max(0, ports.indexOf(backwards ? edge.targetPort : edge.sourcePort))
        return sum + rank.get(id) + ((index + 0.5) / Math.max(ports.length, 1) - 0.5) / columns[layers.get(id)].length
      }, 0) / links.length
    }
    column.sort((a, b) => score(a) - score(b))
    indexColumn(column)
  }
  columns.slice().reverse().forEach(column => order(column, true))
  columns.forEach(column => order(column, false))

  const positions = new Map()
  let x = 0
  columns.forEach(column => {
    let y = -(column.reduce((sum, card) => sum + card.height, 0) + ROW_GAP * (column.length - 1)) / 2
    const width = Math.max(...column.map(card => card.width))
    column.forEach(card => {
      // Keep the entire inter-column gutter clear, including beside a
      // narrow card stacked over a wider merge or route.
      card.width = width
      positions.set(card.id, { x, y })
      y += card.height + ROW_GAP
    })
    x += width + COLUMN_GAP
  })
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

const flowNodes = computed(() => {
  const cards = props.nodes.map(createCard)
  const positions = computeTopologicalPositions(cards, props.edges)
  return cards.map(card => ({ ...card, position: { ...(manualPositions.get(card.id) || positions.get(card.id)) } }))
})

const flowEdges = computed(() => {
  const nodeMap = new Map(props.nodes.map(node => [node.id, node]))
  return props.edges.map(edge => {
    const sourceNode = nodeMap.get(edge.source)
    const isHighlighted = edge.source === props.selectedId || edge.target === props.selectedId
    const isRouteEdge = sourceNode?.kind === 'ROUTE'
    const stroke = isHighlighted
      ? 'var(--workbench-accent, #4f46e5)'
      : isRouteEdge
        ? '#ea580c'
        : 'var(--workbench-text-muted, #64748b)'
    const label = buildEdgeLabel(edge, nodeMap)
    const description = t('dfDagCanvas.edge', {
      source: `${edge.source} · ${edge.sourcePort || 'out'}`,
      target: `${edge.target} · ${edge.targetPort || 'in'}`
    }) + (label ? ` (${label})` : '')
    return {
      id: edge.id, type: 'etl', source: edge.source, target: edge.target,
      sourceHandle: edge.sourcePort || 'out', targetHandle: edge.targetPort || 'in',
      label, data: { description }, ariaLabel: description,
      domAttributes: { 'data-vfc-edge-id': edge.id },
      markerEnd: { type: MarkerType.ArrowClosed, color: stroke },
      style: { stroke, strokeWidth: isHighlighted ? 3 : 2 }
    }
  })
})

function nodeBox(card) {
  const position = findNode(card.id)?.computedPosition || card.position
  return { left: position.x, top: position.y, right: position.x + card.width, bottom: position.y + card.height }
}

function edgePath(edge) {
  const { sourceX: sx, sourceY: sy, targetX: tx, targetY: ty } = edge
  const start = sx + 18
  const end = tx - 18
  // Adjacent columns have a free gutter. For skip edges (e.g. A → JOIN
  // together with A → MAP → JOIN), reserve a clear horizontal lane and
  // turn only in the two gutters. Re-evaluate obstacles during node drag.
  const boxes = flowNodes.value.map(nodeBox).filter(b => b.left < Math.max(start, end) && b.right > Math.min(start, end))
  if (end > start && !boxes.some(b => b.top - 12 <= Math.max(sy, ty) && b.bottom + 12 >= Math.min(sy, ty))) {
    return getBezierPath(edge)[0]
  }
  const above = Math.min(sy, ty, ...boxes.map(b => b.top)) - 24
  const below = Math.max(sy, ty, ...boxes.map(b => b.bottom)) + 24
  const lane = sy + ty < above + below ? above : below
  return `M${sx},${sy} L${start},${sy} L${start},${lane} L${end},${lane} L${end},${ty} L${tx},${ty}`
}

function onNodeClick({ node }) {
  if (node?.id) emit('select', node.id)
}

function onNodeDoubleClick({ node, event }) {
  if (!node?.id || node.dragging || event?.target?.closest?.('.vue-flow__handle, .vfc-port-row')) return
  configureNode(node.id, event)
}

function configureNode(id, event) {
  if (event?.repeat || event?.isComposing) return
  pending.value = null
  // The parent opens the dialog and decides whether its fields are editable.
  emit('configure', String(id))
}

function onNodeDragStop({ node }) {
  if (editable.value && node?.id && node.position) {
    manualPositions.set(node.id, { x: Math.round(node.position.x), y: Math.round(node.position.y) })
  }
}

function moveNode(event, id) {
  if (!editable.value) return
  const step = event.shiftKey ? 40 : 10
  const offset = { ArrowLeft: [-step, 0], ArrowRight: [step, 0], ArrowUp: [0, -step], ArrowDown: [0, step] }[event.key]
  if (!offset) return
  event.preventDefault()
  event.stopPropagation()
  const { x, y } = flowNodes.value.find(n => n.id === id).position
  manualPositions.set(id, { x: x + offset[0], y: y + offset[1] })
  nextTick(() => revealNode(id, true))
}

function choosePort(id, port) {
  if (!editable.value) return
  if (port.type === 'source') {
    pending.value = pending.value?.source === id && pending.value.sourceHandle === port.id
      ? null : { source: id, sourceHandle: port.id }
  } else if (pending.value) {
    onConnect({ ...pending.value, target: id, targetHandle: port.id })
  }
}

function onConnect(params) {
  pending.value = null
  if (!editable.value) return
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
  manualPositions.clear()
  nextTick(() => fitCanvas())
}

function focusNode(id, zoom) {
  const node = flowNodes.value.find(n => n.id === id) || flowNodes.value[0]
  if (node) setCenter(node.position.x + node.width / 2, node.position.y + node.height / 2, { zoom })
}

function revealNode(id, moving = false) {
  const node = flowNodes.value.find(n => n.id === id)
  if (!node || !canRenderVueFlow) return
  const { width, height } = dimensions.value
  const { x, y, zoom } = viewport.value
  const left = node.position.x * zoom + x
  const top = node.position.y * zoom + y
  const right = left + node.width * zoom
  const bottom = top + node.height * zoom
  // A click or restored dialog focus on a partially visible node isn't a
  // navigation request. Still bring off-screen Tab stops into view.
  if (!moving && left < width && top < height && right > 0 && bottom > 0) return
  if (left < 8 || top < 8 || right > width - 8 || bottom > height - 8) {
    focusNode(id, Math.min(zoom, (width - 24) / node.width, (height - 24) / node.height))
  }
}

// Follow size changes only while the user is still looking at our fitted view.
// Vue Flow also changes the viewport on wheel, touch, minimap and keyboard input.
let lastFit = null
function fitCanvas(initial = false) {
  const cards = flowNodes.value
  const { width, height } = dimensions.value
  if (!canRenderVueFlow || !cards.length || !width || !height) return
  const left = Math.min(...cards.map(n => n.position.x)) - 24
  const right = Math.max(...cards.map(n => n.position.x + n.width)) + 24
  const top = Math.min(...cards.map(n => n.position.y)) - 36
  const bottom = Math.max(...cards.map(n => n.position.y + n.height)) + 36
  const zoom = Math.max(minZoom, Math.min(1.15, width / (right - left), height / (bottom - top)))
  // Honor a deliberate fit-all request. On first open, avoid rendering a
  // large workflow as an illegible thumbnail on a narrow screen.
  let view = { x: (width - (left + right) * zoom) / 2, y: (height - (top + bottom) * zoom) / 2, zoom }
  if (initial && zoom < 0.65) {
    const node = cards.find(card => card.id === props.selectedId) || cards[0]
    const readableZoom = 0.85
    view = {
      x: width / 2 - (node.position.x + node.width / 2) * readableZoom,
      y: height / 2 - (node.position.y + node.height / 2) * readableZoom,
      zoom: readableZoom
    }
  }
  lastFit = { ...view, initial }
  setViewport(view)
}

const topology = computed(() => JSON.stringify([
  flowNodes.value.map(n => [n.id, n.data.inputs, n.data.outputs]),
  props.edges.map(e => [e.source, e.sourcePort, e.target, e.targetPort]), editable.value
]))
watch(topology, async () => {
  pending.value = null
  const ids = flowNodes.value.map(n => n.id)
  for (const id of manualPositions.keys()) if (!ids.includes(id)) manualPositions.delete(id)
  await nextTick()
  if (canRenderVueFlow) updateNodeInternals(ids)
}, { flush: 'post' })

// After folding a sidebar or rotating a device, keep a clipped selection
// reachable. A scrollbar change or opening a dialog must not reset the view.
let widest = 0, tallest = 0
// A new pan, zoom or recenter starts a new resize baseline. Do not compare a
// later scrollbar change to the largest size the canvas ever had.
watch([() => viewport.value.x, () => viewport.value.y, () => viewport.value.zoom], () => {
  widest = dimensions.value.width
  tallest = dimensions.value.height
}, { flush: 'sync' })
watch([() => dimensions.value.width, () => dimensions.value.height], ([w, h]) => {
  if (!w || !h) return
  const { x, y, zoom } = viewport.value
  if (lastFit && x === lastFit.x && y === lastFit.y && zoom === lastFit.zoom) {
    fitCanvas(lastFit.initial)
    return
  }
  lastFit = null
  if (mapOpen.value) return
  widest = Math.max(widest, w)
  tallest = Math.max(tallest, h)
  // A continuous resize can arrive as many individually tiny steps. Rescue a
  // selection only if the resize clipped it, not if the user panned away.
  if (widest - w <= 32 && tallest - h <= 32) return
  const node = flowNodes.value.find(card => card.id === props.selectedId)
  if (!node) return
  const left = node.position.x * zoom + x
  const top = node.position.y * zoom + y
  const right = left + node.width * zoom
  const bottom = top + node.height * zoom
  if (left >= 0 && top >= 0 && right <= widest && bottom <= tallest && (right > w || bottom > h)) {
    revealNode(node.id, true)
  }
}, { flush: 'post', immediate: true })

// Re-measuring handles (including read-only UNION ports) and resize events
// from dialog scroll locks must not overwrite the user's pan and zoom.
watch(() => JSON.stringify([
  props.nodes.map(n => n.id),
  props.edges.map(e => [e.source, e.target])
]), () => fitCanvas(true), { flush: 'post' })
watch(() => dimensions.value.width > 0 && dimensions.value.height > 0, ready => {
  if (ready) fitCanvas(true)
}, { flush: 'post' })
</script>

<style scoped>
.visual-flow-canvas {
  container-type: inline-size;
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  min-height: 0;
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
  gap: 6px 12px;
  padding: 8px 12px;
  background: var(--workbench-panel, #ffffff);
  border-bottom: 1px solid var(--workbench-border, var(--el-border-color-lighter, #ebeef5));
  flex-wrap: wrap;
}
.vfc-legend {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 14px;
  font-size: 12px;
  color: var(--workbench-text-regular, #334155);
}
.is-source, .role-source { --role-base: #2563eb; }
.is-transform, .role-transform { --role-base: #4f46e5; }
.is-merge, .role-merge { --role-base: #7c3aed; }
.is-subflow, .role-subflow { --role-base: #d97706; }
.is-route, .role-route { --role-base: #ea580c; }
.is-sink, .role-sink { --role-base: #059669; }
.vfc-node, .vfc-dot, .vfc-fallback-node {
  --role-color: color-mix(in srgb, var(--role-base) 76%, var(--workbench-text, #0f172a));
}
.vfc-dot {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}
.vfc-dot::before {
  content: '';
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--role-color);
}
.vfc-actions, .vfc-guide {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.vfc-actions {
  flex-wrap: wrap;
  margin-inline-start: auto;
}
.vfc-actions button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
}
.vfc-actions svg { width: 15px; height: 15px; }
.vfc-guide {
  order: 1;
  flex: 1 0 100%;
  gap: 8px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--workbench-text-muted, #475569);
}
.vfc-guide button { flex-shrink: 0; }
.vfc-guide [role="status"] {
  display: -webkit-box;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
  overflow-wrap: anywhere;
  overflow: hidden;
  color: var(--workbench-text-regular, #334155);
}
.vfc-instruction {
  padding-inline-start: 8px;
  border-inline-start: 1px solid var(--workbench-border, #cbd5e1);
}
.vfc-actions button, .vfc-guide button {
  cursor: pointer;
  min-width: 32px;
  height: 32px;
  border-radius: 6px;
  padding: 0 8px;
  font: inherit;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  color: var(--workbench-text-regular, #334155);
  background: var(--workbench-panel, #fff);
  border: 1px solid var(--workbench-border, #cbd5e1);
}
.vfc-zoom { display: flex; }
.vfc-zoom button:first-child { border-radius: 6px 0 0 6px; font-size: 17px; }
.vfc-zoom button:last-child { border-radius: 0 6px 6px 0; font-size: 17px; }
.vfc-zoom button[title] {
  min-width: 54px;
  border-radius: 0;
  border-inline: 0;
  font-weight: 600;
  background: var(--workbench-panel-muted, #f1f5f9);
}
.vfc-actions button[aria-pressed='true'], .vfc-actions button:enabled:hover, .vfc-guide button:hover {
  background: var(--workbench-accent-soft, #eef2ff);
  color: var(--workbench-accent, #4338ca);
}
.vfc-actions button[aria-pressed='true'] { border-color: currentColor; }
.vfc-actions button:disabled { cursor: default; opacity: 0.5; }
.visual-flow-canvas button:focus-visible, .visual-flow-canvas .vfc-handle:focus-visible {
  outline: 2px solid var(--workbench-focus, #4f46e5);
  outline-offset: 3px;
}
.vfc-stage {
  display: flex;
  flex: 1;
  min-width: 0;
  min-height: 0;
  position: relative;
}
.vfc-stage :deep(.vue-flow) {
  flex: 1;
  min-width: 0;
  min-height: 0;
  height: 100%;
  background: var(--workbench-page, #f8fafc);
}
.vfc-stage :deep(.vue-flow__edge-path) { stroke-linejoin: round; }
.vfc-stage :deep(.vue-flow__connection-path) {
  stroke: var(--workbench-accent, #4f46e5);
  stroke-width: 2px;
  stroke-dasharray: 6 4;
}
.vfc-map {
  position: relative;
  flex-shrink: 0;
  width: 144px;
  display: grid;
  place-items: center;
  background: var(--workbench-panel, #fff);
  border-left: 1px solid var(--workbench-border, #cbd5e1);
}
.vfc-map :deep(.vue-flow__minimap) {
  position: static;
  margin: 0;
  transform: none;
  background: var(--workbench-panel, #fff);
}
@container (max-width: 920px) {
  .vfc-legend, .vfc-instruction { display: none; }
  .vfc-guide { order: 0; flex: 1; }
}
@container (max-width: 670px) {
  .vfc-actions button span { display: none; }
  .vfc-actions button { padding: 0 5px; }
}
@container (max-width: 530px) {
  .vfc-toolbar { padding: 6px 8px 8px; }
  .vfc-guide { flex-basis: 100%; }
  .vfc-actions { margin-inline-start: 0; }
  .vfc-stage { flex-direction: column; }
  .vfc-map { width: 100%; border-left: 0; border-top: 1px solid var(--workbench-border, #cbd5e1); }
}
@container (max-width: 257px) {
  .vfc-actions { gap: 3px; }
  .vfc-actions button { min-width: 28px; }
  .vfc-zoom button[title] { min-width: 48px; }
}
.vfc-node {
  position: relative;
  box-sizing: border-box;
  height: 100%;
  border-radius: 9px;
  background: var(--workbench-panel, #ffffff);
  box-shadow: inset 0 3px var(--role-color), inset 0 0 0 1px var(--workbench-border, #cbd5e1), 0 3px 8px rgb(15 23 42 / 8%);
}
.vfc-node:hover { outline: 1px solid var(--role-color); }
.vfc-node.is-selected {
  outline: 2px solid var(--workbench-accent, #4f46e5);
  background: var(--workbench-accent-soft, #eef2ff);
  box-shadow: 0 0 0 5px color-mix(in srgb, var(--workbench-accent, #4f46e5) 16%, transparent);
}
.vfc-node-body {
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  justify-content: center;
  width: 100%;
  height: 80px;
  padding: 8px 17px 5px;
  background: transparent;
  border: 0;
  border-radius: inherit;
  text-align: left;
  cursor: inherit;
  font: inherit;
  line-height: 1.35;
}
.vfc-node .vfc-node-body:focus-visible { outline-offset: -5px; }
.vfc-node-head {
  min-width: 0;
  max-width: 100%;
  display: flex;
  align-items: center;
  gap: 5px;
  margin-bottom: 3px;
}
.vfc-node-head svg {
  flex: none;
  width: 15px;
  height: 15px;
  color: var(--role-color);
}
.vfc-node-kind, .vfc-node-badge {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-node-kind {
  font-size: 12px;
  font-weight: 600;
  color: var(--workbench-text-regular, #334155);
}
.vfc-node-badge {
  margin-inline-start: auto;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--workbench-accent-soft, #eef2ff);
  color: var(--workbench-accent, #4338ca);
  font-weight: 600;
}
.vfc-node-title {
  max-width: 100%;
  font-size: 15px;
  font-weight: 650;
  color: var(--workbench-text, #0f172a);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-node-summary {
  max-width: 100%;
  margin-top: 2px;
  font-size: 12px;
  color: var(--workbench-text-regular, #334155);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-port-row {
  position: absolute;
  inset-inline: 17px;
  transform: translateY(-50%);
  padding-inline: 6px;
  border-radius: 5px;
  background: var(--workbench-panel-muted, #f1f5f9);
  color: var(--workbench-text-regular, #334155);
  font-size: 12px;
  line-height: 24px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vfc-port-row.source { text-align: right; box-shadow: inset -2px 0 var(--role-color); }
.vfc-port-row.target { text-align: left; box-shadow: inset 2px 0 var(--role-color); }
.vfc-node .vfc-handle {
  box-sizing: border-box;
  width: 22px;
  height: 22px;
  background: var(--role-color);
  border: 4px solid var(--workbench-panel, #fff);
  box-shadow: 0 0 0 1px var(--role-color);
}
/* Vue Flow also derives a positional class from the handle id. In
   particular JOIN's target named 'right' must still be on the left. */
.vfc-node .vfc-handle.target { left: 0; right: auto; bottom: auto; transform: translate(-50%, -50%); }
.vfc-node .vfc-handle.source { right: 0; left: auto; bottom: auto; transform: translate(50%, -50%); }
.vfc-node .vfc-handle.target::after {
  content: '';
  position: absolute;
  inset: 3px;
  border-radius: 50%;
  background: var(--workbench-panel, #fff);
  pointer-events: none;
}
.vfc-node .vfc-handle.connectable:hover, .vfc-node .vfc-handle.is-pending {
  border-width: 2px;
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--role-color) 32%, transparent);
}
.vfc-fallback {
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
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
  min-width: min(168px, 100%);
  max-width: min(220px, 100%);
  box-sizing: border-box;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1.5px solid var(--workbench-border, #cbd5e1);
  border-left: 4px solid var(--role-color);
  background: var(--workbench-panel, #ffffff);
  color: var(--workbench-text, #0f172a);
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  text-align: left;
  cursor: pointer;
}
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
  max-width: 100%;
  overflow-wrap: anywhere;
  border-radius: 6px;
  font-size: 12px;
  background: var(--workbench-panel-muted, #f1f5f9);
  border: 1px solid var(--workbench-border, #e2e8f0);
  color: var(--workbench-text-regular, #334155);
}
</style>
