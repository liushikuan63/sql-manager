<template>
  <el-card shadow="never" class="file-dag-editor" data-testid="file-dag-editor">
    <template #header>
      <div class="dag-heading">
        <h2>{{ t('jobs.dag.title') }}</h2>
        <dl class="dag-counts" data-testid="dag-counts">
          <div><dt>{{ t('jobs.dag.nodeCount') }}</dt><dd>{{ definition.nodes.length }}<span> / 32</span></dd></div>
          <div><dt>{{ t('jobs.dag.edgeCount') }}</dt><dd>{{ definition.edges.length }}<span> / 64</span></dd></div>
          <div><dt>{{ t('dfDagLinks.sources') }}</dt><dd>{{ sourceCount }}<span> / 8</span></dd></div>
        </dl>
        <p class="dag-status" :class="{ invalid: !publishValid }" role="status" data-testid="dag-status">{{ t(publishValid ? 'jobs.dag.topologyValid' : 'jobs.dag.needsAttention') }}</p>
        <button v-if="issues.length" type="button" class="dag-chip dag-review" :aria-controls="`${quickId}-issues`" @click="issueList?.focus()">{{ t('dfDagLinks.review') }} · {{ issues.length }}</button>
        <div class="dag-history" role="group" :aria-label="t('jobs.dag.history')">
          <el-button :disabled="disabled || !canUndo" data-testid="dag-undo" @click="undo">{{ t('jobs.dag.undo') }}</el-button>
          <el-button :disabled="disabled || !canRedo" data-testid="dag-redo" @click="redo">{{ t('jobs.dag.redo') }}</el-button>
        </div>
      </div>
    </template>
    <div class="dag-workspace">
      <fieldset class="dag-controls dag-quick">
        <legend class="dag-sr">{{ t('dfDagLinks.quick') }}</legend>
        <div class="dag-chips">
          <label class="dag-picker">
            <span class="dag-sr">{{ t('jobs.dag.selectedNode') }}</span>
            <select ref="nodePicker" v-model="selectedId" data-testid="dag-selected-node" :aria-label="t('jobs.dag.selectedNode')" :aria-describedby="pickerHintId" @keydown.enter.prevent="openById(selectedId)">
              <option v-for="node in definition.nodes" :key="node.id" :value="node.id">{{ node.id }} · {{ kindLabel(node.kind) }}</option>
            </select>
          </label>
          <button type="button" class="dag-command dag-apply" :disabled="!selectedNode" aria-haspopup="dialog" data-testid="dag-configure" :title="t('dfDagLinks.keyboard')" @click="openById(selectedId)">
            {{ t('dfDagLinks.configure') }}
          </button>
          <button type="button" class="dag-command dag-toggle-tools" :aria-controls="`${quickId}-tools`" :aria-expanded="toolsOpen" @click="toggleTools">
            {{ t('dfDagLinks.tools') }} <span aria-hidden="true">{{ toolsOpen ? '▴' : '▾' }}</span>
          </button>
          <div :id="`${quickId}-tools`" class="dag-tools" :class="{ expanded: toolsOpen }">
            <button v-for="name in quickActions" :key="name" type="button" :disabled="disabled" class="dag-command" :aria-expanded="activeAction === name" :aria-controls="quickId" :data-testid="`dag-quick-${name}`" @click="chooseAction(name, $event.currentTarget)">
              {{ t(`dfDagLinks.actions.${name}`) }}
            </button>
          </div>
        </div>
        <div v-show="activeAction" :id="quickId" class="dag-command-body" @keydown.esc.stop.prevent="closeAction">
          <template v-if="activeAction">
            <p v-if="sinkPath && activeAction !== 'source'" class="dag-hint">{{ t('dfDagLinks.sinkAnchor', { node: sinkPath.source, port: outlet }) }}</p>
            <div class="dag-toolbar">
              <label v-if="activeAction === 'source'">{{ t('dfDagLinks.sources') }}
                <select v-model="sourceKind" data-testid="dag-source-kind"><option v-for="kind in sourceKinds" :key="kind" :value="kind">{{ kindLabel(kind) }}</option></select>
              </label>
              <label v-if="activeAction === 'source' && availableInputs.length">{{ t('dfDagLinks.sourceInput') }}
                <select v-model="sourceInput" data-testid="dag-source-input">
                  <option value="">{{ t('dfDagLinks.independent') }}</option>
                  <option v-for="port in availableInputs" :key="port" :value="port">{{ selectedId }} · {{ port }}</option>
                </select>
              </label>
              <label v-if="anchor?.kind === 'ROUTE' && !sinkPath && activeAction !== 'source'">{{ t('jobs.route.branchPort') }}
                <select v-model="outlet" data-testid="dag-outlet">
                  <option v-for="port in outputPorts(selectedNode)" :key="port" :value="port">{{ outletLabel(selectedNode, port) }}</option>
                </select>
              </label>
              <label v-if="canInsert">{{ t('dfDagLinks.path') }}
                <select v-model="pathId" data-testid="dag-path">
                  <option value="">{{ t('dfDagLinks.branch') }}</option>
                  <option v-for="edge in paths" :key="edge.id" :value="edge.id">{{ t('dfDagLinks.before', { node: edge.target, port: edge.targetPort }) }}</option>
                </select>
              </label>
              <label v-if="activeAction === 'transform'">{{ t('dfDagLinks.groups.transform') }}
                <select v-model="transformKind" data-testid="dag-transform-kind"><option v-for="kind in transforms" :key="kind" :value="kind">{{ kindLabel(kind) }}</option></select>
              </label>
              <label v-if="activeAction === 'target'">{{ t('dfDagLinks.groups.target') }}
                <select v-model="targetKind" data-testid="dag-target-kind"><option v-for="kind in targetKinds" :key="kind" :value="kind">{{ kindLabel(kind) }}</option></select>
              </label>
              <label v-if="['merge', 'convert'].includes(activeAction)">{{ t('dfDagLinks.groups.merge') }}
                <select v-model="mergeKind" :data-testid="`dag-${activeAction}-kind`">
                  <option v-for="kind in mergeOptions" :key="kind" :value="kind">{{ t(`dfDagLinks.methods.${kind}`) }}</option>
                </select>
              </label>
              <label v-if="activeAction === 'merge'">{{ t('dfDagLinks.other') }}
                <select v-model="otherStream" data-testid="dag-other-stream">
                  <option value="" disabled>{{ t('dfDagLinks.pickStream') }}</option>
                  <option v-for="stream in streams" :key="stream.key" :value="stream.key">{{ stream.label }}</option>
                </select>
              </label>
              <label v-if="activeAction === 'connect'">{{ t('dfDagLinks.destination') }}
                <select v-model="destination" data-testid="dag-destination">
                  <option value="" disabled>{{ t(destinations.length ? 'dfDagLinks.pickInput' : 'dfDagLinks.noInput') }}</option>
                  <option v-for="item in destinations" :key="item.key" :value="item.key">{{ item.label }}</option>
                </select>
              </label>
              <button type="button" class="dag-command dag-apply" :disabled="!canApply" :data-testid="`dag-apply-${activeAction}`" @click="runQuickAction">{{ t(`dfDagLinks.apply.${activeAction}`) }}</button>
            </div>
            <p v-if="activeAction === 'convert'" class="dag-caution" data-testid="dag-convert-warning">{{ t(convertible ? 'dfDagLinks.convertWarning' : 'dfDagLinks.errors.twoInputs') }}</p>
            <p v-else-if="activeAction === 'route' && pathId" class="dag-caution">{{ t('dfDagLinks.routeInsert') }}</p>
            <p v-else-if="activeAction === 'merge'" class="dag-hint">{{ t(`dfDagLinks.mergeHint.${mergeKind}`) }}</p>
            <p v-else-if="activeAction === 'target' || (canInsert && !pathId)" class="dag-hint">{{ t('dfDagLinks.fanout') }}</p>
          </template>
        </div>
      </fieldset>
      <p v-if="actionError" class="dag-error" role="alert" data-testid="dag-action-error">{{ t(`dfDagLinks.errors.${actionError}`) }}</p>
      <p v-if="!topologyValid" class="dag-error" role="alert" data-testid="dag-topology-error">{{ t('dfDagLinks.invalid') }}</p>
      <VisualFlowCanvas
        :nodes="canvasNodes"
        :edges="definition.edges"
        :selected-id="selectedId"
        :interactive="true"
        :readonly="disabled"
        height="max(420px, calc(100dvh - 300px))"
        @select="selectById"
        @configure="openById"
        @connect="connectEdge"
        @remove-edge="removeEdgeById"
      />
      <div class="dag-navigation">
        <div v-for="side in ['upstream', 'downstream']" :key="side" class="dag-neighbors" :data-testid="`dag-${side}`">
          <span>{{ t(`dfDagLinks.${side}`) }}</span>
          <div class="dag-chips">
            <button v-for="link in neighbors[side]" :key="link.edgeId" type="button" class="dag-chip" @click="selectNeighbor(link.id)">{{ link.label }}</button>
            <span v-if="!neighbors[side].length">—</span>
          </div>
        </div>
        <span :id="pickerHintId" class="dag-keyboard-hint">{{ t('dfDagLinks.keyboard') }}</span>
      </div>
      <div v-if="issues.length" ref="issueList" :id="`${quickId}-issues`" class="dag-issues" tabindex="-1" role="group" :aria-label="t('dfDagLinks.review')" data-testid="dag-issues">
        <span>{{ t('dfDagLinks.review') }}</span>
        <button v-for="issue in issues" :key="issue.id" type="button" class="dag-chip" @click="selectNeighbor(issue.id)">{{ issue.id }} · {{ issue.text }}</button>
      </div>
    </div>
    <fieldset :disabled="disabled" class="dag-controls">
      <legend class="dag-sr">{{ t('jobs.dag.nodeKind') }}</legend>
      <details class="dag-library">
        <summary>{{ t('dfDagLinks.library') }}</summary>
        <div class="dag-toolbar">
          <label>{{ t('jobs.dag.nodeKind') }}
            <select v-model="newKind" data-testid="dag-new-kind">
              <optgroup v-for="group in groups" :key="group.name" :label="t(`dfDagLinks.groups.${group.name}`)">
                <option v-for="kind in group.kinds" :key="kind" :value="kind">{{ kindLabel(kind) }}</option>
              </optgroup>
            </select>
          </label>
          <el-button :disabled="disabled || definition.nodes.length >= 32 || (isAnyDagSource(newKind) && sourceCount >= 8) || (isAnyDagSink(newKind) && sinkCount >= maxSinks)" data-testid="dag-add-node" @click="addNode">{{ t('jobs.dag.addNode') }}</el-button>
        </div>
      </details>
    </fieldset>
    <FlowNodeDialog v-model="settingsOpen" :title="settingsTitle">
      <fieldset v-if="selectedNode" class="dag-controls dag-node-panel" :disabled="disabled">
        <legend class="dag-sr">{{ settingsTitle }}</legend>
        <div v-if="selectedNode.kind === 'ROUTE'" class="dag-caution">
          {{ t(selectedNode.config.defaultPort === 'default' ? 'dfDagLinks.defaultHint' : 'dfDagLinks.noDefault') }}
          {{ t('dfDagLinks.routeDetach') }}
        </div>
        <p v-for="key in fieldInfo.issues" :key="key" class="dag-caution" role="status">{{ t(key) }}</p>
        <template v-if="selectedNode.kind === 'FILE_SOURCE'">
          <div class="dag-input-grid">
            <label>{{ t('jobs.file.assetId') }}<input :value="selectedNode.config.assetId || ''" data-testid="dag-file-asset" autocomplete="off" @input="updateConfig('assetId', $event.target.value)"></label>
            <label>{{ t('jobs.file.format') }}<select :value="selectedNode.config.format || 'CSV'" data-testid="dag-file-format" @change="updateConfig('format', $event.target.value)"><option v-for="format in sourceFormats" :key="format" :value="format">{{ format }}</option></select></label>
          </div>
          <p class="dag-hint">{{ t('jobs.dag.assetsHint') }}</p>
          <slot name="source-upload" :node-id="selectedNode.id" />
          <label>{{ t('jobs.dag.fieldsJson') }}<textarea :value="jsonText(selectedNode, 'fields')" rows="9" spellcheck="false" data-testid="dag-fields-json" :aria-invalid="!!parseErrors[`${selectedNode.id}:fields`]" :aria-describedby="parseErrors[`${selectedNode.id}:fields`] ? jsonErrorId : undefined" @input="updateJson(selectedNode, 'fields', $event.target.value)" /></label>
        </template>
        <template v-else-if="jdbcNode">
          <div class="dag-input-grid">
            <label>{{ t('jobs.binding.mode') }}
              <select :value="bindingMode" data-testid="dag-binding-mode" @change="changeBinding($event.target.value)">
                <option value="ID">{{ t('jobs.binding.modeId') }}</option>
                <option value="REF">{{ t('jobs.binding.modeRef') }}</option>
              </select>
            </label>
            <label v-if="bindingMode === 'REF'">{{ t('jobs.binding.ref') }}
              <input :value="selectedNode.config.dataSourceRef || ''" data-testid="dag-binding-ref" maxlength="128" autocomplete="off" @input="updateConfig('dataSourceRef', $event.target.value)">
            </label>
            <template v-else>
              <label>{{ t(jdbcSource ? 'dfDagLinks.search' : 'jobs.dag.searchSources') }}
                <input :value="sourceQuery" type="search" :data-testid="jdbcSource ? 'dag-jdbc-source-search' : 'dag-source-search'" autocomplete="off" :aria-describedby="sourcesError ? sourceErrorId : undefined" @input="searchSources($event.target.value)">
              </label>
              <label>{{ t(jdbcSource ? 'jobs.dag.jdbcSourceConnection' : 'jobs.dag.connection') }}
                <select :value="selectedNode.config.dataSourceId ?? ''" :data-testid="jdbcSource ? 'dag-jdbc-source-id' : 'dag-sink-source'" @change="pickConnection($event.target.value)">
                  <option value="">—</option>
                  <option v-if="selectedNode.config.dataSourceId != null && !sources.some(source => source.id === selectedNode.config.dataSourceId)" :value="selectedNode.config.dataSourceId">{{ t('jobs.dag.currentSource', { id: selectedNode.config.dataSourceId }) }}</option>
                  <option v-for="source in sources" :key="source.id" :value="source.id">{{ source.name }} · {{ source.dbType }}</option>
                </select>
              </label>
            </template>
          </div>
          <div v-if="bindingMode === 'ID'" class="dag-source-search" :aria-busy="sourcesLoading">
            <p v-if="sourcesLoading" class="dag-hint" role="status" data-testid="dag-sources-loading">{{ t('dfDagLinks.loadingSources') }}</p>
            <p v-if="sourcesError" :id="sourceErrorId" class="dag-error" role="alert" data-testid="dag-sources-error">{{ sourcesError }}</p>
            <p class="dag-hint" data-testid="dag-sources-hint">{{ t(jdbcSource ? 'dfDagLinks.searchHint' : 'jobs.dag.sourcesHint', { count: sources.length, total: sourcesTotal ?? sources.length }) }}</p>
          </div>
          <p v-else class="dag-hint">{{ t('jobs.binding.modeHint') }}</p>
          <div class="dag-input-grid">
            <label>{{ t('jobs.dag.schema') }}
              <input :value="selectedNode.config.schema || ''" :data-testid="jdbcSource ? 'dag-jdbc-source-schema' : 'dag-sink-schema'" :list="schemaId" autocomplete="off" @input="updateConfig('schema', $event.target.value)">
              <datalist :id="schemaId"><option v-for="name in schemas" :key="name" :value="name" /></datalist>
            </label>
            <label>{{ t(jdbcSource ? 'jobs.dag.jdbcSourceTable' : 'jobs.dag.table') }}
              <input :value="selectedNode.config.table || ''" :data-testid="jdbcSource ? 'dag-jdbc-source-table' : 'dag-sink-table'" :list="tableId" autocomplete="off" @input="updateConfig('table', $event.target.value)">
              <datalist :id="tableId"><option v-for="name in tables" :key="name" :value="name" /></datalist>
            </label>
            <label v-if="jdbcSource">{{ t('jobs.dag.whereCondition') }}<input :value="selectedNode.config.whereCondition || ''" data-testid="dag-jdbc-source-where" @input="updateConfig('whereCondition', $event.target.value)"></label>
            <label v-else>{{ t('jobs.writeMode') }}<select :value="selectedNode.config.writeMode || 'INSERT'" data-testid="dag-sink-write-mode" @change="updateConfig('writeMode', $event.target.value)"><option value="INSERT">{{ t('jobs.writeModes.INSERT') }}</option></select></label>
          </div>
          <div class="dag-meta" :aria-busy="loading">
            <div class="dag-chips">
              <strong>{{ t('dfDagLinks.columns') }} · {{ columns.length }}</strong>
              <button type="button" class="dag-chip" :disabled="disabled || loading" data-testid="dag-meta-reload" @click="reload()">{{ t('dfDagLinks.reload') }}</button>
              <span v-if="loading" role="status">{{ t('dfDagLinks.loading') }}</span>
            </div>
            <p v-if="error" class="dag-error" role="alert" data-testid="dag-meta-error">{{ error }}</p>
            <div v-if="columns.length" class="dag-chips dag-columns" data-testid="dag-meta-columns"
              role="region" :aria-label="t('dfDagLinks.columns')" tabindex="0">
              <span v-for="column in columns" :key="column.name">{{ column.name }} <small>{{ column.type }}</small></span>
            </div>
            <p v-else-if="!loading && !error" class="dag-hint">{{ t('dfDagLinks.manual') }}</p>
          </div>
          <template v-if="!jdbcSource">
            <TargetTableCreation :key="selectedId" :node-id="selectedId" :config="selectedNode.config"
              :active="active && settingsOpen" :disabled="disabled" :actions="tableActions" :fields="fieldInfo.inputs.in || []"
              :dialect="sinkDialect(selectedNode.config)" @change="changeTableCreation" />
            <details class="dag-limits"><summary>{{ t('jobs.workspace.limits') }}</summary><div class="dag-input-grid">
              <label v-for="key in budgetKeys" :key="key">{{ t(`jobs.budget.${key}`) }}<input type="number" :value="selectedNode.config[key]" min="1" step="1" :data-testid="`dag-budget-${key}`" @input="updateConfig(key, Number($event.target.value))"></label>
            </div></details>
            <p class="dag-hint">{{ selectedNode.config.writeMode || 'INSERT' }} · {{ t(modern ? 'dfDagLinks.preflight' : 'jobs.dag.preflightHint') }}</p>
          </template>
        </template>
        <p v-else-if="selectedNode.kind === 'UNION_ALL'" class="dag-hint">{{ t(modern ? 'dfDagLinks.mergeHint.UNION_ALL' : 'jobs.dag.unionHint') }}</p>
        <template v-else-if="rowEditors.length">
          <p v-if="selectedNode.kind === 'LOOKUP'" class="dag-hint" data-testid="dag-lookup-hint">{{ t(modern ? 'dfDagLinks.mergeHint.LOOKUP' : 'jobs.dag.lookupHint') }}</p>
          <p v-else-if="selectedNode.kind === 'JOIN'" class="dag-hint" data-testid="dag-join-hint">{{ t(modern ? 'dfDagLinks.mergeHint.JOIN' : 'jobs.dag.joinHint') }}</p>
          <p v-else class="dag-hint" data-testid="dag-subflow-hint">{{ t('jobs.dag.subflowHint') }}</p>
          <div v-for="editor in rowEditors" :key="editor.key" class="dag-block" :data-testid="`${editor.prefix}-block`">
            <h4>{{ t(editor.title) }}</h4>
            <div class="dag-rows">
              <div v-for="(row, index) in configRows(editor.key)" :key="`${editor.key}_${index}`" class="dag-row">
                <label v-for="field in editor.fields" :key="field.name">
                  {{ t(field.label) }}
                  <input :value="row[field.name]" :list="fieldList(field.name)" autocomplete="off" :aria-label="`${t(field.label)} ${index + 1}`" :data-testid="`${field.testid}-${index}`" @input="updateRow(editor.key, index, field.name, $event.target.value)">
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
            :number-drafts="numberDrafts"
            @update:number-drafts="updateNumberDrafts"
            :field-info="fieldInfo"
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
        <div v-if="mergeKinds.includes(selectedNode.kind)" class="dag-field-lists" data-testid="dag-input-fields"
          role="region" :aria-label="t('jobs.chain.inputFields')" tabindex="0">
          <div v-for="edge in incoming" :key="edge.id" class="dag-field-row">
            <strong>{{ edge.targetPort }} · {{ edge.source }}</strong>
            <span>{{ fieldInfo.inputs[edge.targetPort]?.join(' · ') || t('dfDagLinks.unknown') }}</span>
          </div>
          <datalist v-for="(names, port) in fieldInfo.inputs" :id="fieldList(port)" :key="port">
            <option v-for="name in names" :key="name" :value="name" />
          </datalist>
          <datalist :id="fieldList('as')"><option v-for="name in fieldInfo.targets" :key="name" :value="name" /></datalist>
        </div>
        <div v-if="fieldInfo.output.length && !jdbcNode" class="dag-field-row dag-output-fields" data-testid="dag-output-fields"
          role="region" :aria-label="t('dfDagLinks.output')" tabindex="0">
          <strong>{{ t('dfDagLinks.output') }}</strong><span>{{ fieldInfo.output.join(' · ') }}</span>
        </div>
        <p v-if="Object.keys(parseErrors).some(key => key.startsWith(`${selectedNode.id}:`))" :id="jsonErrorId" class="dag-error" role="alert">{{ t('jobs.dag.invalidJson') }}</p>
        <div class="dag-remove">
          <el-button :disabled="disabled || (isAnyDagSink(selectedNode.kind) && sinkCount <= 1)" data-testid="dag-remove-node" @click="removeNode">{{ t('dfDagLinks.removeNode') }}</el-button>
        </div>
      </fieldset>
    </FlowNodeDialog>
    <details class="dag-connections">
      <summary>{{ t('jobs.dag.edges') }} · {{ definition.edges.length }}</summary>
      <fieldset :disabled="disabled" class="dag-controls">
      <div class="dag-toolbar"><el-button :disabled="disabled || definition.edges.length >= 64" data-testid="dag-add-edge" @click="addEdge">{{ t('jobs.dag.addEdge') }}</el-button></div>
      <ul class="dag-edges">
        <li v-for="(edge, index) in definition.edges" :key="edge.id" class="dag-edge" :data-edge-id="edge.id">
          <code>{{ edge.id }}</code>
          <label>{{ t('jobs.dag.from') }}<select :value="edge.source" :aria-label="`${t('jobs.dag.from')} ${edge.id}`" @change="updateEdge(index, 'source', $event.target.value)"><option value="">—</option><option v-for="node in definition.nodes.filter(item => !isAnyDagSink(item.kind))" :key="node.id" :value="node.id">{{ node.id }}</option></select></label>
          <label v-if="isRoute(edge.source)">{{ t('jobs.route.branchPort') }}
            <select :value="edge.sourcePort" :aria-invalid="!sourcePorts(edge.source).includes(edge.sourcePort)" :aria-label="`${t('jobs.route.branchPort')} ${edge.id}`" @change="updateEdge(index, 'sourcePort', $event.target.value)">
              <option v-for="port in sourcePorts(edge.source)" :key="port" :value="port">{{ port }}</option>
            </select>
          </label>
          <label>{{ t('jobs.dag.to') }}<select :value="edge.target" :aria-label="`${t('jobs.dag.to')} ${edge.id}`" @change="updateEdge(index, 'target', $event.target.value)"><option value="">—</option><option v-for="node in definition.nodes.filter(item => !isAnyDagSource(item.kind))" :key="node.id" :value="node.id">{{ node.id }}</option></select></label>
          <label>{{ t('jobs.dag.port') }}<select :value="edge.targetPort" :aria-label="`${t('jobs.dag.port')} ${edge.id}`" @change="updateEdge(index, 'targetPort', $event.target.value)"><option v-for="port in ports(edge.target)" :key="port" :value="port">{{ port }}</option></select></label>
          <el-button :disabled="disabled" :aria-label="`${t('common.delete')} ${edge.id}`" @click="removeEdge(index)">{{ t('common.delete') }}</el-button>
        </li>
      </ul>
      </fieldset>
    </details>
    <details class="dag-help"><summary>{{ t('jobs.workspace.capabilities') }}</summary><p class="dag-hint">{{ t(modern ? 'dfDagLinks.help' : 'jobs.dag.hint') }}</p></details>
  </el-card>
