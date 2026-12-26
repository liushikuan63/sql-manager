<template>
  <Panel position="bottom-right" class="graph-view-controls">
    <el-button
      text :icon="Minus" :disabled="viewport.zoom <= minZoom"
      :aria-label="t('dfDagCanvas.zoomOut')" :title="t('dfDagCanvas.zoomOut')" @click="zoomOut()"
    />
    <el-button
      text class="zoom-level" :title="t('dfDagCanvas.actualSize')"
      :aria-label="zoomLabel + ' · ' + t('dfDagCanvas.actualSize')" @click="focusNode()"
    >{{ zoomLabel }}</el-button>
    <el-button
      text :icon="Plus" :disabled="viewport.zoom >= maxZoom"
      :aria-label="t('dfDagCanvas.zoomIn')" :title="t('dfDagCanvas.zoomIn')" @click="zoomIn()"
    />
    <el-button
      text :icon="FullScreen" :aria-label="t('jobs.canvas.fitView')"
      :title="t('jobs.canvas.fitView')" @click="fitView()"
    />
  </Panel>
</template>

<script setup>
import { computed } from 'vue'
import { FullScreen, Minus, Plus } from '@element-plus/icons-vue'
import { Panel, useVueFlow } from '@vue-flow/core'
import { useI18n } from 'vue-i18n'

const { t } = useI18n()
const { viewport, minZoom, maxZoom, zoomIn, zoomOut, fitView, getNodes, getSelectedNodes, onNodeClick } = useVueFlow()
const zoomLabel = computed(() => Math.round(viewport.value.zoom * 100) + '%')

function focusNode(node = getSelectedNodes.value[0] || getNodes.value[0]) {
  if (node) fitView({ nodes: [node.id], minZoom: 1, maxZoom: 1 })
}

// A fitted overview on a phone can shrink text to a few pixels.
onNodeClick(({ node }) => {
  if (viewport.value.zoom < 0.65) focusNode(node)
})
</script>

<style scoped>
.graph-view-controls {
  display: flex;
  align-items: center;
  gap: 4px;
  margin: 8px;
  padding: 4px;
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: var(--workbench-radius);
  box-shadow: var(--workbench-shadow);
}
.graph-view-controls .el-button {
  margin: 0;
  width: 32px;
  padding: 0;
}
.graph-view-controls .zoom-level {
  width: 44px;
  font-size: var(--workbench-font-meta);
  font-variant-numeric: tabular-nums;
  color: var(--workbench-text-regular);
}
</style>