</template>

<script setup>
import { computed, getCurrentInstance, nextTick, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { cloneJson, fileDagExtendedTransforms, fileDagNodeKinds, fileDagOrder, isAnyDagSink, isAnyDagSource, isWorkflowV7Dag, joinTypes, lookupMissingActions, outboundSinkKinds, parseFileDagJson, sourceFormats, validFileDagConfig } from './flowDefinition'
import { dagAction, edgeIssue, freeInputs, inputPorts, mergeKinds, nextId, outputPorts } from './dagActions'
import { dagFields } from './dagFields'
import { useDagMetadata } from './useDagMetadata'
import VisualFlowCanvas from './VisualFlowCanvas.vue'
import FlowNodeDialog from './FlowNodeDialog.vue'
import TargetTableCreation from './TargetTableCreation.vue'
import { setTableCreation, tableCreationError } from './tableCreation'
import DagNodeConfigForm from './DagNodeConfigForm.vue'

const props = defineProps({
  definition: { type: Object, required: true },
  active: { type: Boolean, default: true },
  tableActions: { type: Object, default: null },
  initialSelectedId: { type: String, default: '' },
  sources: { type: Array, default: () => [] },
  sourcesLoading: Boolean,
  sourcesError: { type: String, default: '' },
  sourcesTotal: { type: Number, default: undefined },
  secrets: { type: Array, default: () => [] },
  disabled: Boolean
})
const emit = defineEmits(['update:definition', 'validity', 'publish-validity', 'pending-input', 'dialog-deactivated', 'search-sources'])
const { t, te } = useI18n()
function kindLabel(kind) { return te(`dfNodeKinds.${kind}`) ? t(`dfNodeKinds.${kind}`) : kind }
const instanceId = getCurrentInstance().uid
const jsonErrorId = `dag-json-error-${instanceId}`
const sourceErrorId = `dag-source-error-${instanceId}`
const modern = computed(() => isWorkflowV7Dag(props.definition))
const maxSinks = computed(() => modern.value ? 8 : 4)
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
const selectedId = ref(props.definition.nodes.find(n => n.id === props.initialSelectedId)?.id || props.definition.nodes[0]?.id || '')
const jsonBuffers = reactive({})
const parseErrors = reactive({})
const numberDrafts = ref(new Map())
const numberErrors = computed(() => new Set([...numberDrafts.value.values()].filter(d => d.invalid).map(d => d.nodeId)))
function updateNumberDrafts(drafts) {
  if (props.disabled) return
  for (const [key, draft] of drafts) {
    if (draft.invalid && numberDrafts.value.get(key)?.text !== draft.text) redoStack.value = []
  }
  numberDrafts.value = drafts
}
const selectedNode = computed(() => props.definition.nodes.find(node => node.id === selectedId.value))
const schemaId = `dag-schema-options-${instanceId}`
const tableId = `dag-table-options-${instanceId}`
const meta = useDagMetadata(computed(() => props.definition), selectedId, computed(() => props.disabled))
const { schemas, tables, columns, loading, error, reload } = meta
const fields = computed(() => dagFields(props.definition, meta.columnsByNode.value))
const fieldInfo = computed(() => Object.hasOwn(fields.value, selectedId.value)
  ? fields.value[selectedId.value] : { inputs: {}, output: [], targets: [], issues: [] })
function fieldList(port) { return `dag-fields-${instanceId}-${port}` }
const jdbcSource = computed(() => selectedNode.value?.kind === 'JDBC_SOURCE')
const jdbcNode = computed(() => jdbcSource.value || selectedNode.value?.kind === 'JDBC_SINK')
const bindingMode = computed(() => selectedNode.value?.config?.dataSourceId == null &&
  typeof selectedNode.value?.config?.dataSourceRef === 'string' ? 'REF' : 'ID')

// Keep contract ordering in the advanced library. The main buttons always operate on the selection.
const sourceKinds = fileDagNodeKinds.filter(isAnyDagSource)
const targetKinds = fileDagNodeKinds.filter(isAnyDagSink)
const transforms = computed(() => [
  ...fileDagNodeKinds.filter(kind => !isAnyDagSource(kind) && !isAnyDagSink(kind) && !mergeKinds.includes(kind) && !['ROUTE', 'SUBFLOW'].includes(kind)),
  ...(modern.value ? fileDagExtendedTransforms : [])
])
const groups = computed(() => [
  { name: 'source', kinds: sourceKinds }, { name: 'transform', kinds: transforms.value },
  { name: 'merge', kinds: fileDagNodeKinds.filter(kind => mergeKinds.includes(kind)) },
  ...(modern.value ? [] : [{ name: 'nested', kinds: ['SUBFLOW'] }]),
  { name: 'route', kinds: ['ROUTE'] }, { name: 'target', kinds: targetKinds }
])
const nodePicker = ref(null)
const pickerHintId = `dag-picker-hint-${instanceId}`
const issueList = ref(null)
const settingsOpen = ref(false)
// The workspace hides tabs without unmounting their draft buffers. A hidden
// dialog must not keep its focus trap or inert lock on the rest of the page.
watch(() => props.active, active => {
  if (active || !settingsOpen.value) return
  settingsOpen.value = false
  emit('dialog-deactivated')
})
const settingsTitle = computed(() => selectedNode.value
  ? `${t('dfDagLinks.configure')} · ${selectedNode.value.id} · ${kindLabel(selectedNode.value.kind)} (${selectedNode.value.kind})`
  : t('dfDagLinks.configure'))
const quickId = `dag-actions-${instanceId}`
const toolsOpen = ref(false)
const activeAction = ref('')
function toggleTools() {
  toolsOpen.value = !toolsOpen.value
  if (!toolsOpen.value) {
    activeAction.value = ''
    actionError.value = ''
  }
}
const actionError = ref('')
const sourceKind = ref('JDBC_SOURCE')
const targetKind = ref('JDBC_SINK')
const sourceInput = ref('')
const outlet = ref('')
const pathId = ref('')
const transformKind = ref('MAP')
const mergeKind = ref('JOIN')
const otherStream = ref('')
const destination = ref('')
const quickActions = computed(() => [
  'source',
  ...(mergeKinds.includes(selectedNode.value?.kind) ? ['convert'] : []),
  ...(outputPorts(anchor.value).length ? ['transform', 'route', 'merge', 'target', 'connect'] : [])
])
const mergeOptions = computed(() => mergeKinds.filter(kind => activeAction.value !== 'convert' || kind !== selectedNode.value?.kind))
const availableInputs = computed(() => freeInputs(props.definition, selectedId.value))
const incoming = computed(() => props.definition.edges.filter(e => e.target === selectedId.value).sort((a, b) => {
  const ports = inputPorts(selectedNode.value)
  return ports.indexOf(a.targetPort) - ports.indexOf(b.targetPort)
}))
const outgoing = computed(() => props.definition.edges.filter(e => e.source === selectedId.value))
const neighbors = computed(() => ({
  upstream: incoming.value.map(e => ({ edgeId: e.id, id: e.source, label: `${e.source} · ${e.sourcePort} → ${e.targetPort}` })),
  downstream: outgoing.value.map(e => ({ edgeId: e.id, id: e.target, label: `${e.sourcePort} → ${e.target} · ${e.targetPort}` }))
}))
const convertible = computed(() => incoming.value.length === 2 && incoming.value.every((edge, i) => edge.targetPort === inputPorts(selectedNode.value)[i]))
const canInsert = computed(() => ['transform', 'route', 'merge'].includes(activeAction.value))
// A selected destination has no output: offer its sole incoming stream as the explicit anchor.
const sinkPath = computed(() => isAnyDagSink(selectedNode.value?.kind) && incoming.value.length === 1 ? incoming.value[0] : null)
const anchor = computed(() => sinkPath.value ? props.definition.nodes.find(n => n.id === sinkPath.value.source) : selectedNode.value)
const paths = computed(() => props.definition.edges.filter(e => e.source === anchor.value?.id && e.sourcePort === outlet.value))
const streams = computed(() => props.definition.nodes.flatMap(node => outputPorts(node).map(port => ({
  key: `${node.id}:${port}`, source: node.id, sourcePort: port, label: `${node.id} · ${kindLabel(node.kind)} · ${outletLabel(node, port)}`
}))))
const destinations = computed(() => props.definition.nodes.flatMap(node => freeInputs(props.definition, node.id)
  .filter(targetPort => !edgeIssue(props.definition, { source: anchor.value?.id, sourcePort: outlet.value, target: node.id, targetPort }))
  .map(port => ({ key: `${node.id}:${port}`, target: node.id, targetPort: port, label: `${node.id} · ${kindLabel(node.kind)} · ${port}` }))))
const canApply = computed(() => {
  if (props.disabled) return false
  if (activeAction.value === 'merge') return streams.value.some(stream => stream.key === otherStream.value)
  if (activeAction.value === 'connect') return destinations.value.some(item => item.key === destination.value)
  if (activeAction.value === 'convert') return convertible.value
  return true
})
function outletLabel(node, port) {
  if (port === 'default') return t('dfDagLinks.defaultPort')
  const label = node.config?.cases?.find(c => c.port === port)?.label
  return label ? `${port} · ${label}` : port
}
function selectById(id) {
  if (!props.definition.nodes.some(n => n.id === id)) return false
  selectedId.value = id
  return true
}
function selectNeighbor(id) {
  if (selectById(id)) nodePicker.value?.focus()
}
function openById(id) {
  if (props.active && selectById(id)) settingsOpen.value = true
}
let actionButton
function closeAction() {
  activeAction.value = ''
  actionError.value = ''
  actionButton?.focus()
}
function chooseAction(name, button) {
  if (props.disabled || !quickActions.value.includes(name)) return
  if (name === activeAction.value) return closeAction()
  actionButton = button
  toolsOpen.value = true
  actionError.value = ''
  activeAction.value = name
  sourceInput.value = ''
  outlet.value = sinkPath.value?.sourcePort || outputPorts(anchor.value)[0] || ''
  otherStream.value = destination.value = ''
  mergeKind.value = mergeOptions.value[0]
  pathId.value = paths.value.find(e => e.id === sinkPath.value?.id)?.id || paths.value[0]?.id || ''
}
watch(outlet, () => {
  pathId.value = paths.value.find(e => e.id === sinkPath.value?.id)?.id || paths.value[0]?.id || ''
  destination.value = ''
})
watch([selectedId, () => selectedNode.value?.kind, () => props.disabled], () => {
  activeAction.value = actionError.value = ''
  if (!groups.value.some(group => group.kinds.includes(newKind.value))) newKind.value = 'MAP'
})
function runQuickAction() {
  if (!canApply.value) return
  const source = activeAction.value === 'source' ? selectedId.value : anchor.value?.id
  const sourcePort = outlet.value
  const edgeId = pathId.value
  switch (activeAction.value) {
    case 'source': return applyAction({ type: 'add', kind: sourceKind.value, target: sourceInput.value ? source : '', targetPort: sourceInput.value })
    case 'convert': return applyAction({ type: 'convert', id: source, kind: mergeKind.value })
    case 'target': return applyAction({ type: 'append', kind: targetKind.value, source, sourcePort })
    case 'transform': case 'route': return applyAction({ type: edgeId ? 'insert' : 'append', kind: activeAction.value === 'route' ? 'ROUTE' : transformKind.value, source, sourcePort, edgeId })
    case 'merge': {
      const stream = streams.value.find(item => item.key === otherStream.value)
      return applyAction({ type: 'merge', kind: mergeKind.value, source, sourcePort, edgeId, other: stream.source, otherPort: stream.sourcePort })
    }
    case 'connect': {
      const item = destinations.value.find(item => item.key === destination.value)
      return connectEdge({ source, sourcePort, target: item.target, targetPort: item.targetPort })
    }
  }
}
function applyAction(action) {
  if (props.disabled) return
  const result = dagAction(props.definition, action)
  actionError.value = result.error || ''
  if (result.error) return
  const quick = !!activeAction.value
  activeAction.value = ''
  emit('update:definition', result.definition)
  selectedId.value = result.selected
  if (quick) nextTick(() => nodePicker.value?.focus({ preventScroll: true }))
}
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
  kindLabel: kindLabel(node.kind),
  label: node.id,
  config: node.config,
  outputs: node.kind === 'ROUTE' ? outputPorts(node) : undefined,
  summary: nodeSummary(node)
})))
function nodeSummary({ kind, config }) {
  if (kind === 'JDBC_SOURCE' || kind === 'JDBC_SINK') return [config?.schema, config?.table].filter(Boolean).join('.') || t('dfDagLinks.pickTable')
  if (kind === 'ROUTE') return t('dfDagLinks.branches', { mode: config?.matchMode, count: config?.cases?.length || 0 })
  if (kind === 'JOIN') return config?.type || 'INNER'
  if (kind === 'MAP') return t('dfDagLinks.mappingCount', { count: config?.mappings?.length || 0 })
  return config?.format || config?.topic || config?.exchange || config?.indexName || ''
}
function isRoute(nodeId) {
  return props.definition.nodes.some(node => node.id === nodeId && node.kind === 'ROUTE')
}
function sourcePorts(nodeId) {
  return outputPorts(props.definition.nodes.find(item => item.id === nodeId))
}
// Only a known, identical binding and table can be diagnosed locally. Two names or IDs
// may resolve to the same physical destination; live preflight is still authoritative.
function duplicateTargetIds(nodes) {
  const first = new Map()
  const duplicates = new Set()
  for (const { id, kind, config } of nodes) {
    if (kind !== 'JDBC_SINK' || !config?.table) continue
    const binding = config.dataSourceId ?? config.dataSourceRef?.trim()
    if (!binding) continue
    const key = JSON.stringify([binding, config.schema ?? '', config.table])
    if (first.has(key)) duplicates.add(first.get(key)).add(id)
    else first.set(key, id)
  }
  return duplicates
}
// A declared but unused branch would silently drop matched rows. Keep this
// publish-only check separate from fileDagOrder, which also accepts drafts.
const openRoutes = computed(() => {
  const missing = new Map()
  for (const node of props.definition.nodes) {
    if (node.kind !== 'ROUTE') continue
    const ports = outputPorts(node).filter(port => !props.definition.edges.some(e => e.source === node.id && e.sourcePort === port))
    if (ports.length) missing.set(node.id, ports)
  }
  return missing
})
// Localize incomplete edits without making missing/slow metadata a hard validation error.
const issues = computed(() => {
  const graph = props.definition
  const duplicates = duplicateTargetIds(graph.nodes)
  const broken = new Map()
  for (const edge of graph.edges) {
    const code = edgeIssue({ ...graph, edges: graph.edges.filter(e => e !== edge) }, edge)
    if (code) broken.set(edge.target || edge.source, `${edge.id} · ${edge.sourcePort} → ${edge.targetPort} · ${t(`dfDagLinks.errors.${code}`)}`)
  }
  return graph.nodes.flatMap(node => {
    const messages = []
    const links = graph.edges.filter(e => e.target === node.id)
    const inputs = inputPorts(node).slice(0, node.kind === 'UNION_ALL' ? Math.max(2, links.length) : undefined)
    const open = inputs.filter(port => !links.some(e => e.targetPort === port))
    if (node.kind !== 'ROUTE') open.push(...outputPorts(node).filter(port => !graph.edges.some(e => e.source === node.id && e.sourcePort === port)))
    if (open.length) messages.push(t('dfDagLinks.open', { ports: open.join(', ') }))
    if (openRoutes.value.has(node.id)) messages.push(t('dfDagLinks.routeOpen', { ports: openRoutes.value.get(node.id).join(', ') }))
    if (numberErrors.value.has(node.id)) messages.push(t('dfDagLinks.numberPending'))
    if (broken.has(node.id)) messages.push(broken.get(node.id))
    if (duplicates.has(node.id)) messages.push(t('dfDagLinks.sameTarget'))
    const creationIssue = node.kind === 'JDBC_SINK' && tableCreationError(node.config, sinkDialect(node.config))
    if (creationIssue) messages.push(t(creationIssue))
    else if (Object.keys(parseErrors).some(key => key.startsWith(`${node.id}:`)) || !validFileDagConfig(node.kind, node.config, modern.value)) messages.push(t('dfDagLinks.config'))
    else if (['JDBC_SOURCE', 'JDBC_SINK'].includes(node.kind) && (!node.config.schema || !node.config.table || (!node.config.dataSourceId && !node.config.dataSourceRef))) messages.push(t('dfDagLinks.pickTable'))
    if (Object.hasOwn(fields.value, node.id) && fields.value[node.id].issues.length) messages.push(t('dfDagLinks.checkFields'))
    return messages.length ? [{ id: node.id, text: messages.join(' · ') }] : []
  })
})
const topologyValid = computed(() => fileDagOrder(props.definition) !== null)
const pendingInput = computed(() => Object.keys(parseErrors).length > 0 || numberErrors.value.size > 0)
const editorValid = computed(() => topologyValid.value && !pendingInput.value)
// fileDagOrder also accepts historical sink limits and incomplete HTTP source drafts.
const publishValid = computed(() => editorValid.value && !openRoutes.value.size
  && props.definition.nodes.every(node => {
    if (node.kind === 'HTTP_SOURCE' || outboundSinkKinds.includes(node.kind)) return validFileDagConfig(node.kind, node.config, true)
    return true
  }))
// Observe accepted graph changes, including parent-side uploads. A save that
// echoes the same graph is not an edit and must not erase the undo branch.
watch(() => props.definition, definition => {
  if (sameDefinition(definition, observedDefinition)) return
  remember(undoStack, observedDefinition)
  redoStack.value = []
  const previousNodes = new Map(observedDefinition.nodes.map(node => [node.id, node]))
  const currentNodes = new Map(definition.nodes.map(node => [node.id, node]))
  // Resolve by port rather than case index, including changes from raw JSON.
  // Only a replaced/removed literal or node may discard its pending input.
  for (const [key, draft] of numberDrafts.value) {
    const node = currentNodes.get(draft.nodeId)
    const branch = node?.kind === 'ROUTE' ? node.config.cases.find(c => c.port === draft.port) : node?.config
    const rule = draft.path.reduce((item, part) => item?.[part], branch)
    if (node?.kind !== draft.kind || !rule || rule.value !== draft.value || ['IS_NULL', 'IS_NOT_NULL'].includes(rule.op)) {
      numberDrafts.value.delete(key)
    }
  }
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
watch([() => props.definition, parseErrors, numberDrafts], () => {
  if (!props.definition.nodes.some(node => node.id === selectedId.value)) {
    // A deleted or externally replaced node must not leave the modal editing its successor.
    settingsOpen.value = false
    selectedId.value = props.definition.nodes[0]?.id || ''
  }
  emit('pending-input', pendingInput.value)
  emit('validity', editorValid.value)
  emit('publish-validity', publishValid.value)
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
  numberDrafts.value.clear()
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
function sinkDialect(config) {
  return props.sources.find(source => source.id === config?.dataSourceId)?.dbType?.toUpperCase()
}
function changeTableCreation(policy) {
  if (selectedNode.value?.kind === 'JDBC_SINK') editSelectedConfig(config => setTableCreation(config, policy))
}
function changeBinding(mode) {
  if (!jdbcNode.value || mode === bindingMode.value || !['ID', 'REF'].includes(mode)) return
  if (mode === 'ID') updateConfig('dataSourceId', null)
  else updateConfig('dataSourceRef', '')
}
function pickConnection(value) {
  if (bindingMode.value !== 'ID' || !jdbcNode.value) return
  if (value && !props.sources.some(source => String(source.id) === value)) return
  updateConfig('dataSourceId', value === '' ? null : Number(value))
}
function updateConfig(key, value) {
  if (!selectedNode.value) return
  const binding = ['dataSourceId', 'dataSourceRef'].includes(key)
  if (selectedNode.value.config[key] === value && (!binding || (key === 'dataSourceId') === (bindingMode.value === 'ID'))) return
  editSelectedConfig(config => {
    if (binding) {
      delete config.dataSourceId
      delete config.dataSourceRef
      config.schema = ''
    }
    if (binding || key === 'schema') config.table = ''
    if (jdbcSource.value && (binding || key === 'schema' || key === 'table')) config.whereCondition = ''
    config[key] = value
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
    replaceConfig(node.id, config)
  } catch { parseErrors[key] = true }
}
function addNode() {
  applyAction({ type: 'add', kind: newKind.value })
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
  const node = props.definition.nodes.find(item => item.id === id)
  return node ? inputPorts(node) : ['in']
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
    if (key === 'target') definition.edges[index].targetPort = freeInputs({ ...definition, edges: definition.edges.filter((_, i) => i !== index) }, value)[0] || ports(value)[0]
  })
}
function removeEdge(index) { change(definition => { definition.edges.splice(index, 1) }) }
function removeEdgeById(edgeId) {
  const index = props.definition.edges.findIndex(edge => edge.id === edgeId)
  if (index >= 0) removeEdge(index)
}
function connectEdge({ source, target, sourcePort, targetPort }) {
  applyAction({ type: 'connect', source, target, sourcePort, targetPort })
}
function replaceSelectedConfig(config) {
  if (selectedNode.value) replaceConfig(selectedNode.value.id, config)
}
function replaceConfig(id, config) {
  change(definition => {
    const target = definition.nodes.find(node => node.id === id)
    if (!target) return
    // Disconnect removed ports and never attach a new one to a pre-existing
    // stale edge. Leave unrelated stale edges visible for manual repair.
    const before = target.kind === 'ROUTE' ? outputPorts(target) : null
    target.config = cloneJson(config)
    if (before) {
      const after = outputPorts(target)
      definition.edges = definition.edges.filter(edge => edge.source !== id ||
        before.includes(edge.sourcePort) === after.includes(edge.sourcePort))
    }
  })
}
</script>

<style scoped>
.file-dag-editor { min-width: 0; overflow-wrap: anywhere; }
.file-dag-editor :deep(.el-card__header) { padding: 8px 12px; background: var(--workbench-panel-muted, var(--el-fill-color-light)); }
.file-dag-editor :deep(.el-card__body) { padding: 8px 12px 12px; }
h2 { margin: 0; font-size: var(--workbench-font-section, 18px); color: var(--workbench-text, var(--el-text-color-primary)); overflow-wrap: anywhere; }
.dag-heading { display: flex; align-items: center; flex-wrap: wrap; gap: var(--workbench-space-1) var(--workbench-space-2); }
.dag-history { display: flex; margin-inline-start: auto; flex-wrap: wrap; gap: var(--workbench-space-1); }
.dag-history :deep(.el-button + .el-button) { margin-left: 0; }
.dag-hint { color: var(--workbench-text-muted, var(--el-text-color-secondary)); font-size: 13px; line-height: 1.65; margin: 10px 0; overflow-wrap: anywhere; }
.dag-error { color: var(--el-color-danger); font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; }
.dag-counts { display: flex; flex-wrap: wrap; gap: 4px 14px; margin: 0; }
.dag-counts div { display: flex; align-items: baseline; gap: 5px; }
.dag-counts dt, .dag-counts dd span, .dag-keyboard-hint { color: var(--workbench-text-muted, var(--el-text-color-secondary)); font-weight: 400; font-size: 12px; }
.dag-counts dd { margin: 0; color: var(--workbench-text, var(--el-text-color-primary)); font-size: 13px; font-weight: 600; font-variant-numeric: tabular-nums; }
.dag-status { display: flex; align-items: center; gap: 8px; margin: 0; font-size: 13px; font-weight: 500; color: var(--workbench-accent); }
.dag-status::before { content: ''; width: 7px; height: 7px; border-radius: 50%; background: currentColor; flex-shrink: 0; }
.dag-status.invalid { color: var(--el-color-danger); }
.dag-workspace { display: grid; width: 100%; min-width: 0; grid-template-columns: minmax(0, 1fr); gap: 8px; }
.dag-workspace > *, .dag-node-panel, .dag-navigation > *, .dag-command-body, .dag-meta { min-width: 0; }
.dag-workspace > .dag-error { margin: 0; }
.dag-picker { flex: 1 1 185px; max-width: min(100%, 300px); }
.dag-picker select { min-width: 0; text-overflow: ellipsis; }
.dag-sr { position: absolute; width: 1px; height: 1px; clip-path: inset(50%); overflow: hidden; white-space: nowrap; }
.dag-navigation, .dag-neighbors { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; overflow-wrap: anywhere; }
.dag-neighbors { font-size: 13px; color: var(--workbench-text-regular, var(--el-text-color-regular)); }
.dag-keyboard-hint { margin-inline-start: auto; line-height: 1.5; }
.dag-chips, .dag-issues { display: flex; align-items: center; flex-wrap: wrap; min-width: 0; gap: 6px; overflow-wrap: anywhere; }
.dag-chip, .dag-command { box-sizing: border-box; min-width: 0; max-width: 100%; min-height: 34px; padding: 6px 10px; border: 1px solid var(--workbench-border, var(--el-border-color)); border-radius: 5px; background: var(--workbench-panel, var(--el-bg-color)); color: var(--workbench-accent); cursor: pointer; font: inherit; font-size: 13px; font-weight: 500; line-height: 1.4; text-align: start; overflow-wrap: anywhere; }
.dag-command { min-height: 38px; padding-inline: 12px; color: var(--workbench-text, var(--el-text-color-primary)); }
.dag-command[aria-expanded="true"], .dag-chip:hover:not(:disabled), .dag-command:not(.dag-apply):hover:not(:disabled) { border-color: var(--workbench-accent); background: var(--workbench-accent-soft, var(--el-color-primary-light-9)); color: var(--workbench-accent); }
.dag-apply { color: var(--workbench-on-accent); background: var(--workbench-accent); border-color: var(--workbench-accent); font-weight: 600; }
.dag-apply:hover:enabled { box-shadow: 0 0 0 3px var(--workbench-accent-soft); }
.dag-command:disabled, .dag-chip:disabled { color: var(--el-disabled-text-color); background: var(--el-disabled-bg-color); border-color: var(--el-disabled-border-color); cursor: not-allowed; }
.dag-command:focus-visible, .dag-chip:focus-visible, summary:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.dag-command-body { margin-top: 8px; padding: 4px 12px; border-inline-start: 3px solid var(--workbench-accent); background: var(--workbench-panel-muted, var(--el-fill-color-light)); }
.dag-issues, .dag-caution { margin-block: 10px; font-size: 13px; color: var(--workbench-text-regular, var(--el-text-color-regular)); line-height: 1.6; }
.dag-review, .dag-issues .dag-chip, .dag-caution { border: 1px solid var(--el-color-warning-light-5); background: var(--el-color-warning-light-9); color: var(--workbench-text, var(--el-text-color-primary)); }
.dag-caution { padding: 8px 12px; border-radius: 5px; overflow-wrap: anywhere; }
.dag-library { margin-top: 12px; color: var(--workbench-text-regular, var(--el-text-color-regular)); font-size: 13px; }
summary { padding-block: 6px; cursor: pointer; overflow-wrap: anywhere; }
summary:hover { text-decoration: underline; text-underline-offset: 3px; }
.dag-meta, .dag-field-lists { margin-top: 14px; font-size: 13px; line-height: 1.6; }
.dag-columns, .dag-field-lists, .dag-output-fields { max-height: min(35dvh, 220px); overflow: auto; }
.dag-columns { margin-top: var(--workbench-space-1); }
.dag-columns > span { padding: 4px 8px; background: var(--workbench-panel, var(--el-bg-color)); border: 1px solid var(--workbench-border, var(--el-border-color)); border-radius: 4px; }
.dag-columns small { color: var(--workbench-text-regular, var(--el-text-color-regular)); }
.dag-field-row { display: flex; flex-wrap: wrap; align-items: baseline; gap: 8px 14px; padding-block: 8px; margin-top: 6px; border-top: 1px solid var(--workbench-border, var(--el-border-color)); font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.dag-field-row span { flex: 1 1 220px; }
.dag-issues:focus, .dag-history :deep(button:focus-visible) { outline: 2px solid var(--workbench-focus); outline-offset: 3px; }
.dag-controls { border: 0; padding: 0; margin: 0; min-width: 0; overflow-wrap: anywhere; }

.dag-toolbar { display: flex; align-items: end; flex-wrap: wrap; gap: 12px; margin: 12px 0; }
.dag-toolbar > label { flex: 1 1 200px; }
:is(.dag-toolbar, .dag-history, .dag-block, .dag-edge, .dag-remove) :deep(.el-button) {
  max-width: 100%;
  min-width: 0;
  height: auto;
  min-height: 36px;
  white-space: normal;
  line-height: 1.4;
  overflow-wrap: anywhere;
}
.dag-remove { display: flex; justify-content: flex-end; margin-top: 16px; padding-top: 12px; border-top: 1px solid var(--workbench-border, var(--el-border-color-lighter)); }
.dag-remove :deep(button:not(:disabled)) { color: var(--el-color-danger); }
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
input, select, textarea { box-sizing: border-box; width: 100%; min-width: 0; min-height: 38px; padding: 8px 10px; border: 1px solid var(--workbench-control-border, var(--el-border-color)); border-radius: 4px; color: var(--workbench-text, var(--el-text-color-primary)); background: var(--workbench-panel, var(--el-fill-color-blank)); font: inherit; }
textarea { font-family: var(--workbench-font-mono, monospace); resize: vertical; line-height: 1.6; tab-size: 2; }
input:focus-visible, select:focus-visible, textarea:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
[aria-invalid="true"] { border-color: var(--el-color-danger); }
fieldset:disabled input, fieldset:disabled select, fieldset:disabled textarea { background: var(--el-disabled-bg-color); cursor: not-allowed; }
.dag-edges { list-style: none; padding: 0; margin: 0; display: grid; gap: 0; }
.dag-edge { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 128px), 1fr)); gap: 12px; align-items: end; padding: 16px 0; border-top: 1px solid var(--workbench-border, var(--el-border-color-lighter)); }
.dag-edge code { align-self: center; overflow-wrap: anywhere; font-size: 12px; }

.dag-tools { display: contents; }
.dag-toggle-tools { display: none; }
@media (max-width: 1024px) {
  .dag-toggle-tools { display: block; }
  .dag-tools { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); width: 100%; }
  .dag-tools:not(.expanded) { display: none; }
  .dag-quick > .dag-chips { gap: var(--workbench-space-1); }
  .dag-quick .dag-picker { flex: 1 1 160px; max-width: none; }
  .dag-quick .dag-command { padding-inline: 6px; }
  .dag-heading { gap: 5px 10px; }
  .dag-heading h2 { font-size: 14px; }
  .dag-counts { gap: 4px 10px; }
  .dag-command { min-height: 40px; }
  .dag-edge { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
  .dag-edge code { grid-column: 1 / -1; }
}
@media (max-width: 720px) {
  .file-dag-editor :deep(.el-card__body), .file-dag-editor :deep(.el-card__header) { padding: 8px; }
  .dag-heading { gap: 6px 10px; }
  .dag-picker select { min-height: 44px; }
  .dag-keyboard-hint { margin-inline-start: 0; }
  .dag-row { grid-template-columns: minmax(0, 1fr); }
  .dag-heading h2 { flex-basis: 100%; }
  .dag-command { min-height: 44px; }
  .dag-quick .dag-picker { flex-basis: 100%; }
  .dag-quick > .dag-chips > .dag-command { flex-grow: 1; text-align: center; }
  .dag-tools { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 132px), 1fr)); }
  .dag-chip { min-height: 40px; }
  .dag-apply { text-align: center; }
  .dag-command-body .dag-apply { width: 100%; }
  .dag-edge { grid-template-columns: minmax(0, 1fr); }
}
</style>
