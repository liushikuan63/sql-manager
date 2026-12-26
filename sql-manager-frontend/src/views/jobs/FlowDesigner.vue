<template>
  <section class="flow-designer" aria-labelledby="designer-title" :aria-busy="loading || !!busy || !!fileBusy">
    <header class="designer-heading">
      <div class="designer-identity">
        <h1 id="designer-title" :title="form.name || t('jobs.create')">{{ form.name || t('jobs.create') }}</h1>
        <div class="draft-state" aria-live="polite">
          <span class="environment-badge" data-testid="current-environment" role="status" :title="environment ? resolutionLabel(environment.resolution) : environmentError">{{ environmentLabel }}</span>
          <span v-if="environmentError" class="environment-error" role="alert" data-testid="environment-error">{{ environmentError }}</span>
          <span v-if="flow">{{ t('jobs.revisionValue', { revision: flow.revision }) }}</span>
          <el-tag v-if="loaded && (dirty || !flow)" size="small" type="warning">{{ t('jobs.unsaved') }}</el-tag>
          <span v-else-if="loaded">{{ t('jobs.workspace.saved') }}</span>
        </div>
      </div>
      <button type="button" class="action-toggle" aria-controls="designer-actions" :aria-expanded="actionsOpen" @click="actionsOpen = !actionsOpen">
        {{ t('dfDagEntry.actions') }} <span aria-hidden="true">{{ actionsOpen ? '▴' : '▾' }}</span>
      </button>
      <div id="designer-actions" class="designer-actions" :class="{ expanded: actionsOpen }">
        <el-button v-if="aiOriginal && userStore.canOperate" data-testid="ai-undo-workflow" :disabled="!canFillAi" @click="restoreBeforeAi">{{ t('dfAi.undoWorkflow') }}</el-button>
        <el-button @click="router.push('/jobs')">{{ t('jobs.backToList') }}</el-button>
        <el-dropdown
          v-if="!flow && userStore.canOperate && loaded && supported"
          trigger="click"
          @command="applyFlowTemplate"
        >
          <el-button data-testid="template-menu" :disabled="startLocked">
            {{ t('jobs.templates.button') }}
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item
                v-for="tpl in flowTemplates"
                :key="tpl.id"
                :command="tpl.id"
              >
                <div class="template-option">
                  <strong>{{ tpl.title }}</strong>
                  <span class="template-desc">{{ tpl.description }}</span>
                </div>
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <template v-if="userStore.canOperate && loaded && supported">
          <el-button data-testid="open-asset-catalog-btn" :disabled="editorLocked" @click="openAssetCatalog">{{ t('assets.importToFlow') }}</el-button>
          <el-button type="primary" :disabled="editorLocked || fileDraftBlocked || !!chainDraftError" :loading="busy === 'save' || busy === 'create'" :title="t('jobs.saveShortcutHint')" data-testid="save-flow" @click="saveDraft">{{ t('jobs.saveDraft') }}</el-button>
          <el-button :disabled="editorLocked || fileDraftBlocked || !!chainDraftError" :loading="busy === 'draftCheck'" data-testid="check-draft" @click="checkDraftContract">{{ t('jobs.draftDiagnostics.button') }}</el-button>
          <el-button :disabled="!canValidate" :title="preflightHint" :loading="busy === 'validate'" data-testid="validate-flow" @click="preflight">{{ t('jobs.validate') }}</el-button>
          <el-button :disabled="!canPublish" :title="!canPublish ? (preflightHint || t('jobs.publishRequiresCheck')) : undefined" :loading="busy === 'publish'" data-testid="publish-flow" @click="publish">{{ t('jobs.publish') }}</el-button>
        </template>
      </div>
    </header>
    <el-alert v-if="!userStore.canOperate" :title="t('jobs.readOnly')" type="info" :closable="false" show-icon />
    <div v-if="loadError" role="alert" class="message-block">
      <el-alert :title="loadError" type="error" :closable="false" show-icon />
      <el-button @click="initialize">{{ t('common.reload') }}</el-button>
    </div>
    <div v-if="operationError" role="alert" class="message-block">
      <el-alert :title="operationError" type="error" :closable="false" show-icon />
    </div>
    <el-alert v-if="notice && !assetCatalogVisible" :title="notice" :type="failedAssetId ? 'error' : 'info'" :closable="false" show-icon :role="failedAssetId ? 'alert' : 'status'" />
    <div v-if="pendingOperation && !busy" class="message-block" role="alert">
      <el-alert :title="t(pendingOperation.blocked ? 'jobs.runConflict' : 'jobs.uncertainOperation')" type="warning" :closable="false" show-icon />
      <el-button v-if="userStore.canOperate && !pendingOperation.blocked" data-testid="retry-operation" @click="retryPending">{{ t('jobs.retrySameOperation') }}</el-button>
    </div>
    <div v-if="conflict || saveUnknown" class="message-block" role="alert">
      <el-alert :title="t(conflict ? 'jobs.conflict' : 'jobs.saveUnknown')" type="warning" :closable="false" show-icon />
      <el-button :disabled="!!busy" @click="reloadDraft">{{ t('jobs.reloadDraft') }}</el-button>
    </div>
    <template v-if="loaded">
      <div ref="tabList" class="workspace-tabs" role="tablist" :aria-label="t('jobs.workspace.label')" @keydown="navigateTab">
        <button v-for="tab in workspaceTabs" :id="`job-tab-${tab}`" :key="tab" type="button" role="tab" :data-testid="`job-tab-${tab}`" :aria-selected="activeTab === tab" :aria-controls="`job-panel-${tab}`" :tabindex="activeTab === tab ? 0 : -1" :disabled="(!flow && historyKinds.includes(tab)) || (!supported && ['design', 'settings'].includes(tab))" @click="selectTab(tab)">{{ t(`jobs.workspace.${tab}`) }}</button>
      </div>
      <el-alert v-if="!supported" :title="t('jobs.unsupportedDefinition')" type="warning" :closable="false" show-icon />
      <!-- Native Enter may submit any field, including node dialogs. Save only by button or shortcut. -->
      <el-form v-if="supported" label-position="top" :disabled="editorLocked" @submit.prevent>
        <section v-show="activeTab === 'settings'" id="job-panel-settings" role="tabpanel" aria-labelledby="job-tab-settings" tabindex="0">
        <el-card shadow="never">
          <template #header><h2>{{ t('jobs.workspace.settings') }}</h2></template>
          <div class="draft-basics">
            <el-form-item :label="t('common.name')" for="flow-name" required>
              <el-input id="flow-name" :model-value="form.name" maxlength="120" :aria-label="t('common.name')" @update:model-value="setField('name', $event)" />
            </el-form-item>
            <el-form-item :label="t('common.description')" for="flow-description">
              <el-input id="flow-description" :model-value="form.description" maxlength="2000" type="textarea" :rows="2" :aria-label="t('common.description')" @update:model-value="setField('description', $event)" />
            </el-form-item>
          </div>
        </el-card>
        <details class="capability-help">
          <summary>{{ t('jobs.workspace.capabilities') }}</summary>
          <p class="field-hint">{{ t(dagEnabled ? 'dfDagEntry.capabilities' : 'jobs.scopeLimits') }}</p>
        </details>
        </section>
        <section v-show="activeTab === 'design'" id="job-panel-design" role="tabpanel" aria-labelledby="job-tab-design" tabindex="0" class="design-panel">
        <div v-if="!flow && userStore.canOperate" class="workflow-start">
          <label class="workflow-name" for="flow-quick-name">
            {{ t('common.name') }}
            <el-input id="flow-quick-name" :model-value="form.name" maxlength="120" :placeholder="t('dfDagEntry.nameHint')" :aria-label="t('common.name')" aria-required="true" @update:model-value="setField('name', $event)" />
          </label>
          <div class="workflow-options" role="group" :aria-label="t('dfDagEntry.start')">
            <span>{{ t('dfDagEntry.start') }}</span>
            <button v-for="id in workflowStarts" :key="id" type="button" :data-testid="`workflow-start-${id}`" :disabled="startLocked" :aria-pressed="activeStart === id" @click="chooseStart(id)">{{ t(`dfDagEntry.${id}`) }}</button>
          </div>
          <details v-if="startHint && !missingStartField" class="workflow-help">
            <summary>{{ t('dfDagEntry.startHelp') }}</summary>
            <p class="workflow-hint">{{ startHint }}</p>
          </details>
          <p v-else-if="missingStartField" class="workflow-hint" role="status">{{ startHint }}</p>
        </div>
        <template v-if="dagEnabled">
          <FileDagEditor :key="dagEditorKey" :active="activeTab === 'design'" :initial-selected-id="initialDagSelection" :definition="form.dag.definition"
            :sources="sources" :sources-loading="sourcesLoading" :sources-error="sourcesError" :sources-total="sourcesTotal" :secrets="availableSecrets" :table-actions="tableActions"
            :disabled="fileControlsLocked || !!selectedFile" @search-sources="loadSources" @update:definition="updateDagDefinition"
            @validity="dagInputValid = $event" @publish-validity="dagPublishValid = $event" @pending-input="dagPendingInput = $event"
            @dialog-deactivated="focusActiveTab">
            <template #source-upload="{ nodeId }">
              <label class="dag-file-picker">{{ t('jobs.file.select') }} · {{ nodeId }}<input type="file" :disabled="fileControlsLocked || !!selectedFile" :data-testid="`dag-file-${nodeId}`" :aria-label="`${t('jobs.file.select')} ${nodeId}`" aria-describedby="dag-upload-error" @change="selectFile($event, nodeId)" /></label>
            </template>
          </FileDagEditor>
          <div v-if="selectedFile || pendingUpload || fileBusy || fileError || fileNotice" class="dag-upload-panel" :aria-busy="!!fileBusy">
            <p v-if="selectedFile" class="field-hint"><code>{{ fileTargetId }}</code> · {{ selectedFile.name }} · {{ t('jobs.file.bytes', { size: selectedFile.size }) }}</p>
            <div v-if="userStore.canOperate && !pendingUpload" class="file-actions">
              <el-button :disabled="fileControlsLocked || !selectedFile" :loading="!!fileBusy" data-testid="upload-file" @click="uploadFile">{{ t('jobs.file.upload') }}</el-button>
              <el-button v-if="selectedFile" :disabled="fileControlsLocked" @click="clearSelectedFile">{{ t('jobs.file.clearSelection') }}</el-button>
            </div>
            <p v-if="fileBusy" role="status" class="field-hint">{{ t(`jobs.file.phase.${fileBusy}`) }}</p>
            <div v-if="pendingUpload && !fileBusy" class="message-block" role="alert">
              <el-alert :title="t(pendingUpload.blocked ? 'jobs.file.conflict' : 'jobs.file.unknown')" type="warning" :closable="false" show-icon />
              <div class="file-actions">
                <el-button :disabled="editorLocked" data-testid="reconcile-upload" @click="reconcileUpload">{{ t('jobs.file.reconcile') }}</el-button>
                <el-button v-if="!pendingUpload.blocked" :disabled="editorLocked" data-testid="retry-upload" @click="retryUpload">{{ t('jobs.file.retry') }}</el-button>
              </div>
            </div>
            <p id="dag-upload-error" class="inline-error" :role="fileError ? 'alert' : undefined">{{ fileError }}</p>
            <p v-if="fileNotice" role="status" class="field-hint">{{ fileNotice }}</p>
            <dl v-if="fileAsset" class="file-asset"><dt>{{ t('jobs.file.assetId') }}</dt><dd>{{ fileAsset.assetId }}</dd><dt>SHA-256</dt><dd>{{ fileAsset.sha256 }}</dd></dl>
          </div>
        </template>
        <div v-else class="pipeline-workspace">
          <section class="pipeline-canvas" :aria-label="t('jobs.pipeline')">
            <header class="canvas-toolbar">
              <h2 aria-live="polite">{{ stageLabel(selectedStage) }} <code>{{ stageKinds[selectedStage] }}</code></h2>
              <span class="canvas-tip">{{ t('dfDagEntry.configureHint') }}</span>
              <el-button v-if="chainEnabled && userStore.canOperate" data-testid="linear-add-step" :disabled="editorLocked || form.chain.steps.length >= 16" @click="addChainStep('MAP', true)">{{ t('jobs.chain.addStep') }}</el-button>
              <button type="button" class="configure-node" data-testid="configure-linear-node" aria-haspopup="dialog" :aria-controls="stagePanelId(selectedStage)" @click="openById(selectedStage)">{{ t('dfDagEntry.configure') }}</button>
            </header>
            <div v-if="linearIssue" class="linear-issue" role="status">
              <span>{{ linearIssue.message }}</span>
              <button type="button" data-testid="linear-fix-issue" aria-haspopup="dialog" @click="openById(linearIssue.stage)">{{ t('dfDagEntry.locate', { stage: stageLabel(linearIssue.stage) }) }}</button>
            </div>
            <VisualFlowCanvas
              :nodes="linearNodes" :edges="linearEdges" :selected-id="selectedStage"
              :readonly="editorLocked" :interactive="false" height="max(420px, calc(100dvh - 290px))"
              @select="selectStage" @configure="openById"
            />
            <details class="pipeline-index">
              <summary>{{ t('dfDagEntry.index') }}</summary>
              <ol>
                <li v-for="stage in visibleStages" :key="stage">
                  <button type="button" :data-stage="stage" :aria-pressed="selectedStage === stage" :aria-controls="stagePanelId(stage)" @click="selectStage(stage)" @dblclick="openById(stage)" @keydown.enter.prevent="openById(stage)">
                    {{ stageLabel(stage) }} · {{ stageSummary(stage) }}
                  </button>
                </li>
              </ol>
            </details>
          </section>
        <FlowNodeDialog v-model="linearDialogOpen" :title="`${stageLabel(selectedStage)} · ${stageKinds[selectedStage]}`">
        <ol class="pipeline-stages" :aria-label="t('jobs.workspace.nodeProperties')">
          <li v-for="stage in visibleStages" :id="stagePanelId(stage)" v-show="selectedStage === stage" :key="stage" class="pipeline-stage">
            <el-card shadow="never">
              <el-form-item v-if="stage === 'sink' && chainEnabled" :label="t('jobs.outputKind')" for="sink-kind">
                <el-select id="sink-kind" :model-value="form.sinkKind" :disabled="editorLocked" :aria-label="t('jobs.outputKind')" @update:model-value="changeSinkKind">
                  <el-option :label="t('jobs.jdbcSink')" value="JDBC_SINK" />
                  <el-option :label="t('jobs.fileSink')" value="FILE_SINK" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="stage === 'source'" :label="t('jobs.sourceKind')" for="source-kind">
                <el-select id="source-kind" :model-value="form.sourceKind" :disabled="editorLocked" :aria-label="t('jobs.sourceKind')" @update:model-value="changeSourceKind">
                  <el-option :label="t('jobs.jdbcSource')" value="JDBC_SOURCE" />
                  <el-option :label="t('jobs.fileSource')" value="FILE_SOURCE" />
                  <el-option :label="t('jobs.httpSource')" value="HTTP_SOURCE" />
                </el-select>
              </el-form-item>
              <template v-if="stage === 'source'">
                <el-switch id="chain-enabled" :model-value="form.chain.enabled" :disabled="editorLocked || !userStore.canOperate || form.sinkKind === 'FILE_SINK' || hasRestrictedTransform" :active-text="t('jobs.chain.enabled')" @update:model-value="toggleChain" />
                <details class="node-help"><summary>{{ t('jobs.workspace.chainHelp') }}</summary><p class="field-hint">{{ t('jobs.chain.hint') }}</p></details>
                <el-button v-if="!flow && isFileSource && !form.chain.enabled && !form.mappings.length" :disabled="fileControlsLocked || !!selectedFile" data-testid="create-file-dag" @click="createFileDag">{{ t('jobs.dag.create') }}</el-button>
                <el-button v-if="userStore.canOperate && !dagEnabled" :disabled="editorLocked || !!workflowConversion.error || !!fileBusy || !!pendingUpload || !!selectedFile" :title="workflowConversion.error || undefined" data-testid="convert-workflow-dag" @click="convertToWorkflowDag">{{ t('jobs.dag.convertToWorkflow') }}</el-button>
                <p v-if="userStore.canOperate && workflowConversion.error" class="field-hint" data-testid="workflow-conversion-hint">{{ workflowConversion.error }}</p>
              </template>
              <template v-if="stage === 'source' && isExplicitSource">
                <template v-if="isFileSource">
                <details class="node-help"><summary>{{ t('jobs.workspace.nodeHelp') }}</summary><p id="file-source-hint" class="field-hint">{{ t('jobs.file.hint') }}</p></details>
                <div class="endpoint-grid file-controls">
                  <el-form-item :label="t('jobs.file.select')" for="source-file">
                    <input id="source-file" type="file" :disabled="fileControlsLocked" :aria-label="t('jobs.file.select')" aria-describedby="file-source-hint file-error" @change="selectFile" />
                    <p v-if="selectedFile" class="field-hint">{{ selectedFile.name }} · {{ t('jobs.file.bytes', { size: selectedFile.size }) }}</p>
                  </el-form-item>
                  <el-form-item :label="t('jobs.file.format')" for="file-format">
                    <el-select id="file-format" :model-value="form.fileSource.format" :disabled="fileControlsLocked" :aria-label="t('jobs.file.format')" @update:model-value="changeFileFormat">
                      <el-option v-for="format in fileFormats" :key="format" :label="format" :value="format" />
                    </el-select>
                  </el-form-item>
                </div>
                <div v-if="userStore.canOperate" class="file-actions">
                  <el-button v-if="!pendingUpload" :disabled="fileControlsLocked || !selectedFile" :loading="!!fileBusy" data-testid="upload-file" @click="uploadFile">{{ t('jobs.file.upload') }}</el-button>
                  <el-button v-if="selectedFile && !pendingUpload" :disabled="fileControlsLocked" @click="clearSelectedFile">{{ t('jobs.file.clearSelection') }}</el-button>
                </div>
                <p v-if="fileBusy" role="status" class="field-hint">{{ t(`jobs.file.phase.${fileBusy}`) }}</p>
                <div v-if="pendingUpload && !fileBusy" class="message-block" role="alert">
                  <el-alert :title="t(pendingUpload.blocked ? 'jobs.file.conflict' : 'jobs.file.unknown')" type="warning" :closable="false" show-icon />
                  <div class="file-actions">
                    <el-button :disabled="editorLocked" data-testid="reconcile-upload" @click="reconcileUpload">{{ t('jobs.file.reconcile') }}</el-button>
                    <el-button v-if="!pendingUpload.blocked" :disabled="editorLocked" data-testid="retry-upload" @click="retryUpload">{{ t('jobs.file.retry') }}</el-button>
                  </div>
                </div>
                <p id="file-error" class="inline-error" :role="fileError ? 'alert' : undefined">{{ fileError }}</p>
                <p v-if="fileNotice" role="status" class="field-hint">{{ fileNotice }}</p>
                <dl v-if="form.fileSource.assetId" class="file-asset" aria-live="polite">
                  <dt>{{ t('jobs.file.assetId') }}</dt><dd data-testid="file-asset-id">{{ form.fileSource.assetId }}</dd>
                  <template v-if="fileAsset && fileAsset.assetId === form.fileSource.assetId">
                    <dt>{{ t('jobs.file.size') }}</dt><dd>{{ t('jobs.file.bytes', { size: fileAsset.sizeBytes }) }}</dd>
                    <dt>SHA-256</dt><dd data-testid="file-sha256">{{ fileAsset.sha256 }}</dd>
                  </template>
                </dl>
                <el-button v-if="userStore.canOperate && form.fileSource.assetId" :disabled="editorLocked || !!fileBusy || !!pendingUpload" :loading="fileMetadataLoading" @click="loadFileAsset">{{ t('jobs.file.reloadAsset') }}</el-button>
                </template>
                <template v-else>
                  <details class="node-help"><summary>{{ t('jobs.workspace.nodeHelp') }}</summary><p id="http-source-hint" class="field-hint">{{ t('jobs.http.hint') }}</p></details>
                  <el-alert v-if="pendingUpload" :title="t('jobs.http.uploadUnresolved')" type="warning" :closable="false" show-icon role="alert" />
                  <el-form-item :label="t('jobs.http.url')" for="http-url">
                    <el-input id="http-url" :model-value="form.httpSource.url" :disabled="editorLocked" :maxlength="4096" :aria-label="t('jobs.http.url')" aria-describedby="http-source-hint http-config-error" :aria-invalid="!!httpDraftError" autocomplete="off" spellcheck="false" @update:model-value="updateHttpSource('url', $event)" />
                  </el-form-item>
                  <div class="endpoint-grid">
                    <el-form-item :label="t('jobs.http.format')" for="http-format">
                      <el-select id="http-format" :model-value="form.httpSource.format" :disabled="editorLocked" :aria-label="t('jobs.http.format')" @update:model-value="updateHttpSource('format', $event)">
                        <el-option v-for="format in httpFormats" :key="format" :label="format" :value="format" />
                      </el-select>
                    </el-form-item>
                    <el-form-item :label="t('jobs.http.maxBytes')" for="http-max-bytes">
                      <el-input-number id="http-max-bytes" :model-value="form.httpSource.maxBytes" :disabled="editorLocked" :min="1" :max="maxFileBytes" :precision="0" controls-position="right" :aria-label="t('jobs.http.maxBytes')" aria-describedby="http-config-error" :aria-invalid="!!httpDraftError" @update:model-value="updateHttpSource('maxBytes', $event)" />
                    </el-form-item>
                    <el-form-item :label="t('jobs.http.maxPages')" for="http-max-pages">
                      <el-input-number id="http-max-pages" :model-value="form.httpSource.maxPages ?? 1" :disabled="editorLocked" :min="1" :max="100" :precision="0" controls-position="right" :aria-label="t('jobs.http.maxPages')" aria-describedby="http-source-hint http-config-error" :aria-invalid="!!httpDraftError" @update:model-value="updateHttpSource('maxPages', $event)" />
                    </el-form-item>
                  </div>
                  <el-form-item :label="t('jobs.http.retryEnabled')" for="http-retry-enabled">
                    <el-switch id="http-retry-enabled" :model-value="httpRetryEnabled" :disabled="editorLocked" :aria-label="t('jobs.http.retryEnabled')" v-http-retry-aria="{ invalid: !!httpDraftError, describedBy: 'http-retry-hint http-config-error' }" @update:model-value="toggleHttpRetry" />
                  </el-form-item>
                  <el-form-item v-if="httpRetryEnabled" :label="t('jobs.http.maxRetries')" for="http-max-retries">
                    <el-input-number id="http-max-retries" :model-value="form.httpSource.retry.maxRetries" :disabled="editorLocked" :min="0" :max="3" :precision="0" controls-position="right" :aria-label="t('jobs.http.maxRetries')" v-http-retry-aria="{ invalid: !!httpDraftError, describedBy: 'http-retry-hint http-config-error' }" @update:model-value="updateHttpRetry" />
                  </el-form-item>
                  <p id="http-retry-hint" class="field-hint">{{ t('jobs.http.retryHint') }}</p>
                  <p id="http-config-error" class="inline-error" :role="httpDraftError ? 'alert' : undefined">{{ httpDraftError }}</p>
                </template>
                <h3 class="file-schema-title">{{ t('jobs.file.fields') }}</h3>
                <p class="field-hint">{{ t(isHttpSource ? 'jobs.http.schemaHint' : 'jobs.file.schemaHint') }}</p>
                <fieldset v-for="(field, index) in explicitSource.fields" :key="index" class="file-field" :disabled="schemaControlsLocked" :aria-describedby="sourceSchemaError ? `${schemaPrefix}-schema-error` : undefined">
                  <legend>{{ t('jobs.file.fieldNumber', { number: index + 1 }) }}</legend>
                  <div class="endpoint-grid">
                    <el-form-item :label="fileFieldLabel('name', index)" :for="`${schemaPrefix}-field-name-${index}`">
                      <el-input :id="`${schemaPrefix}-field-name-${index}`" :model-value="field.name" :disabled="schemaControlsLocked" :aria-label="fileFieldLabel('name', index)" @update:model-value="updateFileField(index, 'name', $event)" />
                    </el-form-item>
                    <el-form-item :label="fileFieldLabel('type', index)" :for="`${schemaPrefix}-field-type-${index}`">
                      <el-select :id="`${schemaPrefix}-field-type-${index}`" :model-value="field.type" :disabled="schemaControlsLocked" :aria-label="fileFieldLabel('type', index)" @update:model-value="updateFileField(index, 'type', $event)">
                        <el-option v-for="type in fileFieldTypes" :key="type" :label="type" :value="type" />
                      </el-select>
                    </el-form-item>
                    <el-form-item :label="fileFieldLabel('nullable', index)" :for="`${schemaPrefix}-field-nullable-${index}`">
                      <el-select :id="`${schemaPrefix}-field-nullable-${index}`" :model-value="field.nullable" :disabled="schemaControlsLocked" :aria-label="fileFieldLabel('nullable', index)" @update:model-value="updateFileField(index, 'nullable', $event)">
                        <el-option :label="t('jobs.file.nullableYes')" :value="true" /><el-option :label="t('jobs.file.nullableNo')" :value="false" />
                      </el-select>
                    </el-form-item>
                    <el-form-item v-for="key in fieldConstraintKeys(field.type)" :key="key" :label="fileFieldLabel(key, index)" :for="`${schemaPrefix}-field-${key}-${index}`">
                      <el-input-number :id="`${schemaPrefix}-field-${key}-${index}`" :model-value="field[key]" :disabled="schemaControlsLocked" :min="['scale', 'fractionalSecondPrecision'].includes(key) ? 0 : 1" :max="fieldConstraintMax(field, key)" :precision="0" controls-position="right" :aria-label="fileFieldLabel(key, index)" @update:model-value="updateFileField(index, key, $event)" />
                    </el-form-item>
                  </div>
                  <el-button v-if="userStore.canOperate" :disabled="schemaControlsLocked" :data-testid="`remove-${schemaPrefix}-field`" :aria-label="t('jobs.file.removeField', { number: index + 1 })" @click="removeFileField(index)">{{ t('common.delete') }}</el-button>
                </fieldset>
                <p v-if="sourceSchemaError" :id="`${schemaPrefix}-schema-error`" class="inline-error" role="alert">{{ sourceSchemaError }}</p>
                <el-button v-if="userStore.canOperate" :disabled="schemaControlsLocked" :data-testid="`add-${schemaPrefix}-field`" @click="addFileField">{{ t('jobs.file.addField') }}</el-button>
              </template>
              <template v-else-if="stage.startsWith('chain:')">
                <template v-if="chainStepForStage(stage)">
                  <div class="chain-step-toolbar">
                    <el-form-item :label="t('jobs.chain.stepKind')" :for="`${stage}-kind`">
                      <el-select :id="`${stage}-kind`" :model-value="chainStepForStage(stage).kind" :disabled="editorLocked" @update:model-value="updateChainStepKind(chainStepIndex(stage), $event)">
                        <el-option v-for="kind in allowedChainStepKinds" :key="kind" :label="chainKindLabel(kind)" :value="kind" />
                      </el-select>
                    </el-form-item>
                    <div class="chain-step-actions">
                      <el-button :disabled="editorLocked || chainStepIndex(stage) === 0" :aria-label="t('jobs.chain.moveUp')" @click="moveChainStep(chainStepIndex(stage), -1)">{{ t('jobs.chain.moveUp') }}</el-button>
                      <el-button :disabled="editorLocked || chainStepIndex(stage) === form.chain.steps.length - 1" :aria-label="t('jobs.chain.moveDown')" @click="moveChainStep(chainStepIndex(stage), 1)">{{ t('jobs.chain.moveDown') }}</el-button>
                      <el-button :disabled="editorLocked || form.chain.steps.length <= 1" :aria-label="t('jobs.chain.removeStep')" @click="removeChainStep(chainStepIndex(stage))">{{ t('common.delete') }}</el-button>
                    </div>
                  </div>
                  <template v-if="chainStepForStage(stage).kind === 'MAP'">
                    <p class="field-hint">{{ t('jobs.chain.inputFields') }}: {{ chainInputFields(chainStepIndex(stage)).map(field => field.name).join(', ') || '—' }}</p>
                    <div v-for="(mapping, index) in chainStepForStage(stage).config.mappings" :key="index" class="mapping-row">
                      <el-form-item :label="t('jobs.chain.sourceField')" :for="`${stage}-source-${index}`">
                        <el-select :id="`${stage}-source-${index}`" :model-value="mapping.source" :disabled="editorLocked" filterable :allow-create="isQuerySource" :default-first-option="isQuerySource" @update:model-value="updateChainMapping(chainStepIndex(stage), index, 'source', $event)">
                          <el-option v-if="mapping.source && !chainInputFields(chainStepIndex(stage)).some(field => field.name === mapping.source)" :label="mapping.source" :value="mapping.source" />
                          <el-option v-for="field in chainInputFields(chainStepIndex(stage))" :key="field.name" :label="field.name" :value="field.name" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.targetField')" :for="`${stage}-target-${index}`">
                        <el-input :id="`${stage}-target-${index}`" :model-value="mapping.target" :disabled="editorLocked" @update:model-value="updateChainMapping(chainStepIndex(stage), index, 'target', $event)" />
                      </el-form-item>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeRule')" @click="removeChainMapping(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <p v-if="!chainStepForStage(stage).config.mappings.length" class="field-hint">{{ t('jobs.chain.empty') }}</p>
                    <el-button :disabled="editorLocked" @click="addChainMapping(chainStepIndex(stage))">{{ t('jobs.chain.addRule') }}</el-button>
                  </template>
                  <template v-else-if="['FILTER', 'ASSERT'].includes(chainStepForStage(stage).kind)">
                    <p v-if="chainStepForStage(stage).kind === 'ASSERT'" class="field-hint">{{ t('jobs.chain.assertHint') }}</p>
                    <template v-if="chainStepForStage(stage).kind === 'ASSERT'">
                      <el-form-item :label="t('jobs.chain.qualityAction')" :for="`${stage}-quality-action`">
                        <el-select :id="`${stage}-quality-action`" :model-value="chainStepForStage(stage).config.quality?.action || 'STRICT'" :disabled="editorLocked" :data-testid="`chain-quality-action-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.qualityAction')" v-quality-aria="{ invalid: !!chainQualityErrors[chainStepIndex(stage)], describedBy: `${stage}-quality-help` }" @update:model-value="updateAssertionAction(chainStepIndex(stage), $event)">
                          <el-option v-for="action in assertionActions(chainStepIndex(stage))" :key="action" :label="t(`jobs.chain.qualityActions.${action}`)" :value="action" />
                        </el-select>
                      </el-form-item>
                      <div v-if="chainStepForStage(stage).config.quality" v-quality-visibility class="budget-grid quality-limits">
                        <el-form-item :label="t('jobs.chain.qualityMaxFailures')" :for="`${stage}-quality-count`">
                          <el-input :id="`${stage}-quality-count`" :model-value="qualityLimitText(chainStepIndex(stage), 'maxFailures')" :disabled="editorLocked" inputmode="numeric" :placeholder="t('jobs.chain.qualityUnlimited')" :aria-invalid="!!chainQualityErrors[chainStepIndex(stage)]" :aria-describedby="`${stage}-quality-help`" :data-testid="`chain-quality-count-${chainStepIndex(stage)}`" @update:model-value="updateQualityLimit(chainStepIndex(stage), 'maxFailures', $event)" />
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.qualityMaxRatio')" :for="`${stage}-quality-ratio`">
                          <el-input :id="`${stage}-quality-ratio`" :model-value="qualityLimitText(chainStepIndex(stage), 'maxFailureRatioBps')" :disabled="editorLocked" inputmode="decimal" :placeholder="t('jobs.chain.qualityUnlimited')" :aria-invalid="!!chainQualityErrors[chainStepIndex(stage)]" :aria-describedby="`${stage}-quality-help`" :data-testid="`chain-quality-ratio-${chainStepIndex(stage)}`" @update:model-value="updateQualityLimit(chainStepIndex(stage), 'maxFailureRatioBps', $event)" />
                        </el-form-item>
                      </div>
                      <p :id="`${stage}-quality-help`" :class="chainQualityErrors[chainStepIndex(stage)] ? 'inline-error' : 'field-hint'" :role="chainQualityErrors[chainStepIndex(stage)] ? 'alert' : undefined">{{ chainQualityErrors[chainStepIndex(stage)] || qualityHint(chainStepForStage(stage)) }}</p>
                    </template>
                    <template v-if="predicateJsonVisible(chainStepIndex(stage))">
                      <el-form-item :label="t('jobs.chain.predicateExpression')" :for="`${stage}-expression`">
                        <el-input :id="`${stage}-expression`" type="textarea" :rows="10" :model-value="predicateJsonText(chainStepIndex(stage))" :disabled="editorLocked" :spellcheck="false" :aria-invalid="!!predicateJsonError(chainStepIndex(stage))" :aria-describedby="`${stage}-expression-help`" data-testid="chain-predicate-json" @update:model-value="updateChainPredicateJson(chainStepIndex(stage), $event)" />
                      </el-form-item>
                      <p :id="`${stage}-expression-help`" :class="predicateJsonError(chainStepIndex(stage)) ? 'inline-error' : 'field-hint'" :role="predicateJsonError(chainStepIndex(stage)) ? 'alert' : undefined">{{ predicateJsonError(chainStepIndex(stage)) || t('jobs.chain.compoundPredicate') }}</p>
                      <el-button v-if="!['AND', 'OR', 'NOT'].includes(chainStepForStage(stage).config.predicate?.op)" :disabled="editorLocked || !!predicateJsonError(chainStepIndex(stage))" @click="closePredicateJson(chainStepIndex(stage))">{{ t('jobs.chain.simplePredicate') }}</el-button>
                    </template>
                    <template v-else>
                      <el-form-item :label="t('jobs.chain.predicateField')" :for="`${stage}-field`">
                        <el-select :id="`${stage}-field`" :model-value="chainStepForStage(stage).config.predicate.field" :disabled="editorLocked" filterable @update:model-value="updateChainPredicate(chainStepIndex(stage), 'field', $event)">
                          <el-option v-if="chainStepForStage(stage).config.predicate.field && !chainInputFields(chainStepIndex(stage)).some(field => field.name === chainStepForStage(stage).config.predicate.field)" :label="chainStepForStage(stage).config.predicate.field" :value="chainStepForStage(stage).config.predicate.field" />
                          <el-option v-for="field in chainInputFields(chainStepIndex(stage))" :key="field.name" :label="field.name" :value="field.name" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.predicateOperator')" :for="`${stage}-operator`">
                        <el-select :id="`${stage}-operator`" :model-value="chainStepForStage(stage).config.predicate.op" :disabled="editorLocked" @update:model-value="updateChainPredicate(chainStepIndex(stage), 'op', $event)">
                          <el-option v-for="operator in chainFilterOperators(chainStepIndex(stage))" :key="operator" :label="operator" :value="operator" />
                        </el-select>
                      </el-form-item>
                      <el-form-item v-if="!['IS_NULL', 'IS_NOT_NULL'].includes(chainStepForStage(stage).config.predicate.op)" :label="t('jobs.chain.predicateValue')" :for="`${stage}-value`">
                        <el-select v-if="chainPredicateField(chainStepIndex(stage))?.type === 'BOOLEAN'" :id="`${stage}-value`" :model-value="chainStepForStage(stage).config.predicate.value" :disabled="editorLocked" @update:model-value="updateChainPredicate(chainStepIndex(stage), 'value', $event)">
                          <el-option :label="t('jobs.chain.booleanTrue')" :value="true" /><el-option :label="t('jobs.chain.booleanFalse')" :value="false" />
                        </el-select>
                        <el-input v-else :id="`${stage}-value`" :model-value="String(chainStepForStage(stage).config.predicate.value ?? '')" :disabled="editorLocked" @update:model-value="updateChainPredicate(chainStepIndex(stage), 'value', $event)" />
                      </el-form-item>
                      <el-button :disabled="editorLocked" data-testid="chain-predicate-advanced" @click="openPredicateJson(chainStepIndex(stage))">{{ t('jobs.chain.editExpression') }}</el-button>
                    </template>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'TYPE_CAST'">
                    <div v-for="(field, index) in chainStepForStage(stage).config.fields" :key="index" class="mapping-row">
                      <el-form-item :label="t('jobs.chain.castField')" :for="`${stage}-field-${index}`">
                        <el-select :id="`${stage}-field-${index}`" :model-value="field.name" :disabled="editorLocked" filterable @update:model-value="updateTypeCastField(chainStepIndex(stage), index, $event)">
                          <el-option v-for="input in chainInputFields(chainStepIndex(stage))" :key="input.name" :label="input.name" :value="input.name" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.castType')" :for="`${stage}-type-${index}`">
                        <el-select :id="`${stage}-type-${index}`" :model-value="field.type" :disabled="editorLocked" @update:model-value="updateTypeCastType(chainStepIndex(stage), index, $event)">
                          <el-option v-for="type in chainCastTypes(chainStepIndex(stage), field.name)" :key="type" :label="type" :value="type" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.castNullable')" :for="`${stage}-nullable-${index}`">
                        <el-select :id="`${stage}-nullable-${index}`" :model-value="field.nullable" disabled>
                          <el-option :label="t('jobs.file.nullableYes')" :value="true" /><el-option :label="t('jobs.file.nullableNo')" :value="false" />
                        </el-select>
                      </el-form-item>
                      <el-form-item v-for="key in fieldConstraintKeys(field.type)" :key="key" :label="fileFieldLabel(key, index)" :for="`${stage}-constraint-${key}-${index}`">
                        <el-input-number :id="`${stage}-constraint-${key}-${index}`" :model-value="field[key]" :disabled="editorLocked" :min="['scale', 'fractionalSecondPrecision'].includes(key) ? 0 : 1" :max="fieldConstraintMax(field, key)" :precision="0" controls-position="right" @update:model-value="updateTypeCastConstraint(chainStepIndex(stage), index, key, $event)" />
                      </el-form-item>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeRule')" @click="removeTypeCastField(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <el-button :disabled="editorLocked" @click="addTypeCastField(chainStepIndex(stage))">{{ t('jobs.chain.addRule') }}</el-button>
                  </template>
                  <template v-else-if="['STRING', 'TEXT'].includes(chainStepForStage(stage).kind)">
                    <p class="field-hint">{{ t(chainStepForStage(stage).kind === 'TEXT' ? 'jobs.chain.textHint' : 'jobs.chain.stringHint') }}</p>
                    <div v-for="(field, index) in chainStepForStage(stage).config.fields" :key="index" class="mapping-row text-rule-row">
                      <div class="text-rule-fields">
                      <el-form-item :label="t('jobs.chain.stringField')" :for="`${stage}-string-field-${index}`">
                        <el-select :id="`${stage}-string-field-${index}`" :model-value="field.name" :disabled="editorLocked" :data-testid="`chain-string-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.stringField')" v-string-rule-aria="{ invalid: !!chainStringErrors[chainStepIndex(stage)], describedBy: `chain-string-error-${chainStepIndex(stage)}` }" filterable @update:model-value="updateStringField(chainStepIndex(stage), index, 'name', $event)">
                          <el-option v-if="field.name && !chainStringFields(chainStepIndex(stage)).some(input => input.name === field.name)" :label="field.name" :value="field.name" disabled />
                          <el-option v-for="input in chainStringFields(chainStepIndex(stage))" :key="input.name" :label="input.name" :value="input.name" :disabled="chainStepForStage(stage).config.fields.some((rule, ruleIndex) => ruleIndex !== index && rule.name === input.name)" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.stringAction')" :for="`${stage}-string-action-${index}`">
                        <el-select :id="`${stage}-string-action-${index}`" :model-value="field.action" :disabled="editorLocked" :data-testid="`chain-string-action-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.stringAction')" v-string-rule-aria="{ invalid: !!chainStringErrors[chainStepIndex(stage)], describedBy: `chain-string-error-${chainStepIndex(stage)}` }" @update:model-value="updateStringField(chainStepIndex(stage), index, 'action', $event)">
                          <el-option v-for="action in chainStepForStage(stage).kind === 'TEXT' ? textActions : stringActions" :key="action" :label="action" :value="action" />
                        </el-select>
                      </el-form-item>
                      <el-form-item v-for="key in textRuleParameters(field.action)" :key="key" :label="t(`jobs.chain.textParameter.${key}`)" :for="`${stage}-text-${key}-${index}`">
                        <el-input-number v-if="['start', 'length'].includes(key)" :id="`${stage}-text-${key}-${index}`" :model-value="field[key]" :disabled="editorLocked" :min="0" :max="1048576" :precision="0" controls-position="right" :aria-label="t(`jobs.chain.textParameter.${key}`)" v-string-rule-aria="{ invalid: !!chainStringErrors[chainStepIndex(stage)], describedBy: `chain-string-error-${chainStepIndex(stage)}` }" @update:model-value="updateTextParameter(chainStepIndex(stage), index, key, $event)" />
                        <el-input v-else :id="`${stage}-text-${key}-${index}`" :model-value="field[key]" :disabled="editorLocked" :maxlength="1024" :aria-label="t(`jobs.chain.textParameter.${key}`)" v-string-rule-aria="{ invalid: !!chainStringErrors[chainStepIndex(stage)], describedBy: `chain-string-error-${chainStepIndex(stage)}` }" @update:model-value="updateTextParameter(chainStepIndex(stage), index, key, $event)" />
                      </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeRule')" @click="removeStringField(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <p v-if="!chainStringFields(chainStepIndex(stage)).length" class="field-hint">{{ t('jobs.chain.stringNoFields') }}</p>
                    <p :id="`chain-string-error-${chainStepIndex(stage)}`" class="inline-error" role="alert">{{ chainStringErrors[chainStepIndex(stage)] }}</p>
                    <el-button :disabled="editorLocked || !chainStringFields(chainStepIndex(stage)).some(input => !chainStepForStage(stage).config.fields.some(rule => rule.name === input.name))" @click="addStringField(chainStepIndex(stage))">{{ t('jobs.chain.addRule') }}</el-button>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'DATE'">
                    <p class="field-hint">{{ t('jobs.chain.dateHint') }}</p>
                    <div v-for="(field, index) in chainStepForStage(stage).config.fields" :key="index" class="mapping-row number-rule-row">
                      <div class="number-rule-fields" :class="{ 'number-rule-fields-unary': field.action === 'TRUNCATE' }">
                        <el-form-item :label="t('jobs.chain.dateField')" :for="`${stage}-date-field-${index}`">
                          <el-select :id="`${stage}-date-field-${index}`" :model-value="field.name" :disabled="editorLocked" filterable :aria-label="t('jobs.chain.dateField')" v-string-rule-aria="{ invalid: !!chainDateErrors[chainStepIndex(stage)], describedBy: `chain-date-error-${chainStepIndex(stage)}` }" @update:model-value="updateDateField(chainStepIndex(stage), index, 'name', $event)">
                            <el-option v-if="field.name && !chainDateFields(chainStepIndex(stage)).some(input => input.name === field.name)" :label="field.name" :value="field.name" disabled />
                            <el-option v-for="input in chainDateFields(chainStepIndex(stage))" :key="input.name" :label="input.name" :value="input.name" :disabled="chainStepForStage(stage).config.fields.some((rule, ruleIndex) => ruleIndex !== index && rule.name === input.name)" />
                          </el-select>
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.dateAction')" :for="`${stage}-date-action-${index}`">
                          <el-select :id="`${stage}-date-action-${index}`" :model-value="field.action" :disabled="editorLocked" :aria-label="t('jobs.chain.dateAction')" @update:model-value="updateDateField(chainStepIndex(stage), index, 'action', $event)">
                            <el-option v-for="action in dateActions" :key="action" :label="t(`jobs.chain.dateActions.${action}`)" :value="action" />
                          </el-select>
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.dateUnit')" :for="`${stage}-date-unit-${index}`">
                          <el-select :id="`${stage}-date-unit-${index}`" :model-value="field.unit" :disabled="editorLocked" :aria-label="t('jobs.chain.dateUnit')" @update:model-value="updateDateField(chainStepIndex(stage), index, 'unit', $event)">
                            <el-option v-for="unit in dateFieldUnits(chainField(chainStepIndex(stage), field.name)?.type)" :key="unit" :label="t(`jobs.chain.dateUnits.${unit}`)" :value="unit" />
                          </el-select>
                        </el-form-item>
                        <el-form-item v-if="field.action === 'ADD'" :label="t('jobs.chain.dateAmount')" :for="`${stage}-date-amount-${index}`">
                          <el-input-number :id="`${stage}-date-amount-${index}`" :model-value="field.amount" :disabled="editorLocked" :min="-366000" :max="366000" :precision="0" controls-position="right" :aria-label="t('jobs.chain.dateAmount')" v-string-rule-aria="{ invalid: !!chainDateErrors[chainStepIndex(stage)], describedBy: `chain-date-error-${chainStepIndex(stage)}` }" @update:model-value="updateDateField(chainStepIndex(stage), index, 'amount', $event)" />
                        </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeRule')" @click="removeDateField(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <p v-if="!chainDateFields(chainStepIndex(stage)).length" class="field-hint">{{ t('jobs.chain.dateNoFields') }}</p>
                    <p :id="`chain-date-error-${chainStepIndex(stage)}`" class="inline-error" role="alert">{{ chainDateErrors[chainStepIndex(stage)] }}</p>
                    <el-button :disabled="editorLocked || !chainDateFields(chainStepIndex(stage)).some(input => !chainStepForStage(stage).config.fields.some(rule => rule.name === input.name))" @click="addDateField(chainStepIndex(stage))">{{ t('jobs.chain.addRule') }}</el-button>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'NUMBER'">
                    <p class="field-hint">{{ t('jobs.chain.numberHint') }}</p>
                    <div v-for="(field, index) in chainStepForStage(stage).config.fields" :key="index" class="mapping-row number-rule-row">
                      <div class="number-rule-fields" :class="{ 'number-rule-fields-unary': !binaryNumberAction(field.action) }">
                        <el-form-item :label="t('jobs.chain.numberField')" :for="`${stage}-number-field-${index}`">
                          <el-select :id="`${stage}-number-field-${index}`" :model-value="field.name" :disabled="editorLocked" :data-testid="`chain-number-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.numberField')" v-number-rule-aria="{ invalid: !!chainNumberErrors[chainStepIndex(stage)], describedBy: `chain-number-error-${chainStepIndex(stage)}` }" filterable @update:model-value="updateNumberField(chainStepIndex(stage), index, 'name', $event)">
                            <el-option v-if="field.name && !chainNumberFields(chainStepIndex(stage)).some(input => input.name === field.name)" :label="field.name" :value="field.name" disabled />
                            <el-option v-for="input in chainNumberFields(chainStepIndex(stage))" :key="input.name" :label="input.name" :value="input.name" :disabled="chainStepForStage(stage).config.fields.some((rule, ruleIndex) => ruleIndex !== index && rule.name === input.name)" />
                          </el-select>
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.numberAction')" :for="`${stage}-number-action-${index}`">
                          <el-select :id="`${stage}-number-action-${index}`" :model-value="field.action" :disabled="editorLocked" :data-testid="`chain-number-action-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.numberAction')" v-number-rule-aria="{ invalid: !!chainNumberErrors[chainStepIndex(stage)], describedBy: `chain-number-error-${chainStepIndex(stage)}` }" @update:model-value="updateNumberField(chainStepIndex(stage), index, 'action', $event)">
                            <el-option v-for="action in numberActions" :key="action" :label="action" :value="action" />
                          </el-select>
                        </el-form-item>
                        <el-form-item v-if="binaryNumberAction(field.action)" :label="t('jobs.chain.numberOperand')" :for="`${stage}-number-operand-${index}`">
                          <el-input :id="`${stage}-number-operand-${index}`" :model-value="field.operand ?? ''" :disabled="editorLocked" :maxlength="128" inputmode="decimal" :data-testid="`chain-number-operand-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.numberOperand')" v-number-rule-aria="{ invalid: !!chainNumberErrors[chainStepIndex(stage)], describedBy: `chain-number-error-${chainStepIndex(stage)}` }" @update:model-value="updateNumberField(chainStepIndex(stage), index, 'operand', $event)" />
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.numberRoundingMode')" :for="`${stage}-number-rounding-${index}`">
                          <el-select :id="`${stage}-number-rounding-${index}`" :model-value="field.roundingMode" :disabled="editorLocked" :data-testid="`chain-number-rounding-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.numberRoundingMode')" v-number-rule-aria="{ invalid: !!chainNumberErrors[chainStepIndex(stage)], describedBy: `chain-number-error-${chainStepIndex(stage)}` }" @update:model-value="updateNumberField(chainStepIndex(stage), index, 'roundingMode', $event)">
                            <el-option v-for="mode in numberRoundingModes" :key="mode" :label="mode" :value="mode" />
                          </el-select>
                        </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeRule')" @click="removeNumberField(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <p v-if="!chainNumberFields(chainStepIndex(stage)).length" class="field-hint">{{ t('jobs.chain.numberNoFields') }}</p>
                    <p :id="`chain-number-error-${chainStepIndex(stage)}`" class="inline-error" role="alert">{{ chainNumberErrors[chainStepIndex(stage)] }}</p>
                    <el-button :disabled="editorLocked || !chainNumberFields(chainStepIndex(stage)).some(input => !chainStepForStage(stage).config.fields.some(rule => rule.name === input.name))" @click="addNumberField(chainStepIndex(stage))">{{ t('jobs.chain.addRule') }}</el-button>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'NULL_POLICY'">
                    <div v-for="(field, index) in chainStepForStage(stage).config.fields" :key="index" class="mapping-row">
                      <el-form-item :label="t('jobs.chain.nullField')" :for="`${stage}-field-${index}`">
                        <el-select :id="`${stage}-field-${index}`" :model-value="field.name" :disabled="editorLocked" filterable @update:model-value="updateNullPolicyField(chainStepIndex(stage), index, 'name', $event)">
                          <el-option v-for="input in chainInputFields(chainStepIndex(stage))" :key="input.name" :label="input.name" :value="input.name" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.nullAction')" :for="`${stage}-action-${index}`">
                        <el-select :id="`${stage}-action-${index}`" :model-value="field.action" :disabled="editorLocked" @update:model-value="updateNullPolicyField(chainStepIndex(stage), index, 'action', $event)">
                          <el-option :label="t('jobs.chain.nullFail')" value="FAIL" /><el-option :label="t('jobs.chain.nullDefault')" value="DEFAULT" />
                        </el-select>
                      </el-form-item>
                      <el-form-item v-if="field.action === 'DEFAULT'" :label="t('jobs.chain.nullValue')" :for="`${stage}-value-${index}`">
                        <el-select v-if="chainField(chainStepIndex(stage), field.name)?.type === 'BOOLEAN'" :id="`${stage}-value-${index}`" :model-value="field.value" :disabled="editorLocked" @update:model-value="updateNullPolicyField(chainStepIndex(stage), index, 'value', $event)">
                          <el-option :label="t('jobs.chain.booleanTrue')" :value="true" /><el-option :label="t('jobs.chain.booleanFalse')" :value="false" />
                        </el-select>
                        <el-input v-else :id="`${stage}-value-${index}`" :model-value="String(field.value ?? '')" :disabled="editorLocked" @update:model-value="updateNullPolicyField(chainStepIndex(stage), index, 'value', $event)" />
                      </el-form-item>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeRule')" @click="removeNullPolicyField(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <el-button :disabled="editorLocked" @click="addNullPolicyField(chainStepIndex(stage))">{{ t('jobs.chain.addRule') }}</el-button>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'SORT'">
                    <p class="field-hint">{{ t('jobs.chain.sortHint') }}</p>
                    <p v-if="!chainSortFields(chainStepIndex(stage)).length" class="field-hint">{{ t('jobs.chain.sortNoFields') }}</p>
                    <div v-for="(key, index) in chainStepForStage(stage).config.keys" :key="index" class="stateful-row">
                      <div class="stateful-fields stateful-sort-fields">
                        <el-form-item :label="t('jobs.chain.sortKeyField')" :for="`${stage}-sort-field-${index}`">
                          <el-select :id="`${stage}-sort-field-${index}`" :model-value="key.field" :disabled="editorLocked" :data-testid="`chain-sort-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.sortKeyField')" filterable @update:model-value="updateSortKey(chainStepIndex(stage), index, 'field', $event)">
                            <el-option v-if="key.field && !chainSortFields(chainStepIndex(stage)).some(field => field.name === key.field)" :label="key.field" :value="key.field" />
                            <el-option v-for="field in chainSortFields(chainStepIndex(stage))" :key="field.name" :label="field.name" :value="field.name" :disabled="chainStepForStage(stage).config.keys.some((item, itemIndex) => itemIndex !== index && item.field === field.name)" />
                          </el-select>
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.sortDirection')" :for="`${stage}-sort-direction-${index}`">
                          <el-select :id="`${stage}-sort-direction-${index}`" :model-value="key.direction" :disabled="editorLocked" :data-testid="`chain-sort-direction-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.sortDirection')" @update:model-value="updateSortKey(chainStepIndex(stage), index, 'direction', $event)">
                            <el-option v-for="direction in sortDirections" :key="direction" :label="t(`jobs.chain.sortDirections.${direction}`)" :value="direction" />
                          </el-select>
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.sortNulls')" :for="`${stage}-sort-nulls-${index}`">
                          <el-select :id="`${stage}-sort-nulls-${index}`" :model-value="key.nulls" :disabled="editorLocked" :data-testid="`chain-sort-nulls-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.sortNulls')" @update:model-value="updateSortKey(chainStepIndex(stage), index, 'nulls', $event)">
                            <el-option v-for="nulls in sortNullOrders" :key="nulls" :label="t(`jobs.chain.sortNullOrders.${nulls}`)" :value="nulls" />
                          </el-select>
                        </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked || chainStepForStage(stage).config.keys.length <= 1" :aria-label="t('jobs.chain.removeSortKey')" @click="removeSortKey(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <el-button :disabled="editorLocked || chainStepForStage(stage).config.keys.length >= 8" :data-testid="`chain-add-sort-key-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.addSortKey')" @click="addSortKey(chainStepIndex(stage))">{{ t('jobs.chain.addSortKey') }}</el-button>
                    <div class="budget-grid stateful-budget">
                      <el-form-item :label="t('jobs.chain.bufferedRows')" :for="`${stage}-buffered-rows`">
                        <el-input-number :id="`${stage}-buffered-rows`" :model-value="statefulBudgetValue(chainStepIndex(stage), 'maxRows')" :disabled="editorLocked" :min="1" :max="100000" :precision="0" controls-position="right" :data-testid="`chain-buffered-rows-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.bufferedRows')" @update:model-value="updateStatefulBudget(chainStepIndex(stage), 'maxRows', $event)" />
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.bufferedBytes')" :for="`${stage}-buffered-bytes`">
                        <el-input-number :id="`${stage}-buffered-bytes`" :model-value="statefulBudgetValue(chainStepIndex(stage), 'maxBufferBytes')" :disabled="editorLocked" :min="1024" :max="67108864" :precision="0" controls-position="right" :data-testid="`chain-buffered-bytes-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.bufferedBytes')" @update:model-value="updateStatefulBudget(chainStepIndex(stage), 'maxBufferBytes', $event)" />
                      </el-form-item>
                    </div>
                    <p :id="`chain-stateful-error-${chainStepIndex(stage)}`" class="inline-error" role="alert">{{ chainStatefulErrors[chainStepIndex(stage)] }}</p>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'DEDUP'">
                    <p class="field-hint">{{ t('jobs.chain.dedupHint') }}</p>
                    <p v-if="!chainDedupFields(chainStepIndex(stage)).length" class="field-hint">{{ t('jobs.chain.dedupNoFields') }}</p>
                    <div v-for="(key, index) in chainStepForStage(stage).config.keys" :key="index" class="stateful-row">
                      <div class="stateful-fields stateful-dedup-fields">
                        <el-form-item :label="t('jobs.chain.dedupKeyField')" :for="`${stage}-dedup-field-${index}`">
                          <el-select :id="`${stage}-dedup-field-${index}`" :model-value="key" :disabled="editorLocked" :data-testid="`chain-dedup-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.dedupKeyField')" filterable @update:model-value="updateDedupKey(chainStepIndex(stage), index, $event)">
                            <el-option v-if="key && !chainDedupFields(chainStepIndex(stage)).some(field => field.name === key)" :label="key" :value="key" />
                            <el-option v-for="field in chainDedupFields(chainStepIndex(stage))" :key="field.name" :label="field.name" :value="field.name" :disabled="chainStepForStage(stage).config.keys.some((item, itemIndex) => itemIndex !== index && item === field.name)" />
                          </el-select>
                        </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked || chainStepForStage(stage).config.keys.length <= 1" :aria-label="t('jobs.chain.removeDedupKey')" @click="removeDedupKey(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <el-button :disabled="editorLocked || chainStepForStage(stage).config.keys.length >= 8" :data-testid="`chain-add-dedup-key-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.addDedupKey')" @click="addDedupKey(chainStepIndex(stage))">{{ t('jobs.chain.addDedupKey') }}</el-button>
                    <p class="field-hint" :id="`${stage}-dedup-keep-hint`">{{ t('jobs.chain.dedupKeepFirst') }}</p>
                    <div class="budget-grid stateful-budget">
                      <el-form-item :label="t('jobs.chain.bufferedRows')" :for="`${stage}-buffered-rows`">
                        <el-input-number :id="`${stage}-buffered-rows`" :model-value="statefulBudgetValue(chainStepIndex(stage), 'maxRows')" :disabled="editorLocked" :min="1" :max="100000" :precision="0" controls-position="right" :data-testid="`chain-buffered-rows-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.bufferedRows')" @update:model-value="updateStatefulBudget(chainStepIndex(stage), 'maxRows', $event)" />
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.bufferedBytes')" :for="`${stage}-buffered-bytes`">
                        <el-input-number :id="`${stage}-buffered-bytes`" :model-value="statefulBudgetValue(chainStepIndex(stage), 'maxBufferBytes')" :disabled="editorLocked" :min="1024" :max="67108864" :precision="0" controls-position="right" :data-testid="`chain-buffered-bytes-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.bufferedBytes')" @update:model-value="updateStatefulBudget(chainStepIndex(stage), 'maxBufferBytes', $event)" />
                      </el-form-item>
                    </div>
                    <p :id="`chain-stateful-error-${chainStepIndex(stage)}`" class="inline-error" role="alert">{{ chainStatefulErrors[chainStepIndex(stage)] }}</p>
                  </template>
                  <template v-else-if="chainStepForStage(stage).kind === 'GROUP_BY'">
                    <p class="field-hint">{{ t('jobs.chain.groupByHint') }}</p>
                    <p v-if="!chainStepForStage(stage).config.groupBy.length" class="field-hint">{{ t('jobs.chain.groupByGlobal') }}</p>
                    <div v-for="(key, index) in chainStepForStage(stage).config.groupBy" :key="index" class="stateful-row">
                      <div class="stateful-fields stateful-dedup-fields">
                        <el-form-item :label="t('jobs.chain.groupByField')" :for="`${stage}-group-field-${index}`">
                          <el-select :id="`${stage}-group-field-${index}`" :model-value="key" :disabled="editorLocked" :data-testid="`chain-group-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.groupByField')" filterable @update:model-value="updateGroupByField(chainStepIndex(stage), index, $event)">
                            <el-option v-if="key && !chainGroupByFields(chainStepIndex(stage)).some(field => field.name === key)" :label="key" :value="key" />
                            <el-option v-for="field in chainGroupByFields(chainStepIndex(stage))" :key="field.name" :label="field.name" :value="field.name" :disabled="chainStepForStage(stage).config.groupBy.some((item, itemIndex) => itemIndex !== index && item === field.name)" />
                          </el-select>
                        </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked" :aria-label="t('jobs.chain.removeGroupByField')" @click="removeGroupByField(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                    </div>
                    <el-button :disabled="editorLocked || chainStepForStage(stage).config.groupBy.length >= 8" :data-testid="`chain-add-group-field-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.addGroupByField')" @click="addGroupByField(chainStepIndex(stage))">{{ t('jobs.chain.addGroupByField') }}</el-button>
                    <h3 class="stateful-title">{{ t('jobs.chain.aggregates') }}</h3>
                    <div v-for="(aggregate, index) in chainStepForStage(stage).config.aggregates" :key="index" class="stateful-row">
                      <div class="stateful-fields aggregate-fields">
                        <el-form-item :label="t('jobs.chain.aggregateName')" :for="`${stage}-aggregate-name-${index}`">
                          <el-input :id="`${stage}-aggregate-name-${index}`" :model-value="aggregate.name" :disabled="editorLocked" maxlength="128" :data-testid="`chain-aggregate-name-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.aggregateName')" @update:model-value="updateAggregate(chainStepIndex(stage), index, 'name', $event)" />
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.aggregateFunction')" :for="`${stage}-aggregate-function-${index}`">
                          <el-select :id="`${stage}-aggregate-function-${index}`" :model-value="aggregate.function" :disabled="editorLocked" :data-testid="`chain-aggregate-function-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.aggregateFunction')" @update:model-value="updateAggregate(chainStepIndex(stage), index, 'function', $event)">
                            <el-option v-for="fn in aggregateFunctions" :key="fn" :label="t(`jobs.chain.aggregateFunctions.${fn}`)" :value="fn" />
                          </el-select>
                        </el-form-item>
                        <el-form-item :label="t('jobs.chain.aggregateField')" :for="`${stage}-aggregate-field-${index}`">
                          <el-select v-if="aggregateHasField(aggregate)" :id="`${stage}-aggregate-field-${index}`" :model-value="aggregate.field" :disabled="editorLocked" clearable :data-testid="`chain-aggregate-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.aggregateField')" filterable @update:model-value="updateAggregate(chainStepIndex(stage), index, 'field', $event)">
                            <el-option v-for="field in chainAggregateFields(chainStepIndex(stage), aggregate.function)" :key="field.name" :label="field.name" :value="field.name" />
                          </el-select>
                          <el-select v-else :id="`${stage}-aggregate-field-${index}`" :model-value="''" disabled :data-testid="`chain-aggregate-field-${chainStepIndex(stage)}-${index}`" :aria-label="t('jobs.chain.aggregateField')">
                            <el-option :label="t('jobs.chain.aggregateCountAll')" value="" />
                          </el-select>
                        </el-form-item>
                      </div>
                      <el-button :disabled="editorLocked || chainStepForStage(stage).config.aggregates.length <= 1" :aria-label="t('jobs.chain.removeAggregate')" @click="removeAggregate(chainStepIndex(stage), index)">{{ t('common.delete') }}</el-button>
                      <el-button v-if="aggregate.function === 'COUNT' && !aggregateHasField(aggregate)" :disabled="editorLocked || !chainAggregateFields(chainStepIndex(stage), 'COUNT').length" :aria-label="t('jobs.chain.aggregateAddField')" @click="updateAggregate(chainStepIndex(stage), index, 'field', chainAggregateFields(chainStepIndex(stage), 'COUNT')[0]?.name || '')">{{ t('jobs.chain.aggregateAddField') }}</el-button>
                    </div>
                    <el-button :disabled="editorLocked || chainStepForStage(stage).config.aggregates.length >= 16" :data-testid="`chain-add-aggregate-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.addAggregate')" @click="addAggregate(chainStepIndex(stage))">{{ t('jobs.chain.addAggregate') }}</el-button>
                    <div class="budget-grid stateful-budget">
                      <el-form-item :label="t('jobs.chain.groupBudget')" :for="`${stage}-group-budget`">
                        <el-input-number :id="`${stage}-group-budget`" :model-value="statefulBudgetValue(chainStepIndex(stage), 'maxGroups')" :disabled="editorLocked" :min="1" :max="100000" :precision="0" controls-position="right" :data-testid="`chain-group-budget-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.groupBudget')" @update:model-value="updateStatefulBudget(chainStepIndex(stage), 'maxGroups', $event)" />
                      </el-form-item>
                      <el-form-item :label="t('jobs.chain.stateBudget')" :for="`${stage}-state-budget`">
                        <el-input-number :id="`${stage}-state-budget`" :model-value="statefulBudgetValue(chainStepIndex(stage), 'maxStateBytes')" :disabled="editorLocked" :min="1024" :max="67108864" :precision="0" controls-position="right" :data-testid="`chain-state-budget-${chainStepIndex(stage)}`" :aria-label="t('jobs.chain.stateBudget')" @update:model-value="updateStatefulBudget(chainStepIndex(stage), 'maxStateBytes', $event)" />
                      </el-form-item>
                    </div>
                    <p :id="`chain-stateful-error-${chainStepIndex(stage)}`" class="inline-error" role="alert">{{ chainStatefulErrors[chainStepIndex(stage)] }}</p>
                  </template>
                </template>
              </template>
              <template v-else-if="stage === 'sink' && isFileSink">
                <details class="node-help"><summary>{{ t('jobs.workspace.nodeHelp') }}</summary><p class="field-hint">{{ t('jobs.fileOutput.hint') }}</p></details>
                <div class="endpoint-grid">
                  <el-form-item :label="t('jobs.fileOutput.format')" for="file-output-format">
                    <el-select id="file-output-format" :model-value="form.fileSink.format" :disabled="editorLocked" :aria-label="t('jobs.fileOutput.format')" @update:model-value="form.fileSink.format = $event">
                      <el-option label="CSV" value="CSV" />
                      <el-option label="JSON_ARRAY" value="JSON_ARRAY" />
                      <el-option label="NDJSON" value="NDJSON" />
                      <el-option label="XLSX" value="XLSX" />
                    </el-select>
                  </el-form-item>
                </div>
                <details class="execution-limits">
                  <summary>{{ t('jobs.workspace.limits') }}</summary>
                <div class="budget-grid">
                  <el-form-item :label="t('jobs.fileOutput.maxRows')" for="file-output-max-rows">
                    <el-input-number id="file-output-max-rows" :model-value="form.fileSink.maxRows" :disabled="editorLocked" :min="1" :max="100000" :precision="0" controls-position="right" :aria-label="t('jobs.fileOutput.maxRows')" @update:model-value="form.fileSink.maxRows = $event" />
                  </el-form-item>
                  <el-form-item :label="t('jobs.fileOutput.timeoutSeconds')" for="file-output-timeout">
                    <el-input-number id="file-output-timeout" :model-value="form.fileSink.timeoutSeconds" :disabled="editorLocked" :min="1" :max="600" :precision="0" controls-position="right" :aria-label="t('jobs.fileOutput.timeoutSeconds')" @update:model-value="form.fileSink.timeoutSeconds = $event" />
                  </el-form-item>
                  <el-form-item :label="t('jobs.fileOutput.maxValueBytes')" for="file-output-max-value-bytes">
                    <el-input-number id="file-output-max-value-bytes" :model-value="form.fileSink.maxValueBytes" :disabled="editorLocked" :min="1024" :max="1048576" :precision="0" controls-position="right" :aria-label="t('jobs.fileOutput.maxValueBytes')" @update:model-value="form.fileSink.maxValueBytes = $event" />
                  </el-form-item>
                  <el-form-item :label="t('jobs.fileOutput.maxBytes')" for="file-output-max-bytes">
                    <el-input-number id="file-output-max-bytes" :model-value="form.fileSink.maxBytes" :disabled="editorLocked" :min="minFileOutputBytes" :max="maxFileBytes" :precision="0" controls-position="right" :aria-label="t('jobs.fileOutput.maxBytes')" @update:model-value="form.fileSink.maxBytes = $event" />
                  </el-form-item>
                </div>
                </details>
                <p id="file-output-error" class="inline-error" :role="fileSinkError ? 'alert' : undefined">{{ fileSinkError }}</p>
                <div class="chain-preview">
                  <h3>{{ t('jobs.chain.sinkPreview') }}</h3>
                  <p class="field-hint">{{ t('jobs.fileOutput.previewHint') }}</p>
                  <table v-if="chainOutputFields.length" class="output-fields"><thead><tr><th scope="col">{{ t('jobs.file.schema.name') }}</th><th scope="col">{{ t('jobs.file.schema.type') }}</th><th scope="col">{{ t('jobs.file.schema.nullable') }}</th></tr></thead><tbody><tr v-for="field in chainOutputFields" :key="field.name"><td><code>{{ field.name }}</code></td><td>{{ field.type }}</td><td>{{ t(field.nullable ? 'jobs.file.nullableYes' : 'jobs.file.nullableNo') }}</td></tr></tbody></table>
                  <p v-if="!chainOutputFields.length" class="field-hint">{{ t('jobs.chain.empty') }}</p>
                </div>
              </template>
              <template v-else-if="stage !== 'mapping'">
                <template v-if="stage === 'source' && form.sourceKind === 'JDBC_SOURCE'">
                  <el-form-item :label="t('jobs.query.mode')" for="source-query-mode" class="query-mode-field">
                    <el-select id="source-query-mode" :model-value="isQuerySource ? 'QUERY' : 'TABLE'" :disabled="editorLocked" data-testid="source-query-mode" :aria-label="t('jobs.query.mode')" @update:model-value="changeQuerySourceMode">
                      <el-option :label="t('jobs.query.tableMode')" value="TABLE" />
                      <el-option :label="t('jobs.query.queryMode')" value="QUERY" />
                    </el-select>
                  </el-form-item>
                  <template v-if="isQuerySource">
                    <el-form-item :label="t('jobs.query.sql')" for="source-query-sql">
                      <el-input id="source-query-sql" :model-value="form.source.querySql || ''" type="textarea" :rows="8" maxlength="16384" :disabled="editorLocked" :aria-label="t('jobs.query.sql')" data-testid="source-query-sql" @update:model-value="updateQuerySql" />
                      <p class="field-hint">{{ t('jobs.query.sqlHint') }}</p>
                    </el-form-item>
                    <el-form-item :label="t('jobs.query.parameters')" for="source-query-parameters">
                      <el-input id="source-query-parameters" :model-value="queryParameterText" type="textarea" :rows="6" :disabled="editorLocked" :spellcheck="false" :aria-label="t('jobs.query.parameters')" data-testid="source-query-parameters" @update:model-value="updateQueryParameters" />
                      <p :class="queryParameterError ? 'inline-error' : 'field-hint'" role="alert">{{ queryParameterError || t('jobs.query.parametersHint') }}</p>
                    </el-form-item>
                    <p v-if="queryDraftError" class="inline-error" role="alert" data-testid="query-draft-error">{{ queryDraftError }}</p>
                  </template>
                </template>
                <el-form-item v-if="!isQuerySource || stage !== 'source'" :label="t('jobs.binding.mode')" :for="`${stage}-binding-mode`" class="binding-mode-field">
                  <el-select :id="`${stage}-binding-mode`" :model-value="form[stage].bindingMode" :disabled="editorLocked" :data-testid="`${stage}-binding-mode`" :aria-label="t('jobs.binding.modeFor', { stage: t(`jobs.stage.${stage}`) })" @update:model-value="changeBindingMode(stage, $event)">
                    <el-option :label="t('jobs.binding.modeId')" value="ID" />
                    <el-option :label="t('jobs.binding.modeRef')" value="REF" />
                  </el-select>
                  <p class="field-hint">{{ t('jobs.binding.modeHint') }}</p>
                </el-form-item>
                <div class="endpoint-grid">
                  <el-form-item v-if="form[stage].bindingMode === 'REF'" :label="t('jobs.binding.ref')" :for="`${stage}-data-source-ref`" class="binding-ref-field">
                    <div class="binding-ref-row">
                      <el-input :id="`${stage}-data-source-ref`" :model-value="form[stage].dataSourceRef" maxlength="128" :disabled="editorLocked || resolveLoading[stage]" :data-testid="`${stage}-data-source-ref`" :aria-label="t('jobs.binding.refFor', { stage: t(`jobs.stage.${stage}`) })" @update:model-value="setBindingRef(stage, $event)" />
                      <el-button :disabled="editorLocked || resolveLoading[stage] || !form[stage].dataSourceRef.trim()" :loading="resolveLoading[stage]" :data-testid="`${stage}-resolve`" @click="resolveDataSource(stage)">{{ t('jobs.binding.resolve') }}</el-button>
                    </div>
                    <p v-if="resolveErrors[stage]" class="inline-error" role="alert" :data-testid="`${stage}-resolve-error`">{{ resolveErrors[stage] }}</p>
                    <p v-else-if="resolvedDataSources[stage]" class="field-hint" :data-testid="`${stage}-resolved`">{{ t('jobs.binding.resolved', { id: resolvedDataSources[stage].id, name: resolvedDataSources[stage].name, type: resolvedDataSources[stage].dbType || '—' }) }}</p>
                  </el-form-item>
                  <el-form-item v-else :label="t('jobs.dataSource')" :for="`${stage}-source`">
                    <el-select :id="`${stage}-source`" :model-value="form[stage].dataSourceId" filterable remote clearable :remote-method="loadSources" :loading="sourcesLoading" :aria-label="t('jobs.dataSourceFor', { stage: t(`jobs.stage.${stage}`) })" @update:model-value="changeDataSource(stage, $event)">
                      <el-option v-if="form[stage].dataSourceId && !sources.some(item => item.id === form[stage].dataSourceId)" :label="`#${form[stage].dataSourceId}`" :value="form[stage].dataSourceId" />
                      <el-option v-for="source in sources" :key="source.id" :label="`${source.name} (${source.dbType})`" :value="source.id" />
                    </el-select>
                  </el-form-item>
                  <el-form-item :label="t('jobs.namespace')" :for="`${stage}-schema`">
                    <template v-if="stage === 'sink' && form.sink.tableCreation">
                      <el-input id="sink-schema" :model-value="form.sink.schema" list="sink-namespaces" :disabled="editorLocked"
                        :aria-label="t('jobs.namespaceFor', { stage: t('jobs.stage.sink') })" @update:model-value="typeTargetName('schema', $event)" />
                      <datalist id="sink-namespaces"><option v-for="name in metadata.sink.schemas" :key="name" :value="name" /></datalist>
                    </template>
                    <el-select v-else :id="`${stage}-schema`" :model-value="form[stage].schema" filterable clearable :disabled="editorLocked || !bindingConnectionId(stage) || metadata[stage].loading" :loading="metadata[stage].loading" :aria-label="t('jobs.namespaceFor', { stage: t(`jobs.stage.${stage}`) })" @update:model-value="changeSchema(stage, $event)">
                      <el-option v-if="form[stage].schema && !metadata[stage].schemas.includes(form[stage].schema)" :label="form[stage].schema" :value="form[stage].schema" />
                      <el-option v-for="schema in metadata[stage].schemas" :key="schema" :label="schema" :value="schema" />
                    </el-select>
                  </el-form-item>
                  <el-form-item :label="t('jobs.table')" :for="`${stage}-table`">
                    <template v-if="stage === 'sink' && form.sink.tableCreation">
                      <el-input id="sink-table" :model-value="form.sink.table" list="sink-table-names" :disabled="editorLocked"
                        :aria-label="t('jobs.tableFor', { stage: t('jobs.stage.sink') })" @update:model-value="typeTargetName('table', $event)" />
                      <datalist id="sink-table-names"><option v-for="item in metadata.sink.tables" :key="item.tableName" :value="item.tableName" /></datalist>
                    </template>
                    <el-select v-else :id="`${stage}-table`" :model-value="form[stage].table" filterable clearable :disabled="editorLocked || !bindingConnectionId(stage) || !form[stage].schema || metadata[stage].loading" :aria-label="t('jobs.tableFor', { stage: t(`jobs.stage.${stage}`) })" @update:model-value="changeTable(stage, $event)">
                      <el-option v-if="form[stage].table && !metadata[stage].tables.some(item => item.tableName === form[stage].table)" :label="form[stage].table" :value="form[stage].table" />
                      <el-option v-for="table in metadata[stage].tables" :key="table.tableName" :label="table.tableName" :value="table.tableName" />
                    </el-select>
                  </el-form-item>
                </div>
                <p v-if="!isQuerySource || stage !== 'source'" class="field-hint">{{ t('jobs.namespaceHint') }}</p>
                <template v-if="userStore.canOperate && (!isQuerySource || stage !== 'source')">
                  <p v-if="sourcesTotal > sources.length" class="field-hint">{{ t('jobs.sourceSearchHint') }}</p>
                  <p v-if="sourcesError" class="inline-error" role="alert">{{ sourcesError }}</p>
                  <p v-if="metadata[stage].error" class="inline-error" role="alert">{{ metadata[stage].error }}</p>
                  <el-button :disabled="editorLocked || !bindingConnectionId(stage)" :loading="metadata[stage].loading" @click="loadMetadata(stage)">{{ t('jobs.reloadMetadata') }}</el-button>
                </template>
                <template v-if="stage === 'source' && !isQuerySource">
                  <el-form-item :label="t('jobs.where')" for="source-where" class="where-field">
                    <el-input id="source-where" :model-value="form.source.whereCondition" type="textarea" :rows="2" maxlength="1024" :aria-label="t('jobs.where')" @update:model-value="setConfig('source', 'whereCondition', $event)" />
                    <p class="field-hint">{{ t('jobs.whereHint') }}</p>
                  </el-form-item>
                  <details class="execution-limits incremental-config" :open="!!(form.source.watermarkMode || (form.source.watermarkColumns && form.source.watermarkColumns.length) || form.source.deleteFlagColumn || form.sink.writeMode === 'DELETE_MARKED')">
                    <summary>{{ t('jobs.incremental.title') }}</summary>
                    <div class="endpoint-grid">
                      <el-form-item :label="t('jobs.incremental.watermarkMode')" for="source-watermark-mode">
                        <el-select id="source-watermark-mode" :model-value="form.source.watermarkMode || ''" clearable :disabled="editorLocked" data-testid="source-watermark-mode" :aria-label="t('jobs.incremental.watermarkMode')" @update:model-value="setConfig('source', 'watermarkMode', $event || '')">
                          <el-option :label="t('jobs.incremental.modeNone')" value="" />
                          <el-option :label="t('jobs.incremental.modeAppendOnly')" value="APPEND_ONLY" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.incremental.watermarkColumns')" for="source-watermark-columns">
                        <el-select id="source-watermark-columns" :model-value="form.source.watermarkColumns || []" multiple filterable allow-create default-first-option clearable :disabled="editorLocked || !form.source.watermarkMode" data-testid="source-watermark-columns" :aria-label="t('jobs.incremental.watermarkColumns')" @update:model-value="setConfig('source', 'watermarkColumns', Array.isArray($event) ? $event : [])">
                          <el-option v-for="column in metadata.source.columns" :key="column.columnName" :label="columnLabel(column)" :value="column.columnName" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :label="t('jobs.incremental.deleteFlagColumn')" for="source-delete-flag-column">
                        <el-select id="source-delete-flag-column" :model-value="form.source.deleteFlagColumn || ''" filterable allow-create default-first-option clearable :disabled="editorLocked" data-testid="source-delete-flag-column" :aria-label="t('jobs.incremental.deleteFlagColumn')" @update:model-value="setConfig('source', 'deleteFlagColumn', $event || '')">
                          <el-option v-for="column in metadata.source.columns" :key="column.columnName" :label="columnLabel(column)" :value="column.columnName" />
                        </el-select>
                      </el-form-item>
                    </div>
                    <p class="field-hint">{{ t('jobs.incremental.hint') }}</p>
                  </details>
                </template>
                <template v-else>
                  <TargetTableCreation :config="form.sink" :node-id="linearSinkId" :fields="targetFieldNames"
                    :active="linearDialogOpen && selectedStage === 'sink'" :disabled="editorLocked" :dialect="linearSinkDialect"
                    :actions="tableActions" @change="changeTableCreation" />
                  <el-form-item :label="t('jobs.writeMode')" for="sink-write-mode" class="write-mode-field">
                    <el-select id="sink-write-mode" :model-value="form.sink.writeMode || 'INSERT'" :disabled="editorLocked" data-testid="sink-write-mode" :aria-label="t('jobs.writeMode')" @update:model-value="setConfig('sink', 'writeMode', $event || 'INSERT')">
                      <el-option :label="t('jobs.writeModes.INSERT')" value="INSERT" />
                      <el-option :label="t('jobs.writeModes.UPSERT')" value="UPSERT" :disabled="hasRejectPolicy" />
                      <el-option :label="t('jobs.writeModes.DELETE_MARKED')" value="DELETE_MARKED" :disabled="hasRejectPolicy" />
                    </el-select>
                    <p v-if="hasRejectPolicy" :class="rejectTopologyAllowed(form) ? 'field-hint' : 'inline-error'">{{ t(rejectTopologyAllowed(form) ? 'dfDesign.jdbcRejectTarget' : 'dfDesign.jdbcRejectTopology') }}</p>
                    <p v-else class="field-hint">{{ t(`jobs.writeModes.hint_${form.sink.writeMode || 'INSERT'}`) }}</p>
                  </el-form-item>
                  <details class="execution-limits"><summary>{{ t('jobs.workspace.limits') }}</summary><div class="budget-grid">
                    <el-form-item v-for="key in budgetKeys" :key="key" :label="t(`jobs.budget.${key}`)" :for="`sink-${key}`">
                      <el-input-number :id="`sink-${key}`" :model-value="form.sink[key]" :min="1" :precision="0" controls-position="right" :aria-label="t(`jobs.budget.${key}`)" @update:model-value="setConfig('sink', key, $event ?? null)" />
                    </el-form-item>
                  </div></details>
                  <div v-if="chainEnabled" class="chain-preview">
                    <h3>{{ t('jobs.chain.sinkPreview') }}</h3>
                    <p class="field-hint">{{ t('jobs.chain.sinkPreviewHint') }}</p>
                    <table v-if="chainOutputFields.length" class="output-fields"><thead><tr><th scope="col">{{ t('jobs.file.schema.name') }}</th><th scope="col">{{ t('jobs.file.schema.type') }}</th><th scope="col">{{ t('jobs.file.schema.nullable') }}</th></tr></thead><tbody><tr v-for="field in chainOutputFields" :key="field.name"><td><code>{{ field.name }}</code></td><td>{{ field.type }}</td><td>{{ t(field.nullable ? 'jobs.file.nullableYes' : 'jobs.file.nullableNo') }}</td></tr></tbody></table>
                    <p v-if="!chainOutputFields.length" class="field-hint">{{ t('jobs.chain.empty') }}</p>
                  </div>
                </template>
              </template>
              <template v-else>
                <p class="field-hint">{{ t(form.sink.tableCreation ? 'dfTableCreation.mappingHint' : 'jobs.mappingHint') }}</p>
                <div v-for="(mapping, index) in form.mappings" :key="index" class="mapping-row">
                  <el-form-item :label="t('jobs.sourceColumnNumber', { number: index + 1 })" :for="`mapping-source-${index}`">
                    <el-select :id="`mapping-source-${index}`" :model-value="mapping.source" :disabled="mappingLocked" filterable :allow-create="isQuerySource" :default-first-option="isQuerySource" :aria-label="t('jobs.sourceColumnNumber', { number: index + 1 })" @update:model-value="updateMapping(index, 'source', $event)">
                      <el-option v-if="mapping.source && !sourceColumns.some(column => column.columnName === mapping.source)" :label="mapping.source" :value="mapping.source" />
                      <el-option v-for="column in sourceColumns" :key="column.columnName" :label="columnLabel(column)" :value="column.columnName" :disabled="columnUsed(index, 'source', column.columnName)" />
                    </el-select>
                  </el-form-item>
                  <el-form-item :label="t('jobs.targetColumnNumber', { number: index + 1 })" :for="`mapping-target-${index}`">
                    <el-input v-if="form.sink.tableCreation" :id="`mapping-target-${index}`" :model-value="mapping.target" :disabled="mappingLocked"
                      :aria-label="t('jobs.targetColumnNumber', { number: index + 1 })" @update:model-value="updateMapping(index, 'target', $event)" />
                    <el-select v-else :id="`mapping-target-${index}`" :model-value="mapping.target" :disabled="mappingLocked" filterable :aria-label="t('jobs.targetColumnNumber', { number: index + 1 })" @update:model-value="updateMapping(index, 'target', $event)">
                      <el-option v-if="mapping.target && !metadata.sink.columns.some(column => column.columnName === mapping.target)" :label="mapping.target" :value="mapping.target" />
                      <el-option v-for="column in metadata.sink.columns" :key="column.columnName" :label="columnLabel(column)" :value="column.columnName" :disabled="columnUsed(index, 'target', column.columnName)" />
                    </el-select>
                  </el-form-item>
                  <el-button v-if="userStore.canOperate" :disabled="editorLocked" :aria-label="t('jobs.removeMappingNumber', { number: index + 1 })" @click="removeMapping(index)">{{ t('common.delete') }}</el-button>
                </div>
                <p v-if="!form.mappings.length" class="field-hint">{{ t('jobs.noMappings') }}</p>
                <el-button v-if="userStore.canOperate" :disabled="mappingLocked" @click="addMapping">{{ t('jobs.addMapping') }}</el-button>
              </template>
              <NodeSamplePreview
                v-if="userStore.canOperate && !dagEnabled && !isQuerySource && (stage === 'source' || stage === 'mapping' || stage.startsWith('chain:'))"
                :flow-id="flow?.id || ''"
                :revision="flow?.revision ?? 0"
                :dirty="dirty"
                :node-id="previewNodeIdForStage(stage)"
                :source-kind="form.sourceKind"
                :reject-blocked="previewRejectBlockedForStage(stage)"
                :active="activeTab === 'design' && selectedStage === stage"
                :disabled="editorLocked"
              />
            </el-card>
          </li>
        </ol>
        </FlowNodeDialog>
        </div>
        </section>
      </el-form>
      <el-card v-if="validation" v-show="activeTab === 'design'" shadow="never" class="preflight-result">
        <template #header><h2>{{ t('jobs.preflightResult') }}</h2></template>
        <el-alert :type="validation.valid ? 'success' : 'error'" :title="t(validation.valid ? 'jobs.preflightValid' : 'jobs.preflightInvalid', { revision: validation.draftRevision })" :closable="false" show-icon />
        <el-alert v-if="validationEnvironmentMismatch" :title="t('jobs.binding.environmentMismatch')" type="warning" :closable="false" show-icon data-testid="preflight-environment-mismatch" />
        <dl v-if="validation.result.environment" class="binding-environment" data-testid="preflight-environment">
          <div><dt>{{ t('jobs.binding.environment') }}</dt><dd>{{ validation.result.environment.name }} ({{ validation.result.environment.code }})</dd></div>
          <div v-if="validation.result.environment.resolution"><dt>{{ t('jobs.binding.resolution') }}</dt><dd>{{ resolutionLabel(validation.result.environment.resolution) }}</dd></div>
        </dl>
        <div v-if="validation.result.binding" class="jobs-table-scroll" role="region" :aria-label="t('jobs.binding.preflight')" tabindex="0" data-testid="preflight-binding">
          <table class="binding-table">
            <thead><tr>
              <th scope="col">{{ t('jobs.binding.nodeId') }}</th>
              <th scope="col">{{ t('jobs.binding.modeColumn') }}</th>
              <th scope="col">{{ t('jobs.binding.refColumn') }}</th>
              <th scope="col">{{ t('jobs.binding.connectionId') }}</th>
              <th scope="col">{{ t('jobs.binding.configurationHash') }}</th>
              <th scope="col">{{ t('jobs.binding.tableIdentity') }}</th>
            </tr></thead>
            <tbody>
              <tr v-for="entry in bindingEntries(validation.result.binding)" :key="entry.nodeId">
                <td><code>{{ entry.nodeId }}</code></td>
                <td>{{ entry.mode }}</td>
                <td><code v-if="entry.mode === 'REF'">{{ entry.ref }}</code><span v-else>—</span></td>
                <td>{{ entry.connectionId }}</td>
                <td><code :title="entry.configurationHash">{{ shortHash(entry.configurationHash) }}</code></td>
                <td><code :title="entry.tableIdentity">{{ shortHash(entry.tableIdentity) }}</code></td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-if="validation.result.bindingHash" class="field-hint">{{ t('jobs.binding.hash') }}: <code>{{ shortHash(validation.result.bindingHash) }}</code></p>
        <details><summary>{{ t('jobs.workspace.technicalDetails') }}</summary><pre tabindex="0">{{ pretty(validation.result) }}</pre></details>
      </el-card>
      <details v-show="activeTab === 'definition'" id="job-panel-definition" class="definition-details" role="tabpanel" aria-labelledby="job-tab-definition" open>
        <summary>{{ t('jobs.definition') }}</summary>
        <pre tabindex="0">{{ pretty(supported ? draftBody?.definition : rawDefinition) }}</pre>
      </details>
      <template v-if="flow">
        <el-card v-for="kind in historyKinds" :id="`job-panel-${kind}`" v-show="activeTab === kind" :key="kind" shadow="never" role="tabpanel" :aria-labelledby="`job-tab-${kind}`" tabindex="0">
          <template #header>
            <div class="history-heading"><h2>{{ t(`jobs.${kind}`) }}</h2><el-button :disabled="history[kind].loading" @click="loadHistory(kind)">{{ t('common.refresh') }}</el-button></div>
          </template>
          <p v-if="kind === 'runs'" class="field-hint">{{ t('jobs.runHistoryHint') }}</p>
          <el-alert v-if="kind === 'runs' && hasUnknownRun" :title="t('jobs.unknownRun')" type="warning" :closable="false" show-icon />
          <el-alert v-else-if="kind === 'runs' && hasUnsafeRun" :title="t('jobs.unsafeRun')" type="warning" :closable="false" show-icon />
          <p v-if="kind === 'versions' && userStore.canOperate && runSubmissionBlocked" class="field-hint">{{ t('jobs.runBlocked') }}</p>
          <div v-if="kind === 'runs' && runtimeRun" class="current-run" aria-live="polite" :aria-busy="runtimeRefreshing">
            <h3>{{ t('jobs.currentRun') }}</h3>
            <p>{{ runtimeRun.id }}</p>
            <el-tag v-if="runtimeReconciled" :type="statusType(runtimeRun.status)">{{ statusLabel(runtimeRun.status) }}</el-tag>
            <span v-else>{{ t('jobs.awaitRunState') }}</span>
            <div class="runtime-actions">
              <el-button :disabled="runtimeRefreshing || !!busy" :loading="runtimeRefreshing" @click="refreshRuntimeRun">{{ t('jobs.refreshRun') }}</el-button>
              <el-button v-if="userStore.canOperate && cancellableRun(runtimeRun)" :disabled="runtimeActionLocked" :loading="cancelId === runtimeRun.id" @click="cancelRun(runtimeRun)">{{ t('jobs.requestCancel') }}</el-button>
            </div>
            <p v-if="runtimeError" role="alert" class="inline-error">{{ runtimeError }}</p>
          </div>
          <p v-if="history[kind].error" role="alert" class="inline-error">{{ history[kind].error }}</p>
          <div class="history-table-scroll" :aria-busy="history[kind].loading">
            <el-table v-table-scroll="t(kind === 'runs' ? 'jobs.workspace.runs' : 'jobs.workspace.versions')" :data="history[kind].records" row-key="id" :empty-text="history[kind].error ? t('common.loadingFailed') : t('common.noData')">
              <el-table-column v-if="kind === 'runs'" :label="t('common.status')" min-width="145"><template #default="{ row }"><el-tag :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag></template></el-table-column>
              <el-table-column prop="versionNo" :label="t('jobs.versionNo')" width="100" />
              <el-table-column v-if="kind === 'versions'" prop="draftRevision" :label="t('jobs.revision')" width="110" />
              <el-table-column :label="t(kind === 'runs' ? 'jobs.workspace.startTime' : 'jobs.createTime')" min-width="175"><template #default="{ row }">{{ formatTime(kind === 'runs' ? row.startTime || row.createTime : row.createTime) }}</template></el-table-column>
              <el-table-column v-if="kind === 'runs'" :label="t('jobs.workspace.duration')" width="110"><template #default="{ row }">{{ runDuration(row) }}</template></el-table-column>
              <el-table-column :label="t('jobs.recordId')" min-width="140"><template #default="{ row }"><code :title="row.id">{{ shortId(row.id) }}</code></template></el-table-column>
              <el-table-column :label="t('common.operation')" :width="userStore.canOperate ? 260 : 110">
                <template #default="{ row }">
                  <el-button link type="primary" :disabled="detailLoading[kind] || detailSelectionLocked" @click="loadDetail(kind, row.id)">{{ t('common.details') }}</el-button>
                  <el-button v-if="kind === 'versions' && userStore.canOperate" link type="primary" :disabled="!canStartRun" :loading="busy === 'run' && pendingOperation?.body.versionId === row.id" data-testid="run-version" @click="runVersion(row)">{{ t('jobs.runVersion') }}</el-button>
                  <el-button v-if="kind === 'runs' && userStore.canOperate && cancellableRun(row)" link type="warning" :disabled="runtimeActionLocked" :loading="cancelId === row.id" data-testid="cancel-run" @click="cancelRun(row)">{{ t('jobs.requestCancel') }}</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
          <div class="history-pagination"><el-pagination :current-page="history[kind].page" :page-size="20" :total="history[kind].total" layout="prev, pager, next" :pager-count="5" :disabled="history[kind].loading" @current-change="loadHistory(kind, $event)" /><span>{{ t('jobs.total', { total: history[kind].total }) }}</span></div>
          <section v-if="kind === 'versions'" class="release-panel" data-testid="release-panel" :aria-busy="releaseHistory.loading">
            <h3>{{ t('jobs.release.title') }}</h3>
            <p class="field-hint">{{ t('jobs.release.hint') }}</p>
            <p v-if="releaseHistory.loading" role="status" class="field-hint">{{ t('jobs.release.loading') }}</p>
            <p v-if="releaseHistory.error" role="alert" class="inline-error" data-testid="release-error">{{ releaseHistory.error }}</p>
            <p v-if="!releaseHistory.loading && !releaseHistory.error && !releaseHistory.records.length" class="field-hint" data-testid="release-empty">{{ t('jobs.release.empty') }}</p>
            <div v-if="releaseHistory.records.length" class="history-table-scroll">
              <el-table v-table-scroll="t('jobs.release.title')" :data="releaseHistory.records" row-key="id">
                <el-table-column prop="releaseNo" :label="t('jobs.release.releaseNo')" width="100" />
                <el-table-column :label="t('jobs.release.action')" width="110"><template #default="{ row }">{{ releaseActionLabel(row.action) }}</template></el-table-column>
                <el-table-column prop="versionNo" :label="t('jobs.versionNo')" width="100" />
                <el-table-column :label="t('jobs.release.source')" min-width="220"><template #default="{ row }"><span :title="releaseSourceText(row)">{{ releaseSourceText(row) }}</span></template></el-table-column>
                <el-table-column :label="t('jobs.createTime')" min-width="175"><template #default="{ row }">{{ formatTime(row.createTime) }}</template></el-table-column>
                <el-table-column :label="t('jobs.recordId')" min-width="140"><template #default="{ row }"><code :title="row.id">{{ shortId(row.id) }}</code></template></el-table-column>
                <el-table-column v-if="userStore.canOperate" :label="t('common.operation')" width="170">
                  <template #default="{ row }">
                    <el-button v-if="row.action === 'RELEASE'" link type="primary" :disabled="!!releaseBusy || releaseHistory.loading" :loading="rollbackReleaseId === row.id" data-testid="rollback-release" @click="rollbackRelease(row)">{{ t('jobs.release.rollback') }}</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </div>
            <div v-if="releaseHistory.total > 0" class="history-pagination"><el-pagination :current-page="releaseHistory.page" :page-size="20" :total="releaseHistory.total" layout="prev, pager, next" :pager-count="5" :disabled="releaseHistory.loading" @current-change="loadReleases" /><span>{{ t('jobs.total', { total: releaseHistory.total }) }}</span></div>
          </section>
          <p v-if="detailErrors[kind]" role="alert" class="inline-error">{{ detailErrors[kind] }}</p>
          <details v-if="details[kind]" open class="record-details">
            <summary>{{ t(kind === 'versions' ? 'jobs.versionSnapshot' : 'jobs.runDetails') }}</summary>
            <div v-if="kind === 'versions' && userStore.canOperate" class="release-version-actions">
              <el-button :disabled="!!releaseBusy || releaseHistory.loading" :loading="releaseBusy === 'release'" data-testid="release-version" @click="releaseVersion(details.versions)">{{ t('jobs.release.releaseVersion') }}</el-button>
            </div>
            <section v-if="kind === 'versions' && details.versions.snapshot?.definition" class="version-comparison">
              <h3>{{ t('jobs.lifecycle.diffTitle') }}</h3>
              <p>{{ t('jobs.lifecycle.diffHint', { version: details.versions.versionNo }) }}</p>
              <el-button v-if="userStore.canOperate" :disabled="editorLocked || !!fileBusy || !!pendingUpload || !!selectedFile" data-testid="restore-version" @click="restoreVersion(details.versions)">{{ t('jobs.lifecycle.restore') }}</el-button>
              <p v-if="!versionComparison.changes.length">{{ t('jobs.lifecycle.noChanges') }}</p>
              <el-table v-else v-table-scroll="t('jobs.lifecycle.diffTitle')" :data="versionComparison.changes">
                <el-table-column prop="path" :label="t('jobs.lifecycle.path')" min-width="220" />
                <el-table-column :label="t('jobs.lifecycle.before')" min-width="220"><template #default="{ row }"><code>{{ row.before }}</code></template></el-table-column>
                <el-table-column :label="t('jobs.lifecycle.after')" min-width="220"><template #default="{ row }"><code>{{ row.after }}</code></template></el-table-column>
              </el-table>
              <p v-if="versionComparison.truncated" role="status">{{ t('jobs.lifecycle.diffTruncated') }}</p>
            </section>
            <section v-if="kind === 'versions'" class="version-schema-diff" data-testid="schema-diff-panel" :aria-busy="schemaDiffPanel.loading">
              <h3>{{ t('jobs.lifecycle.schemaDiffTitle') }}</h3>
              <p class="field-hint">{{ t('jobs.lifecycle.schemaDiffHint') }}</p>
              <p v-if="schemaDiffPanel.loading" role="status" class="field-hint">{{ t('jobs.lifecycle.schemaDiffLoading') }}</p>
              <p v-if="schemaDiffPanel.error" role="alert" class="inline-error" data-testid="schema-diff-error">{{ schemaDiffPanel.error }}</p>
              <template v-if="schemaDiffPanel.result">
                <dl class="schema-diff-summary">
                  <div><dt>{{ t('jobs.lifecycle.schemaDiffPolicy') }}</dt><dd><code>{{ schemaDiffPanel.result.policyVersion }}</code></dd></div>
                  <div><dt>{{ t('jobs.lifecycle.schemaDiffVerdict') }}</dt><dd data-testid="schema-diff-verdict">{{ schemaVerdictLabel(schemaDiffPanel.result.verdict) }}</dd></div>
                  <div><dt>{{ t('jobs.lifecycle.schemaDiffChangeCount') }}</dt><dd data-testid="schema-diff-count">{{ schemaDiffChanges.length }}</dd></div>
                </dl>
                <p v-if="!schemaDiffPanel.result.base" class="field-hint" data-testid="schema-diff-no-baseline">{{ t('jobs.lifecycle.schemaDiffNoBaseline') }}</p>
                <p v-else-if="!schemaDiffChanges.length" class="field-hint" data-testid="schema-diff-empty">{{ t('jobs.lifecycle.schemaDiffNoChanges') }}</p>
                <el-table v-else v-table-scroll="t('jobs.lifecycle.schemaDiffTitle')" :data="schemaDiffChanges" data-testid="schema-diff-table">
                  <el-table-column prop="nodeId" :label="t('jobs.lifecycle.schemaDiffNode')" min-width="120" />
                  <el-table-column prop="nodeRole" :label="t('jobs.lifecycle.schemaDiffRole')" width="110" />
                  <el-table-column prop="code" :label="t('jobs.lifecycle.schemaDiffCode')" min-width="190" />
                  <el-table-column prop="path" :label="t('jobs.lifecycle.path')" min-width="100" />
                  <el-table-column :label="t('jobs.lifecycle.before')" min-width="200"><template #default="{ row }"><code>{{ row.before }}</code></template></el-table-column>
                  <el-table-column :label="t('jobs.lifecycle.after')" min-width="200"><template #default="{ row }"><code>{{ row.after }}</code></template></el-table-column>
                  <el-table-column :label="t('jobs.lifecycle.schemaDiffSeverity')" min-width="150"><template #default="{ row }">{{ schemaSeverityLabel(row.severity) }}</template></el-table-column>
                </el-table>
                <p v-if="schemaDiffPanel.result.truncated" role="status" data-testid="schema-diff-truncated">{{ t('jobs.lifecycle.schemaDiffTruncated') }}</p>
                <el-alert v-if="schemaDiffPanel.result.verdict === 'INCOMPATIBLE'" :title="t('jobs.lifecycle.schemaDiffPublishBlocked')" type="warning" :closable="false" show-icon data-testid="schema-diff-incompatible" />
                <el-switch v-if="userStore.canOperate && schemaDiffPanel.result.verdict === 'INCOMPATIBLE'" :model-value="schemaDiffAcknowledge" :active-text="t('jobs.lifecycle.schemaDiffAcknowledge')" :disabled="editorLocked" data-testid="schema-diff-acknowledge" @update:model-value="value => { schemaDiffAcknowledge = value === true }" />
              </template>
            </section>
            <section v-if="kind === 'versions'" class="version-binding">
              <h3>{{ t('jobs.binding.version') }}</h3>
              <dl class="binding-environment">
                <div v-if="details.versions.environmentCode"><dt>{{ t('jobs.binding.environment') }}</dt><dd><code>{{ details.versions.environmentCode }}</code></dd></div>
                <div v-if="details.versions.bindingsHash"><dt>{{ t('jobs.binding.hash') }}</dt><dd><code :title="details.versions.bindingsHash">{{ shortHash(details.versions.bindingsHash) }}</code></dd></div>
              </dl>
              <div v-if="details.versions.binding" class="jobs-table-scroll" role="region" :aria-label="t('jobs.binding.version')" tabindex="0" data-testid="version-binding">
                <table class="binding-table">
                  <thead><tr>
                    <th scope="col">{{ t('jobs.binding.nodeId') }}</th>
                    <th scope="col">{{ t('jobs.binding.modeColumn') }}</th>
                    <th scope="col">{{ t('jobs.binding.refColumn') }}</th>
                    <th scope="col">{{ t('jobs.binding.connectionId') }}</th>
                    <th scope="col">{{ t('jobs.binding.configurationHash') }}</th>
                    <th scope="col">{{ t('jobs.binding.tableIdentity') }}</th>
                  </tr></thead>
                  <tbody>
                    <tr v-for="entry in bindingEntries(details.versions.binding)" :key="entry.nodeId">
                      <td><code>{{ entry.nodeId }}</code></td>
                      <td>{{ entry.mode }}</td>
                      <td><code v-if="entry.mode === 'REF'">{{ entry.ref }}</code><span v-else>—</span></td>
                      <td>{{ entry.connectionId }}</td>
                      <td><code :title="entry.configurationHash">{{ shortHash(entry.configurationHash) }}</code></td>
                      <td><code :title="entry.tableIdentity">{{ shortHash(entry.tableIdentity) }}</code></td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p v-else class="field-hint" data-testid="version-binding-historical">{{ t('jobs.binding.historical') }}</p>
              <el-button v-if="userStore.canOperate" :disabled="editorLocked || versionRevalidation.loading" :loading="versionRevalidation.loading" data-testid="revalidate-version" @click="revalidateVersion(details.versions)">{{ t('jobs.binding.revalidate') }}</el-button>
              <p v-if="versionRevalidation.error" class="inline-error" role="alert" data-testid="revalidate-version-error">{{ versionRevalidation.error }}</p>
              <template v-if="versionRevalidation.result && versionRevalidation.versionId === details.versions.id">
                <el-alert v-if="versionRevalidation.result.matchesStoredBinding === false" :title="t('jobs.binding.drift')" type="warning" :closable="false" show-icon data-testid="binding-drift" />
                <el-alert v-else :title="t('jobs.binding.matchesStored')" type="success" :closable="false" show-icon data-testid="binding-matches" />
                <dl v-if="versionRevalidation.result.environment" class="binding-environment" data-testid="revalidated-environment">
                  <div><dt>{{ t('jobs.binding.environment') }}</dt><dd>{{ versionRevalidation.result.environment.name }} ({{ versionRevalidation.result.environment.code }})</dd></div>
                </dl>
                <h4>{{ t('jobs.binding.current') }}</h4>
                <div class="jobs-table-scroll" role="region" :aria-label="t('jobs.binding.current')" tabindex="0" data-testid="revalidated-binding">
                  <table class="binding-table">
                    <thead><tr>
                      <th scope="col">{{ t('jobs.binding.nodeId') }}</th>
                      <th scope="col">{{ t('jobs.binding.modeColumn') }}</th>
                      <th scope="col">{{ t('jobs.binding.refColumn') }}</th>
                      <th scope="col">{{ t('jobs.binding.connectionId') }}</th>
                      <th scope="col">{{ t('jobs.binding.configurationHash') }}</th>
                      <th scope="col">{{ t('jobs.binding.tableIdentity') }}</th>
                    </tr></thead>
                    <tbody>
                      <tr v-for="entry in bindingEntries(versionRevalidation.result.binding)" :key="entry.nodeId">
                        <td><code>{{ entry.nodeId }}</code></td>
                        <td>{{ entry.mode }}</td>
                        <td><code v-if="entry.mode === 'REF'">{{ entry.ref }}</code><span v-else>—</span></td>
                        <td>{{ entry.connectionId }}</td>
                        <td><code :title="entry.configurationHash">{{ shortHash(entry.configurationHash) }}</code></td>
                        <td><code :title="entry.tableIdentity">{{ shortHash(entry.tableIdentity) }}</code></td>
                      </tr>
                    </tbody>
                  </table>
                </div>
                <h4>{{ t('jobs.binding.stored') }}</h4>
                <p v-if="!versionRevalidation.result.storedBinding" class="field-hint" data-testid="stored-binding-missing">{{ t('jobs.binding.historical') }}</p>
                <div v-else class="jobs-table-scroll" role="region" :aria-label="t('jobs.binding.stored')" tabindex="0" data-testid="stored-binding">
                  <table class="binding-table">
                    <thead><tr>
                      <th scope="col">{{ t('jobs.binding.nodeId') }}</th>
                      <th scope="col">{{ t('jobs.binding.modeColumn') }}</th>
                      <th scope="col">{{ t('jobs.binding.refColumn') }}</th>
                      <th scope="col">{{ t('jobs.binding.connectionId') }}</th>
                      <th scope="col">{{ t('jobs.binding.configurationHash') }}</th>
                      <th scope="col">{{ t('jobs.binding.tableIdentity') }}</th>
                    </tr></thead>
                    <tbody>
                      <tr v-for="entry in bindingEntries(versionRevalidation.result.storedBinding)" :key="entry.nodeId">
                        <td><code>{{ entry.nodeId }}</code></td>
                        <td>{{ entry.mode }}</td>
                        <td><code v-if="entry.mode === 'REF'">{{ entry.ref }}</code><span v-else>—</span></td>
                        <td>{{ entry.connectionId }}</td>
                        <td><code :title="entry.configurationHash">{{ shortHash(entry.configurationHash) }}</code></td>
                        <td><code :title="entry.tableIdentity">{{ shortHash(entry.tableIdentity) }}</code></td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </template>
            </section>
            <el-alert v-if="kind === 'runs' && uncertainRunStatuses.has(details.runs.status)" :title="t(details.runs.status === 'UNKNOWN' ? 'jobs.unknownRun' : 'jobs.unsafeRun')" type="warning" :closable="false" />
            <dl v-if="kind === 'runs'" class="run-summary" data-testid="run-summary">
              <div><dt>{{ t('common.status') }}</dt><dd><el-tag :type="statusType(details.runs.status)">{{ statusLabel(details.runs.status) }}</el-tag></dd></div>
              <div><dt>{{ t('jobs.versionNo') }}</dt><dd>{{ details.runs.versionNo }}</dd></div>
              <div><dt>{{ t('jobs.workspace.startTime') }}</dt><dd>{{ formatTime(details.runs.startTime) }}</dd></div>
              <div><dt>{{ t('jobs.workspace.endTime') }}</dt><dd>{{ formatTime(details.runs.endTime) }}</dd></div>
              <div><dt>{{ t('jobs.workspace.duration') }}</dt><dd>{{ runDuration(details.runs) }}</dd></div>
              <template v-if="details.runs.resultSummary">
                <div><dt>{{ t(details.runs.sinkReceipts !== undefined ? 'dfFacts.sinkTotal' : 'jobs.workspace.readRows') }}</dt><dd>{{ details.runs.resultSummary.readRows ?? '—' }}</dd></div>
                <div><dt>{{ t('jobs.workspace.batchedRows') }}</dt><dd>{{ details.runs.resultSummary.batchedRows ?? '—' }}</dd></div>
                <div><dt>{{ t('jobs.workspace.targetState') }}</dt><dd>{{ details.runs.resultSummary.targetState ?? '—' }}</dd></div>
                <div><dt>{{ t('jobs.workspace.resultCode') }}</dt><dd>{{ details.runs.resultSummary.code ?? '—' }}</dd></div>
              </template>
            </dl>
            <p v-if="kind === 'runs' && details.runs.checkpointPending === true" role="alert" data-testid="pending-checkpoint">
              {{ t('dfTableCreation.pendingCheckpoint') }}
            </p>
            <section v-if="kind === 'runs' && Array.isArray(details.runs.tablePreparation) && details.runs.tablePreparation.length"
              data-testid="table-preparation" class="table-preparation">
              <h3>{{ t('dfTableCreation.receiptTitle') }}</h3>
              <p>{{ t('dfTableCreation.receiptHint') }}</p>
              <ul>
                <li v-for="item in details.runs.tablePreparation" :key="item.nodeId">
                  <code>{{ item.nodeId }}</code>
                  <span v-if="item.status === 'CREATED'">{{ t('dfTableCreation.verifiedCreated') }}</span>
                  <span v-else-if="item.status === 'EXISTING'">{{ t('dfTableCreation.verifiedExisting') }}</span>
                  <strong v-else-if="item.status === 'WATERMARK_BLOCKED'" role="alert">{{ t('dfTableCreation.watermarkBlocked') }}</strong>
                  <strong v-else role="alert">{{ t('dfTableCreation.ETL_TABLE_CREATION_UNCERTAIN') }}</strong>
                </li>
              </ul>
            </section>
            <RunNodeDiagnostics v-if="kind === 'runs'" :diagnostics="details.runs.nodeDiagnostics" />
            <RunCheckpointPanel v-if="kind === 'runs'" :run="details.runs" :active="activeTab === 'runs'" />
            <RunEvidencePanel v-if="kind === 'runs'" :run="details.runs" :active="activeTab === 'runs'" />
            <RunLineage v-if="kind === 'runs'" :run="details.runs" />
            <section v-if="kind === 'runs' && resolvedRunParameters" class="run-parameters" data-testid="run-parameters">
              <h3>{{ t('jobs.runParameters.resolved') }}</h3>
              <div class="jobs-table-scroll" role="region" :aria-label="t('jobs.runParameters.resolved')" tabindex="0">
                <table class="run-parameter-table">
                  <thead><tr><th scope="col">{{ t('jobs.runParameters.name') }}</th><th scope="col">{{ t('jobs.runParameters.value') }}</th></tr></thead>
                  <tbody>
                    <tr v-for="entry in resolvedRunParameters" :key="entry.name">
                      <th scope="row">{{ entry.name }}</th>
                      <td><code>{{ entry.display }}</code></td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p v-if="details.runs.parametersHash" class="field-hint">
                {{ t('jobs.runParameters.hash') }}: <code>{{ details.runs.parametersHash.slice(0, 12) }}</code>
              </p>
            </section>
            <section v-if="kind === 'runs' && details.runs.steps?.length" class="run-steps">
              <h3>{{ t('jobs.workspace.steps') }}</h3>
              <div class="history-table-scroll">
                <el-table v-table-scroll="t('jobs.workspace.steps')" :data="details.runs.steps" row-key="id">
                  <el-table-column prop="nodeId" :label="t('jobs.workspace.node')" min-width="150" />
                  <el-table-column prop="nodeKind" :label="t('jobs.workspace.nodeType')" min-width="160" />
                  <el-table-column :label="t('common.status')" min-width="145"><template #default="{ row }"><el-tag :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag></template></el-table-column>
                  <el-table-column :label="t('jobs.updateTime')" min-width="175"><template #default="{ row }">{{ formatTime(row.updateTime) }}</template></el-table-column>
                </el-table>
              </div>
            </section>
            <section v-if="kind === 'runs' && userStore.canOperate && details.runs.status === 'SUCCEEDED'" class="artifact-panel" :aria-busy="artifactLoading || !!artifactDownloadId">
              <h3>{{ t('jobs.fileOutput.artifacts') }}</h3>
              <el-button :disabled="artifactLoading || !!artifactDownloadId" :loading="artifactLoading" data-testid="load-run-artifacts" @click="loadRunArtifacts(details.runs)">{{ t('jobs.fileOutput.loadArtifacts') }}</el-button>
              <p v-if="artifactLoading" role="status" class="field-hint">{{ t('jobs.fileOutput.loading') }}</p>
              <p v-if="artifactError" role="alert" class="inline-error">{{ artifactError }}</p>
              <p v-if="artifactSelectionCurrent && !artifactLoading && !artifactError && !artifactRecords.length" class="field-hint">{{ t('jobs.fileOutput.empty') }}</p>
              <ul v-if="artifactSelectionCurrent && artifactRecords.length" class="artifact-list">
                <li v-for="artifact in artifactRecords" :key="artifact.artifactId">
                  <code>{{ artifact.artifactId }}</code>
                  <span>{{ t('jobs.fileOutput.size', { size: artifact.sizeBytes, rows: artifact.rowCount }) }}</span>
                  <el-button :disabled="!!artifactDownloadId" :loading="artifactDownloadId === artifact.artifactId" :data-testid="`download-artifact-${artifact.artifactId}`" @click="downloadArtifact(details.runs, artifact)">{{ t('jobs.fileOutput.download', { format: artifact.format }) }}</el-button>
                </li>
              </ul>
            </section>
            <RunRejectArtifact v-if="kind === 'runs' && userStore.canOperate" :run="details.runs" :flow-id="flow.id" :active="activeTab === 'runs'" />
            <details class="technical-details"><summary>{{ t('jobs.workspace.technicalDetails') }}</summary><pre tabindex="0">{{ pretty(kind === 'runs' ? runDetailsForDisplay(details[kind]) : details[kind]) }}</pre></details>
          </details>
        </el-card>
      </template>
    </template>

    <el-dialog class="workbench-form-dialog" v-model="runParameterDialog.open" :title="t('jobs.runParameters.title')" width="min(560px, 92vw)"
      data-testid="run-parameter-dialog" append-to-body destroy-on-close>
      <p class="field-hint">{{ t('jobs.runParameters.hint') }}</p>
      <p v-if="!runParameterDialog.schema.length" class="field-hint">{{ t('jobs.runParameters.empty') }}</p>
      <div v-else class="run-parameter-form">
        <div v-for="parameter in runParameterDialog.schema" :key="parameter.name" class="run-parameter-field">
          <label :for="`run-parameter-${parameter.name}`">
            {{ parameter.name }}
            <span class="field-hint">{{ t(`jobs.runParameters.types.${parameter.type}`) }}</span>
            <span v-if="parameter.required === true" class="field-hint">*</span>
            <span v-else class="field-hint">{{ t('jobs.runParameters.optional') }}</span>
          </label>
          <select v-if="parameter.type === 'BOOLEAN'" :id="`run-parameter-${parameter.name}`"
            :value="runParameterValue(parameter)" @change="setRunParameterValue(parameter, $event.target.value)">
            <option value="">{{ runBooleanPlaceholder(parameter) }}</option>
            <option value="true">true</option>
            <option value="false">false</option>
          </select>
          <input v-else :id="`run-parameter-${parameter.name}`" type="text" autocomplete="off"
            :value="runParameterValue(parameter)" @input="setRunParameterValue(parameter, $event.target.value)" />
          <p v-if="runParameterError(parameter.name)" role="alert" class="inline-error">
            {{ t(`jobs.runParameters.error.${runParameterError(parameter.name)}`) }}
          </p>
        </div>
      </div>
      <template #footer>
        <el-button native-type="button" @click="closeRunParameterDialog">{{ t('common.cancel') }}</el-button>
        <el-button native-type="button" type="primary" data-testid="submit-run-parameters"
          :disabled="!runParameterValidation.ok" @click="submitRunParameters">{{ t('jobs.runParameters.submit') }}</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="assetCatalogVisible" :title="t('assets.importToFlow')" size="min(100%, 540px)">
      <div data-testid="flow-asset-catalog-drawer">
        <p v-if="assetCatalogLoading" role="status">{{ t('dfDesign.catalogLoading') }}</p>
        <div v-else-if="catalogError">
          <p role="alert" class="inline-error">{{ t(catalogError) }}</p>
          <el-button data-testid="retry-asset-catalog" @click="openAssetCatalog">{{ t('dfDesign.retry') }}</el-button>
        </div>
        <p v-else-if="!assetCatalogItems.length" role="status">{{ t('dfDesign.catalogEmpty') }}</p>
        <p v-else class="field-hint">{{ assetTarget ? t('dfDesign.bindHint', { version: assetTarget }) : t('dfDesign.draftHint') }}</p>
        <p v-if="bindingId" role="status">{{ t('dfDesign.binding') }}</p>
        <p v-if="failedAssetId && notice" role="alert" class="inline-error">{{ notice }}</p>
        <el-table v-if="assetCatalogItems.length" v-table-scroll="t('assets.title')" :data="assetCatalogItems" size="small" stripe>
          <el-table-column prop="name" :label="t('assets.name')" min-width="150" />
          <el-table-column prop="kind" :label="t('assets.kind')" width="110" />
          <el-table-column prop="currentVersionNo" :label="t('secrets.version')" width="75" />
          <el-table-column :label="t('common.actions')" width="110" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" data-testid="bind-asset-btn" :aria-disabled="editorLocked"
                :aria-label="`${assetAction(row)}: ${row.name} (v${row.currentVersionNo})`" @click="applyAssetToFlow(row)">
                {{ assetAction(row) }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-drawer>
  </section>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { registerAiPage } from '@/components/ai/aiBridge'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessageBox } from 'element-plus'
import { useUserStore } from '@/stores/user'
import * as etlApi from '@/api/etl'
import { getFlow, createFlow, saveFlowDraft, validateFlow, validateDraftDefinition, validateFlowVersion, publishFlow, createFlowRelease, getFlowReleases, rollbackFlowRelease, getFlowVersions, getFlowVersion, getFlowRuns, getEtlRun, getEtlRunArtifacts, downloadEtlArtifact, startFlowRun, cancelEtlRun, uploadEtlFile, getEtlFileUpload, getEtlFile, restoreFlowVersion, getEtlEnvironment, resolveEtlDataSource, diffFlowSchema } from '@/api/etl'
import { getSourceList, getSourceSchemas, getSourceTables, getSourceColumns } from '@/api/datasource'
import FileDagEditor from './FileDagEditor.vue'
import VisualFlowCanvas from './VisualFlowCanvas.vue'
import FlowNodeDialog from './FlowNodeDialog.vue'
import TargetTableCreation from './TargetTableCreation.vue'
import { setTableCreation, tableCreationError } from './tableCreation'
import { useTargetTable } from './useTargetTable'
import RunNodeDiagnostics from './RunNodeDiagnostics.vue'
import RunCheckpointPanel from './RunCheckpointPanel.vue'
import RunEvidencePanel from './RunEvidencePanel.vue'
import RunLineage from './RunLineage.vue'
import RunRejectArtifact from './RunRejectArtifact.vue'
import NodeSamplePreview from './NodeSamplePreview.vue'
import { runDetailsForDisplay } from './runNodeDiagnostics'
import { compareFlowDefinitions } from './flowLifecycle'
import { buildFlowStart, buildFlowTemplate, listFlowTemplates } from './flowTemplates'
import { useFlowAssetBinding } from './useFlowAssetBinding'
import { etlNumericValue, parseEtlJson, stringifyEtlJson } from '@/utils/etlJson'
import { canEditDefinition, createFileDagDefinition, createWorkflowDagDefinition, cloneJson, draftPayload, emptyDraft, readDraft, importWorkbenchQuery, immutableBody, idempotencyKey, errorStatus, uncertainFailure, errorText, sourceFormats, httpSourceFormats, fileOutputFormat, fieldTypeDefaults, fieldTypes, fieldConstraintKeys, jdbcChainFields, availableChainStepKinds, chainFieldsAfter, stringActions, textActions, dateActions, dateFieldUnits, validTextConfig, validDateConfig, numberActions, numberRoundingModes, binaryNumberAction, validNumberConfig, validFileDagConfig, validPredicate, filterOperators, emptyChainStep, httpRetryPolicyId, validHttpRetry, validQualityPolicy, rejectTopologyAllowed, statefulChainStepKinds, sortDirections, sortNullOrders, aggregateFunctions, validSortConfig, validDedupConfig, validGroupByConfig, validateRunParameters, unboundAiRef, validDataSourceRefText } from './flowDefinition'

const { t, te, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const workspaceTabs = ['design', 'settings', 'versions', 'runs', 'definition']
const historyKinds = ['versions', 'runs']
function routeTab(editable = true) {
  const creating = route.name === 'FlowCreate'
  const requested = route.query?.tab
  const tab = workspaceTabs.includes(requested) && !(creating && historyKinds.includes(requested))
    ? requested : creating && historyKinds.includes(requested) ? 'settings' : 'design'
  return !editable && ['design', 'settings'].includes(tab) ? 'definition' : tab
}
const actionsOpen = ref(false)
const activeTab = ref(routeTab())
const flowTemplates = computed(() => listFlowTemplates(t))
const availableSecrets = ref([])
const tabList = ref(null)
const selectedStage = ref('source')
const linearDialogOpen = ref(false)

async function selectTab(tab) {
  if (!workspaceTabs.includes(tab) || (!flow.value && historyKinds.includes(tab))
    || (!supported.value && ['design', 'settings'].includes(tab))) return
  activeTab.value = tab
  const query = { ...route.query, tab }
  if (tab !== 'runs') delete query.run
  try { await router.replace({ query }) } catch { /* Keep the mounted editor available if navigation fails. */ }
}
async function focusActiveTab() {
  // Wait for the dialog's post-render release of inert and its original focus.
  await nextTick()
  tabList.value?.querySelector('[role="tab"][aria-selected="true"]')?.focus({ preventScroll: true })
}
async function navigateTab(event) {
  const directions = { ArrowRight: 1, ArrowLeft: -1, Home: 0, End: 0 }
  if (!(event.key in directions) || event.target?.getAttribute('role') !== 'tab') return
  event.preventDefault()
  const buttons = Array.from(tabList.value.querySelectorAll('[role="tab"]:not(:disabled)'))
  const index = buttons.indexOf(event.target)
  const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1
    : (index + directions[event.key] + buttons.length) % buttons.length
  const tab = buttons[next]?.getAttribute('data-testid')?.replace('job-tab-', '')
  if (!tab) return
  void selectTab(tab)
  await nextTick()
  buttons[next].focus()
}
const stagePanelId = stage => `node-panel-${encodeURIComponent(stage)}`
function previewNodeIdForStage(stage) {
  if (stage.startsWith('chain:')) return chainStepForStage(stage)?.id || ''
  if (stage === 'source') {
    const saved = flow.value?.definition?.nodes?.find(node => ['JDBC_SOURCE', 'FILE_SOURCE', 'HTTP_SOURCE'].includes(node.kind))
    return saved?.id || 'source'
  }
  if (stage === 'mapping') {
    const saved = flow.value?.definition?.nodes?.find(node => node.kind === 'MAP')
    return saved?.id || 'mapping'
  }
  return ''
}
function previewRejectBlockedForStage(stage) {
  if (!stage.startsWith('chain:')) return false
  const idx = chainStepIndex(stage)
  if (idx < 0) return false
  return form.chain.steps.slice(0, idx + 1).some(step => step.kind === 'ASSERT' && step.config?.quality?.action === 'REJECT')
}
function stageSummary(stage) {
  if (stage.startsWith('chain:')) return chainStepForStage(stage)?.id || ''
  if (stage === 'mapping') return t('jobs.workspace.mappingCount', { count: form.mappings.length })
  if (stage === 'source' && isExplicitSource.value) return explicitSource.value.format
  if (stage === 'sink' && isFileSink.value) return form.fileSink.format
  return form[stage]?.table || t('jobs.workspace.unconfigured')
}
function formatTime(value) {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString(locale.value, { hour12: false })
}
function shortId(value) { return typeof value === 'string' ? `${value.slice(0, 8)}…` : '—' }
function runDuration(run) {
  // List and detail use the same clock; worker time excludes startup and finalization.
  const elapsed = run.startTime && run.endTime ? new Date(run.endTime) - new Date(run.startTime) : run.resultSummary?.elapsedMillis
  return Number.isFinite(elapsed) && elapsed >= 0 ? t('jobs.workspace.durationValue', { seconds: (elapsed / 1000).toFixed(1) }) : '—'
}
function loadLinkedRun() {
  if (!loaded.value || !flow.value || activeTab.value !== 'runs' || !route.query?.run) return
  const id = route.query.run
  // A changed URL invalidates the previous selection even while runtime actions hold the lock.
  detailRequest.runs++
  clearArtifactState()
  details.runs = null
  detailLoading.runs = false
  detailErrors.runs = ''
  if (typeof id !== 'string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) {
    detailErrors.runs = t('jobs.invalidResponse')
    return
  }
  return loadDetail('runs', id)
}
const stages = ['source', 'mapping', 'sink']
const chainKindKeys = { MAP: 'map', FILTER: 'filter', TYPE_CAST: 'typeCast', NULL_POLICY: 'nullPolicy', STRING: 'string', NUMBER: 'number', TEXT: 'text', DATE: 'date', ASSERT: 'assert', SORT: 'sort', DEDUP: 'dedup', GROUP_BY: 'groupBy' }
const allowedChainStepKinds = computed(() => availableChainStepKinds(form.sourceKind, form.sinkKind))
const hasRestrictedTransform = computed(() => form.chain.steps.some(step => ['STRING', 'NUMBER', 'TEXT', 'DATE', 'ASSERT'].includes(step.kind)))
const hasRejectPolicy = computed(() => form.chain.enabled && form.chain.steps.some(step => step.kind === 'ASSERT' && step.config?.quality?.action === 'REJECT'))
const stageKinds = computed(() => {
  const result = { source: form.sourceKind, mapping: 'MAP', sink: chainEnabled.value ? form.sinkKind : 'JDBC_SINK' }
  for (const step of form.chain.steps) result[`chain:${step.id}`] = step.kind
  return result
})
const fileFormats = sourceFormats
const httpFormats = httpSourceFormats
const maxFileBytes = 64 * 1024 * 1024
const minFileOutputBytes = 8 * 1024 * 1024
const fileFieldTypes = fieldTypes
const fieldConstraintMax = (field, key) => key === 'precision' ? 1000 : key === 'scale' ? field.precision : key === 'maxLength' ? 1048576 : 9
const fileFieldLabel = (key, index) => t('jobs.file.fieldLabel', { number: index + 1, label: t(`jobs.file.schema.${key}`) })
const budgetKeys = ['batchSize', 'maxRows', 'timeoutSeconds', 'maxValueBytes']
const form = reactive(emptyDraft())
const flow = shallowRef(null)
const rawDefinition = shallowRef(null)
const supported = ref(true)
const loaded = ref(false)
const loading = ref(false)
const loadError = ref('')
const busy = ref('')
const operationError = ref('')
const noticeMessage = shallowRef(null)
const notice = computed(() => noticeMessage.value ? t(noticeMessage.value.key, noticeMessage.value.params) : '')
const conflict = ref(false)
const saveUnknown = ref(false)
const validation = shallowRef(null)
const pendingOperation = shallowRef(null)
// Upload bytes/keys and server metadata are ephemeral, never part of the DSL or flow-operation state.
const selectedFile = shallowRef(null)
const fileTargetId = ref('')
const dagUploadNodeId = ref('')
const pendingUpload = shallowRef(null)
const fileAsset = shallowRef(null)
const fileBusy = ref('')
const fileMetadataLoading = ref(false)
const fileError = ref('')
const fileNoticeKey = ref('')
const fileNotice = computed(() => fileNoticeKey.value ? t(fileNoticeKey.value) : '')
let fileGeneration = 0
let fileController = null
let fileMetadataController = null
let fileMetadataRequest = 0
const baseline = ref('')
const sources = ref([])
const sourcesTotal = ref(0)
const sourcesLoading = ref(false)
const sourcesError = ref('')
// Deployment identity and REF resolution are display/editor state, never part of the draft DSL.
const environment = shallowRef(null)
const environmentError = ref('')
let environmentRequest = 0
const resolvedDataSources = reactive({ source: null, sink: null })
const resolveLoading = reactive({ source: false, sink: false })
const resolveErrors = reactive({ source: '', sink: '' })
const resolveRequest = { source: 0, sink: 0 }
const versionRevalidation = reactive({ versionId: '', loading: false, error: '', result: null })
let versionRevalidationRequest = 0
// EXP-14A read-only schema diff of the current draft against the latest published version.
const newSchemaDiff = () => ({ revision: 0, loading: false, error: '', result: null })
const schemaDiffPanel = reactive(newSchemaDiff())
const schemaDiffAcknowledge = ref(false)
let schemaDiffRequest = 0
const newMetadata = () => ({ schemas: [], tables: [], columns: [], loading: false, error: '' })
const metadata = reactive({ source: newMetadata(), sink: newMetadata() })
const newHistory = () => ({ page: 1, total: 0, records: [], loading: false, error: '' })
const history = reactive({ versions: newHistory(), runs: newHistory() })
const newReleaseHistory = () => ({ page: 1, total: 0, records: [], loading: false, error: '', currentReleaseId: null })
const releaseHistory = reactive(newReleaseHistory())
const releaseBusy = ref('')
const rollbackReleaseId = ref('')
const details = reactive({ versions: null, runs: null })
const detailLoading = reactive({ versions: false, runs: false })
const detailErrors = reactive({ versions: '', runs: '' })
const runtimeRun = shallowRef(null)
const runParameterDialog = reactive({ open: false, version: null, schema: [], inputs: {}, explicit: {} })
const parameterSchemas = new Map()
const runProbePending = ref(false)
const runtimeReconciled = ref(false)
const runtimeRefreshing = ref(false)
const runtimeError = ref('')
const artifactRecords = ref([])
const artifactExecutionKey = ref('')
const artifactSelectionCurrent = computed(() => !!artifactExecutionKey.value && artifactExecutionKey.value === artifactRunKey(details.runs))
const artifactLoading = ref(false)
const artifactError = ref('')
const artifactDownloadId = ref('')
let artifactRequest = 0
let artifactDownloadRequest = 0
let artifactController = null
let artifactDownloadController = null
const artifactObjectUrls = new Set()
const cancelId = ref('')
const terminalRunStatuses = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED'])
const uncertainRunStatuses = new Set(['UNKNOWN', 'COMMITTING', 'COMMIT_OUTCOME_UNKNOWN', 'PARTIALLY_COMMITTED'])
const cancellableRun = run => {
  if (typeof run?.id !== 'string') return false
  const current = runtimeRun.value?.id === run.id ? (runtimeReconciled.value ? runtimeRun.value : null) : run
  return ['QUEUED', 'STARTING', 'RUNNING'].includes(current?.status)
}
let runtimeReadRequest = 0
let epoch = 0
let disposed = false
let hydrating = false
let editRevision = 0
let sourceRequest = 0
const metadataRequest = { source: 0, sink: 0 }
const historyRequest = { versions: 0, runs: 0 }
const detailRequest = { versions: 0, runs: 0 }
let releaseRequest = 0

const draftBody = computed(() => {
  try { return draftPayload(form) }
  catch { return null }
})
// A saved, structurally editable chain can still have unresolved field bindings.
// Keep tracking its edits while payload validation fails instead of comparing null to null.
const fingerprint = computed(() => stringifyEtlJson(draftBody.value ?? { form }))
const dirty = computed(() => loaded.value && supported.value && (fingerprint.value !== baseline.value
  || form.chain.steps.some(step => predicateJsonDrafts[step.id]?.error)))
const versionComparison = computed(() => {
  const result = compareFlowDefinitions(details.versions?.snapshot?.definition,
    supported.value ? draftBody.value?.definition : rawDefinition.value)
  return { ...result, changes: result.changes.map(change => ({ ...change,
    before: redactUrlText(change.before), after: redactUrlText(change.after) })) }
})
// The endpoint caps the list, so the rendered row count is the number of reported changes.
const schemaDiffChanges = computed(() => Array.isArray(schemaDiffPanel.result?.changes) ? schemaDiffPanel.result.changes : [])
const schemaDiffIncompatible = computed(() => schemaDiffPanel.result?.verdict === 'INCOMPATIBLE')
const editorLocked = computed(() => !userStore.canOperate || !loaded.value || !supported.value || loading.value || !!busy.value || !!pendingOperation.value || conflict.value || saveUnknown.value || !!bindingId.value)
const { assetCatalogVisible, assetCatalogLoading, assetCatalogItems, catalogError, bindingId, failedAssetId,
  assetTarget, openAssetCatalog, applyAssetToFlow, resetAssetCatalog } = useFlowAssetBinding({ flow, form, editorLocked, currentScope, noticeMessage })
const assetAction = row => failedAssetId.value === row.assetId ? t('dfDesign.retry')
  : assetTarget.value ? t('dfDesign.bind') : t('dfDesign.addDraft')
const isFileSource = computed(() => form.sourceKind === 'FILE_SOURCE')
const isHttpSource = computed(() => form.sourceKind === 'HTTP_SOURCE')
const isQuerySource = computed(() => form.sourceKind === 'JDBC_SOURCE' && form.source?.sourceMode === 'QUERY')
const httpRetryEnabled = computed(() => 'retry' in form.httpSource)
const chainEnabled = computed(() => form.chain.enabled)
const isFileSink = computed(() => chainEnabled.value && form.sinkKind === 'FILE_SINK')
// REF mode uses the deployment-resolved id for metadata reads; the draft still carries only the name.
function bindingConnectionId(side) {
  if (form[side]?.bindingMode === 'REF') return resolvedDataSources[side]?.id ?? null
  return form[side]?.dataSourceId ?? null
}
const bindingEntries = binding => Array.isArray(binding?.entries) ? binding.entries : []
const shortHash = value => typeof value === 'string' ? value.slice(0, 12) : '—'
function resolutionLabel(value) { return value === 'DATA_SOURCE_NAME' ? t('jobs.resolveByName') : value }
const environmentLabel = computed(() => environment.value
  ? `${environment.value.name} (${environment.value.code})` : t('jobs.environment.unknown'))
const validationEnvironmentMismatch = computed(() => {
  const code = validation.value?.result?.environment?.code
  return typeof code === 'string' && !!code && !!environment.value?.code && code !== environment.value.code
})
const fileSinkError = computed(() => {
  if (!isFileSink.value) return ''
  const sink = form.fileSink
  return !fileOutputFormat(sink?.format) || !Number.isSafeInteger(sink.maxRows) || sink.maxRows < 1 || sink.maxRows > 100000
    || !Number.isSafeInteger(sink.timeoutSeconds) || sink.timeoutSeconds < 1 || sink.timeoutSeconds > 600
    || !Number.isSafeInteger(sink.maxValueBytes) || sink.maxValueBytes < 1024 || sink.maxValueBytes > 1048576
    || !Number.isSafeInteger(sink.maxBytes) || sink.maxBytes < minFileOutputBytes || sink.maxBytes > maxFileBytes
    ? t('jobs.fileOutput.invalid') : ''
})
const dagEnabled = computed(() => form.dag.enabled)
watch([dagEnabled, loaded, () => userStore.isAdmin, () => userStore.sessionRevision, () => route.name, () => route.params.id],
  async ([enabled, ready, admin], _previous, onCleanup) => {
    availableSecrets.value = []
    if (!enabled || !ready || !admin || !sessionReady()) return
    const current = currentScope()
    let stale = false
    onCleanup(() => { stale = true })
    try {
      const res = await etlApi.listEtlSecrets({ scopeType: 'GLOBAL' })
      if (stale || !current() || !userStore.isAdmin) return
      availableSecrets.value = [res?.items, res?.records, res?.list, res].find(Array.isArray) || []
    } catch { /* The optional selection list must not block editing the draft. */ }
  })
const dagInputValid = ref(true)
const dagPendingInput = ref(false)
// A route with a disconnected case is still a savable draft.
const dagPublishValid = ref(true)
const dagEditorKey = ref(0)
const initialDagSelection = ref('')
const workflowStarts = ['union', 'join', 'route', 'fanout', 'linear']
const activeStart = ref('')
const aiOriginal = shallowRef(null)
const startLocked = computed(() => editorLocked.value || !!flow.value || !!fileBusy.value || !!pendingUpload.value || !!selectedFile.value)
const missingStartField = computed(() => {
  if (!dagEnabled.value || flow.value) return ''
  const { nodes } = form.dag.definition
  if (nodes.some(node => node.kind === 'JOIN' && node.config.keys?.some(pair => !pair.left?.trim() || !pair.right?.trim()))) return 'dfDagEntry.needKeys'
  if (nodes.some(node => node.kind === 'ROUTE' && node.config.cases?.some(row => row.predicate?.field?.trim() === ''))) return 'dfDagEntry.needCondition'
  return ''
})
const startHint = computed(() => {
  if (!dagEnabled.value) return t('dfDagEntry.linearHint')
  if (missingStartField.value) return t(missingStartField.value)
  if (activeStart.value === 'union') return t('dfDagEntry.unionHint')
  if (activeStart.value === 'fanout') return t('dfDagEntry.fanoutHint')
  return ''
})
// Exclude title/notes: changing the starting layout keeps both. Other edits need confirmation.
const startShape = () => stringifyEtlJson({ ...form, name: '', description: '' })
let initialShape = ''
const visibleStages = computed(() => chainEnabled.value
  ? ['source', ...form.chain.steps.map(step => `chain:${step.id}`), 'sink']
  : stages)
const chainStepIndex = stage => form.chain.steps.findIndex(step => `chain:${step.id}` === stage)
const chainStepForStage = stage => {
  const index = chainStepIndex(stage)
  return index >= 0 ? form.chain.steps[index] : null
}
const chainKindLabel = kind => t(`jobs.chain.${chainKindKeys[kind] || 'map'}`)
const stageLabel = stage => {
  if (stage === 'sink' && isFileSink.value) return t('jobs.stage.fileSink')
  if (!stage.startsWith('chain:')) return t(`jobs.stage.${stage}`)
  const index = chainStepIndex(stage)
  return t('jobs.chain.node', { number: index + 1, kind: chainKindLabel(form.chain.steps[index]?.kind) })
}
// Project the existing stage order, without changing saved node identities or topology.
const linearNodes = computed(() => visibleStages.value.map(id => ({
  id, kind: stageKinds.value[id], label: stageLabel(id), summary: stageSummary(id)
})))
const linearEdges = computed(() => visibleStages.value.slice(1).map((target, index) => ({
  id: `linear-${target}`, source: visibleStages.value[index], sourcePort: 'out', target, targetPort: 'in'
})))
function selectStage(id) {
  if (activeTab.value !== 'design' || dagEnabled.value || !visibleStages.value.includes(id)) return false
  selectedStage.value = id
  return true
}
function openById(id) {
  if (selectStage(id)) linearDialogOpen.value = true
}
const chainInputFields = index => {
  let fields = chainSourceFields.value.map(cloneJson)
  for (let cursor = 0; cursor < index; cursor++) fields = chainFieldsAfter(form.chain.steps[cursor], fields)
  return fields
}
const chainOutputFields = computed(() => {
  let fields = chainSourceFields.value.map(cloneJson)
  for (const step of form.chain.steps) fields = chainFieldsAfter(step, fields)
  return fields
})
const isExplicitSource = computed(() => isFileSource.value || isHttpSource.value)
const sourceSchemaObserved = computed(() => {
  if (!isQuerySource.value) return false
  const result = validation.value?.result
  const columns = result?.plan?.source?.columns
  return validation.value?.valid === true && Array.isArray(columns)
    && columns.length > 0 && typeof result?.plan?.source?.outputSchemaHash === 'string'
})
const queryProjectionFields = computed(() => {
  if (!sourceSchemaObserved.value) return []
  return validation.value.result.plan.source.columns.map(column => ({
    name: column.name, type: column.type, nullable: column.nullable,
    ...(Number.isSafeInteger(column.precision) ? { precision: column.precision } : {}),
    ...(Number.isSafeInteger(column.scale) ? { scale: column.scale } : {})
  }))
})
const chainSourceFields = computed(() => isExplicitSource.value
  ? explicitSource.value.fields.filter(field => field.name?.trim() && fileFieldTypes.includes(field.type)).map(cloneJson)
  : isQuerySource.value ? queryProjectionFields.value.map(cloneJson)
    : jdbcChainFields(metadata.source.columns, sources.value.find(source => source.id === bindingConnectionId('source'))?.dbType?.toUpperCase()))

const chainStringFields = stepIndex => {
  const fields = chainInputFields(stepIndex)
  return fields.filter(field => field.type === 'STRING' && fields.filter(input => input.name === field.name).length === 1)
}
const chainStringErrors = computed(() => form.chain.steps.map((step, index) => {
  if (!['STRING', 'TEXT'].includes(step.kind)) return ''
  if (!form.chain.enabled) return t('jobs.chain.stringEndpoint')
  const config = step.config
  if (config && Object.keys(config).length === 1 && Array.isArray(config.fields) && !config.fields.length) return t('jobs.chain.stringEmpty')
  if (!(step.kind === 'TEXT' ? validTextConfig(config) : validFileDagConfig('STRING', config))
    || !config.fields.every(rule => chainStringFields(index).some(field => field.name === rule.name))) return t(step.kind === 'TEXT' ? 'jobs.chain.textInvalid' : 'jobs.chain.stringInvalid')
  return ''
}))
const chainDateFields = stepIndex => {
  const fields = chainInputFields(stepIndex)
  return fields.filter(field => dateFieldUnits(field.type).length && fields.filter(input => input.name === field.name).length === 1)
}
const chainDateErrors = computed(() => form.chain.steps.map((step, index) => {
  if (step.kind !== 'DATE') return ''
  if (!validDateConfig(step.config) || !step.config.fields.every(rule => {
    const field = chainDateFields(index).find(field => field.name === rule.name)
    return field && dateFieldUnits(field.type).includes(rule.unit)
  })) return t('jobs.chain.dateInvalid')
  return ''
}))
const chainNumberFields = stepIndex => {
  const fields = chainInputFields(stepIndex)
  return fields.filter(field => ['INT64', 'DECIMAL'].includes(field.type) && fields.filter(input => input.name === field.name).length === 1)
}
const chainNumberErrors = computed(() => form.chain.steps.map((step, index) => {
  if (step.kind !== 'NUMBER') return ''
  if (!form.chain.enabled) return t('jobs.chain.numberEndpoint')
  const config = step.config
  if (config && Object.keys(config).length === 1 && Array.isArray(config.fields) && !config.fields.length) return t('jobs.chain.numberEmpty')
  if (!validNumberConfig(config) || !config.fields.every(rule => chainNumberFields(index).some(field => field.name === rule.name))) return t('jobs.chain.numberInvalid')
  return ''
}))
// Stateful operators only exist on the JDBC sink chain, so the sink kind is part of the check.
const chainSortFields = stepIndex => chainInputFields(stepIndex).filter(field => field.type !== 'BINARY')
const chainDedupFields = stepIndex => chainInputFields(stepIndex)
const chainGroupByFields = stepIndex => chainInputFields(stepIndex)
const chainAggregateFields = (stepIndex, fn) => chainInputFields(stepIndex).filter(field => {
  if (fn === 'SUM') return ['INT64', 'DECIMAL'].includes(field.type)
  // COUNT accepts any type; MIN/MAX exclude BINARY like SORT keys.
  return fn === 'COUNT' || field.type !== 'BINARY'
})
// COUNT(*) is the only aggregate allowed to omit its field.
const aggregateHasField = aggregate => aggregate?.function !== 'COUNT' || 'field' in aggregate
const chainStatefulErrors = computed(() => form.chain.steps.map((step, index) => {
  if (!statefulChainStepKinds.includes(step.kind)) return ''
  if (!form.chain.enabled) return t('jobs.chain.statefulEndpoint')
  if (form.sinkKind !== 'JDBC_SINK') return t('jobs.chain.statefulJdbcOnly')
  const config = step.config
  const valid = step.kind === 'SORT' ? validSortConfig(config) : step.kind === 'DEDUP' ? validDedupConfig(config) : validGroupByConfig(config)
  if (!valid) return t(`jobs.chain.${step.kind === 'SORT' ? 'sort' : step.kind === 'DEDUP' ? 'dedup' : 'groupBy'}Invalid`)
  const input = chainInputFields(index)
  const unique = name => input.filter(field => field.name === name).length === 1
  if (step.kind === 'SORT') {
    return config.keys.every(key => unique(key.field) && input.find(field => field.name === key.field)?.type !== 'BINARY')
      ? '' : t('jobs.chain.sortInvalid')
  }
  if (step.kind === 'DEDUP') return config.keys.every(unique) ? '' : t('jobs.chain.dedupInvalid')
  if (!config.groupBy.every(unique)) return t('jobs.chain.groupByInvalid')
  const bound = config.aggregates.every(aggregate => {
    if (!('field' in aggregate)) return true
    if (!unique(aggregate.field)) return false
    const type = input.find(field => field.name === aggregate.field)?.type
    return aggregate.function === 'SUM' ? ['INT64', 'DECIMAL'].includes(type)
      : aggregate.function === 'COUNT' || type !== 'BINARY'
  })
  return bound ? '' : t('jobs.chain.groupByInvalid')
}))
const predicateJsonDrafts = reactive({})
const qualityLimitDrafts = reactive({})
const predicateJsonVisible = index => {
  const step = form.chain.steps[index]
  return !!step && (step.id in predicateJsonDrafts || ['AND', 'OR', 'NOT'].includes(step.config.predicate?.op))
}
const predicateJsonText = index => {
  const step = form.chain.steps[index]
  return predicateJsonDrafts[step?.id]?.text ?? stringifyEtlJson(step?.config.predicate, undefined, 2)
}
const predicateJsonError = index => predicateJsonDrafts[form.chain.steps[index]?.id]?.error || ''
function assertionActions(stepIndex) {
  const actions = ['STRICT', 'WARN', 'DROP']
  // An existing invalid selection remains visible so the user can deliberately repair it.
  if (rejectTopologyAllowed(form) || form.chain.steps[stepIndex]?.config?.quality?.action === 'REJECT') actions.push('REJECT')
  return actions
}
function qualityHint(step) {
  if (step.config.quality?.action !== 'REJECT') return t('jobs.chain.qualityHint')
  return t(form.sinkKind === 'JDBC_SINK' ? 'dfDesign.jdbcRejectHint' : 'jobs.chain.rejectHint')
}
const chainQualityErrors = computed(() => form.chain.steps.map(step => {
  if (step.kind !== 'ASSERT' || !('quality' in step.config)) return ''
  if (!validQualityPolicy(step.config.quality)) return t('jobs.chain.qualityInvalid')
  if (step.config.quality.action !== 'REJECT' || rejectTopologyAllowed(form)) return ''
  return t(form.sinkKind === 'JDBC_SINK' ? 'dfDesign.jdbcRejectTopology' : 'jobs.chain.rejectTopology')
}))
const chainIssue = computed(() => {
  for (const errors of [chainStringErrors, chainNumberErrors, chainDateErrors, chainQualityErrors, chainStatefulErrors]) {
    const index = errors.value.findIndex(Boolean)
    if (index >= 0) return { stage: `chain:${form.chain.steps[index].id}`, message: errors.value[index] }
  }
  const index = form.chain.steps.findIndex((_step, i) => predicateJsonError(i))
  if (index >= 0) return { stage: `chain:${form.chain.steps[index].id}`, message: predicateJsonError(index) }
  return queryParameterError.value ? { stage: 'source', message: queryParameterError.value } : null
})
const chainDraftError = computed(() => chainIssue.value?.message || '')
// This Element Plus version forwards these ARIA attributes to its wrapper, not its combobox.
function syncChainRuleAria(element, { value }) {
  const input = element.querySelector('input')
  if (!input) return
  input.setAttribute('aria-invalid', String(value.invalid))
  input.setAttribute('aria-describedby', value.describedBy)
}
const vStringRuleAria = { mounted: syncChainRuleAria, updated: syncChainRuleAria }
const vNumberRuleAria = vStringRuleAria
const vHttpRetryAria = vStringRuleAria
const vQualityAria = vStringRuleAria
const qualityVisibilityCleanup = new WeakMap()
function revealQualityLabel(element, input) {
  const content = element.closest('.node-config-content')
  const label = input.closest('.el-form-item')?.querySelector('label')
  if (!content || !label) return
  const { top, bottom } = content.getBoundingClientRect()
  const field = input.getBoundingClientRect()
  // Only scroll the dialog. A hidden or unfocused offscreen field should never
  // pull the canvas or a different part of the form into view during reflow.
  if (field.width <= 0 || field.bottom > bottom) return
  if (input !== input.ownerDocument.activeElement && field.top < top) return
  const labelTop = label.getBoundingClientRect().top
  if (labelTop < top) content.scrollBy({ top: Math.floor(labelTop - top) - 1, behavior: 'instant' })
}
const vQualityVisibility = {
  mounted(element) {
    const focus = event => { if (event.target.matches('input')) revealQualityLabel(element, event.target) }
    element.addEventListener('focusin', focus)
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(() => {
      for (const input of element.querySelectorAll('input')) revealQualityLabel(element, input)
    })
    observer?.observe(element)
    const content = element.closest('.node-config-content')
    if (content) observer?.observe(content)
    qualityVisibilityCleanup.set(element, () => {
      observer?.disconnect()
      element.removeEventListener('focusin', focus)
    })
  },
  unmounted(element) {
    qualityVisibilityCleanup.get(element)?.()
    qualityVisibilityCleanup.delete(element)
  }
}
function chainField(stepIndex, name) {
  return chainInputFields(stepIndex).find(field => field.name === name)
}
const chainPredicateField = stepIndex => chainField(stepIndex, form.chain.steps[stepIndex]?.config?.predicate?.field)
const chainFilterOperators = stepIndex => {
  const type = chainPredicateField(stepIndex)?.type
  return type === 'BOOLEAN' || type === 'BINARY' ? filterOperators.filter(operator => ['IS_NULL', 'IS_NOT_NULL', 'EQ', 'NE'].includes(operator)) : filterOperators
}
const chainCastTypes = (stepIndex, name) => {
  const source = chainField(stepIndex, name)
  if (!source) return []
  return fileFieldTypes.filter(type => type === source.type || source.type === 'STRING' || type === 'STRING'
    || (source.type === 'INT64' && type === 'DECIMAL') || (source.type === 'DECIMAL' && type === 'INT64'))
}
function typedChainValue(field, value) {
  if (!field || typeof value !== 'string') return value
  if (field.type === 'BOOLEAN') return value === 'true' ? true : value === 'false' ? false : value
  if (field.type === 'INT64') {
    if (!/^-?(0|[1-9][0-9]*)$/.test(value)) return value
    return value.length <= 4096 ? etlNumericValue(value) : value
  }
  if (field.type === 'DECIMAL') {
    if (!/^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?$/.test(value)) return value
    return value.length <= 4096 ? etlNumericValue(value) : value
  }
  return value
}


const explicitSource = computed(() => isHttpSource.value ? form.httpSource : form.fileSource)
const schemaPrefix = computed(() => isHttpSource.value ? 'http' : 'file')
const fileControlsLocked = computed(() => editorLocked.value || !!fileBusy.value || !!pendingUpload.value)
const schemaControlsLocked = computed(() => isFileSource.value ? fileControlsLocked.value : editorLocked.value)
function schemaError(fields, http = false) {
  if (http && !fields.length) return t('jobs.http.fieldsRequired')
  const names = new Set()
  for (const field of fields) {
    if (!field.name?.trim() || names.has(field.name)) return t(http ? 'jobs.http.fieldNamesInvalid' : 'jobs.file.fieldNamesInvalid')
    names.add(field.name)
    if (!fileFieldTypes.includes(field.type) || typeof field.nullable !== 'boolean'
      || fieldConstraintKeys(field.type).some(key => !validFieldConstraint(field, key, field[key]))) return t('jobs.file.fieldConstraintsInvalid')
  }
  return ''
}
const fileSchemaError = computed(() => isFileSource.value && !dagEnabled.value && supported.value ? schemaError(form.fileSource.fields) : '')
const sourceSchemaError = computed(() => !supported.value || dagEnabled.value || !isExplicitSource.value ? '' : schemaError(explicitSource.value.fields, isHttpSource.value))
const httpDraftError = computed(() => {
  if (!isHttpSource.value || dagEnabled.value || !supported.value) return ''
  if (httpRetryEnabled.value && !validHttpRetry(form.httpSource.retry)) return t('jobs.http.retryInvalid')
  if (!draftBody.value) return t('jobs.http.schemaShapeInvalid')
  if (form.httpSource.url.length > 4096) return t('jobs.http.urlInvalid')
  if (!Number.isSafeInteger(form.httpSource.maxBytes) || form.httpSource.maxBytes < 1 || form.httpSource.maxBytes > maxFileBytes) return t('jobs.http.maxBytesInvalid')
  if ('maxPages' in form.httpSource && (!Number.isSafeInteger(form.httpSource.maxPages) || form.httpSource.maxPages < 1 || form.httpSource.maxPages > 100)) return t('jobs.http.maxPagesInvalid')
  return ''
})
const httpPreflightError = computed(() => !isHttpSource.value || dagEnabled.value ? '' : httpDraftError.value
  || (!form.httpSource.url.trim() ? t('jobs.http.urlRequired') : '') || sourceSchemaError.value)
const linearSinkId = computed(() => flow.value?.definition.nodes.find(n => n.kind === 'JDBC_SINK')?.id || 'sink')
const linearSinkDialect = computed(() => (resolvedDataSources.sink ?? sources.value.find(source => source.id === form.sink.dataSourceId))?.dbType?.toUpperCase())
const targetFieldNames = computed(() => chainEnabled.value ? chainOutputFields.value.map(field => field.name) : form.mappings.map(row => row.target))
const creationIssue = computed(() => {
  if (dagEnabled.value) {
    for (const node of form.dag.definition.nodes) {
      if (node.kind !== 'JDBC_SINK' || !node.config?.tableCreation) continue
      const dialect = sources.value.find(source => source.id === node.config.dataSourceId)?.dbType?.toUpperCase()
      const issue = tableCreationError(node.config, dialect)
      if (issue) return issue
    }
    return ''
  }
  return isFileSink.value ? '' : tableCreationError(form.sink, linearSinkDialect.value)
})
const linearIssue = computed(() => {
  if (creationIssue.value) return { stage: 'sink', message: t(creationIssue.value) }
  if (chainIssue.value) return visibleStages.value.includes(chainIssue.value.stage) ? chainIssue.value : { stage: 'source', message: chainDraftError.value }
  if (fileSinkError.value) return { stage: 'sink', message: fileSinkError.value }
  const message = fileError.value || httpPreflightError.value || sourceSchemaError.value
    || (pendingUpload.value && t(pendingUpload.value.blocked ? 'jobs.file.conflict' : 'jobs.file.unknown'))
    || (selectedFile.value && t('dfDagEntry.pendingFile'))
  return message ? { stage: 'source', message } : null
})
const sourceColumns = computed(() => isExplicitSource.value
  ? explicitSource.value.fields.filter(field => field.name?.trim() && fileFieldTypes.includes(field.type)).map(field => ({ columnName: field.name, typeName: field.type, nullable: field.nullable }))
  : isQuerySource.value ? queryProjectionFields.value.map(field => ({ columnName: field.name, typeName: field.type, nullable: field.nullable }))
    : metadata.source.columns)
// Unknown upload results block every source kind until the original file/key is reconciled.
const fileDraftBlocked = computed(() => !!creationIssue.value || !!fileBusy.value || !!pendingUpload.value || !!fileSinkError.value || (dagEnabled.value && (!dagInputValid.value || !!selectedFile.value || !!missingStartField.value)) || (isFileSource.value && (!!selectedFile.value || !!fileSchemaError.value)))
const mappingLocked = computed(() => editorLocked.value || !sourceColumns.value.length || (!isQuerySource.value && (
  (isExplicitSource.value ? !!sourceSchemaError.value : metadata.source.loading)
  || (!form.sink.tableCreation && (metadata.sink.loading || !metadata.sink.columns.length)))))
const canValidate = computed(() => !editorLocked.value && !fileDraftBlocked.value && !chainDraftError.value
  && (!dagEnabled.value || dagPublishValid.value) && !!draftBody.value && !!flow.value && !dirty.value)
const preflightHint = computed(() => {
  if (canValidate.value || editorLocked.value) return undefined
  if (fileDraftBlocked.value || chainDraftError.value || (dagEnabled.value && !dagPublishValid.value)) return t('jobs.preflightCheckFirst')
  return t('jobs.preflightSaveFirst')
})
const tableActions = useTargetTable({ flow, environment, userStore, currentScope, busy, operationError, noticeMessage,
  ready: computed(() => activeTab.value === 'design' && canValidate.value && !dagPendingInput.value),
  invalidateChecks() {
    validation.value = null
    clearVersionRevalidation()
    clearSchemaDiff()
  }
})
const canPublish = computed(() => canValidate.value && !httpPreflightError.value && validation.value?.valid === true
  && validation.value.draftRevision === flow.value.revision && validation.value.fingerprint === fingerprint.value
  && !!environment.value?.code && !validationEnvironmentMismatch.value)
const observedRuns = computed(() => [...history.runs.records, details.runs, runtimeRun.value].filter(Boolean))
const hasUnknownRun = computed(() => observedRuns.value.some(run => ['UNKNOWN', 'COMMIT_OUTCOME_UNKNOWN'].includes(run.status)))
const hasUnsafeRun = computed(() => observedRuns.value.some(run => uncertainRunStatuses.has(run.status)))
const runtimeActionLocked = computed(() => !userStore.canOperate || !flow.value || loading.value || !!busy.value || !!pendingOperation.value || runtimeRefreshing.value)
const runSubmissionBlocked = computed(() => observedRuns.value.some(run => !terminalRunStatuses.has(run.status)) || (!!runtimeRun.value && !runtimeReconciled.value))
const detailSelectionLocked = computed(() => runtimeRefreshing.value || ['run', 'cancel'].includes(busy.value) || pendingOperation.value?.kind === 'run')
const canStartRun = computed(() => !runtimeActionLocked.value && !runSubmissionBlocked.value && !history.runs.loading && !history.runs.error)
const redactUrlText = value => {
  let text = String(value)
  const url = form.httpSource.url
  if (url) {
    const tokens = [url]
    // Malformed Unicode is still an editable draft, not a reason for rendering to throw.
    try { tokens.push(encodeURIComponent(url)) } catch { /* The raw value is still redacted. */ }
    for (const token of tokens) text = text.split(token).join(t('jobs.http.urlRedacted'))
  }
  return text.replace(/https?(?::\/\/|%3a%2f%2f)[^\s"'<>]+/gi, t('jobs.http.urlRedacted'))
}
const pretty = value => stringifyEtlJson(value, (key, item) => key === 'url' && typeof item === 'string'
  ? t('jobs.http.urlRedacted') : typeof item === 'string' ? redactUrlText(item) : item, 2)
function diagnosticText(error, fallback) {
  const detail = redactUrlText(errorText(error, fallback))
  const key = error?.response?.data?.messageKey || error?.payload?.messageKey || error?.messageKey
  const code = typeof key === 'string' && key.startsWith('etl.error.') ? key.slice(10) : detail.split('\n')[0]
  return /^ETL_TABLE_[A-Z_]+$/.test(code) && te(`dfTableCreation.${code}`)
    ? `${t(`dfTableCreation.${code}`)} (${code})${detail.includes('\n') ? detail.slice(detail.indexOf('\n')) : ''}` : detail
}

/** A→B→A session changes are distinguished by sessionRevision, not just the token. */
function currentScope() {
  const captured = { epoch, token: userStore.token, revision: userStore.sessionRevision, identity: userStore.userInfo.id, flowId: route.params.id, routeName: route.name }
  return () => !disposed && captured.epoch === epoch && captured.flowId === route.params.id && captured.routeName === route.name && userStore.isIdentityReady
    && captured.token === userStore.token && captured.token === localStorage.getItem('token')
    && captured.revision === userStore.sessionRevision && captured.identity === userStore.userInfo.id
}
function sessionReady() {
  return userStore.isIdentityReady && !!userStore.token && userStore.token === localStorage.getItem('token')
}
function artifactRunKey(run) {
  if (run?.status !== 'SUCCEEDED' || typeof run.id !== 'string' || !run.id
    || run.flowId !== flow.value?.id || typeof run.versionId !== 'string' || !run.versionId
    || !Number.isSafeInteger(run.executionGeneration) || run.executionGeneration < 1
    || typeof run.snapshotHash !== 'string' || !/^[0-9a-f]{64}$/.test(run.snapshotHash)) return ''
  return JSON.stringify([run.id, run.flowId, run.versionId, run.executionGeneration, run.snapshotHash])
}
function clearArtifactState() {
  artifactRequest++
  artifactDownloadRequest++
  artifactController?.abort()
  artifactDownloadController?.abort()
  artifactController = artifactDownloadController = null
  artifactRecords.value = []
  artifactExecutionKey.value = ''
  artifactLoading.value = false
  artifactError.value = ''
  artifactDownloadId.value = ''
  for (const url of artifactObjectUrls) URL.revokeObjectURL(url)
  artifactObjectUrls.clear()
}
function validArtifactList(value) {
  if (!Array.isArray(value) || value.length > 1) return false
  const ids = new Set()
  return value.every(item => {
    if (!item || typeof item !== 'object' || Array.isArray(item)) return false
    const format = fileOutputFormat(item.format)
    return !!format && Object.keys(item).sort().join(',') === 'artifactId,format,nodeId,rowCount,sha256,sizeBytes'
      && typeof item.artifactId === 'string' && /^[0-9a-f]{64}$/.test(item.artifactId) && !ids.has(item.artifactId)
      && typeof item.nodeId === 'string' && /^[A-Za-z_][A-Za-z0-9_-]{0,127}$/.test(item.nodeId)
      && Number.isSafeInteger(item.sizeBytes) && item.sizeBytes >= format.minimumBytes && item.sizeBytes <= maxFileBytes
      && typeof item.sha256 === 'string' && /^[0-9a-f]{64}$/.test(item.sha256)
      && Number.isSafeInteger(item.rowCount) && item.rowCount >= 0 && item.rowCount <= 100000
      && (item.format !== 'NDJSON' || (item.sizeBytes === 0) === (item.rowCount === 0))
      && (ids.add(item.artifactId), true)
  })
}
async function loadRunArtifacts(run) {
  const key = artifactRunKey(run)
  if (!userStore.canOperate || !sessionReady() || !key || key !== artifactRunKey(details.runs)) return
  clearArtifactState()
  const current = currentScope()
  const seq = ++artifactRequest
  const runId = run.id
  artifactController = new AbortController()
  artifactExecutionKey.value = key
  artifactLoading.value = true
  const active = () => current() && userStore.canOperate && seq === artifactRequest
    && artifactExecutionKey.value === key && artifactRunKey(details.runs) === key
  try {
    const result = await getEtlRunArtifacts(runId, { signal: artifactController.signal })
    if (!active()) return
    if (!validArtifactList(result)) throw new Error(t('jobs.invalidResponse'))
    artifactRecords.value = cloneJson(result)
  } catch (error) {
    if (active()) artifactError.value = diagnosticText(error, t('common.loadingFailed'))
  } finally {
    if (active()) artifactLoading.value = false
  }
}
async function downloadArtifact(run, artifact) {
  const key = artifactRunKey(run)
  const record = artifactRecords.value.find(item => item.artifactId === artifact?.artifactId)
  if (!userStore.canOperate || !sessionReady() || !key || key !== artifactRunKey(details.runs)
    || artifactExecutionKey.value !== key || !record || !validArtifactList([record])) return
  // Only the loaded descriptor is trusted; caller-held metadata may be stale.
  const selected = immutableBody(record)
  const format = fileOutputFormat(selected.format)
  const current = currentScope()
  const seq = ++artifactDownloadRequest
  const listSeq = artifactRequest
  const runId = run.id
  const artifactId = selected.artifactId
  artifactDownloadController?.abort()
  artifactDownloadController = new AbortController()
  artifactDownloadId.value = artifactId
  artifactError.value = ''
  const active = () => current() && userStore.canOperate && seq === artifactDownloadRequest && listSeq === artifactRequest
    && artifactExecutionKey.value === key && artifactRunKey(details.runs) === key
    && artifactRecords.value.some(item => Object.keys(selected).every(field => item[field] === selected[field]))
  try {
    const blob = await downloadEtlArtifact(runId, artifactId, { signal: artifactDownloadController.signal })
    if (!active()) return
    if (!(blob instanceof Blob) || blob.type.split(';', 1)[0].trim().toLowerCase() !== format.mime || blob.size !== selected.sizeBytes) {
      throw new Error('ETL_ARTIFACT_INVALID_RESPONSE')
    }
    const bytes = await blob.arrayBuffer()
    if (!active()) return
    const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
    if (!active()) return
    const sha256 = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
    if (sha256 !== selected.sha256) throw new Error('ETL_ARTIFACT_INVALID_RESPONSE')
    const url = URL.createObjectURL(blob)
    artifactObjectUrls.add(url)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `${artifactId}${format.extension}`
    anchor.hidden = true
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    window.setTimeout(() => {
      URL.revokeObjectURL(url)
      artifactObjectUrls.delete(url)
    }, 60000)
  } catch (error) {
    if (active()) artifactError.value = diagnosticText(error, t('common.loadingFailed'))
  } finally {
    if (active()) artifactDownloadId.value = ''
  }
}
function assertFlow(result, expectedId) {
  if (!result || typeof result.id !== 'string' || (expectedId && result.id !== expectedId)
    || !Number.isInteger(result.revision) || !result.definition) throw new Error(t('jobs.invalidResponse'))
}
function applyFlow(result) {
  aiOriginal.value = null
  hydrating = true
  Object.keys(predicateJsonDrafts).forEach(key => { delete predicateJsonDrafts[key] })
  Object.keys(qualityLimitDrafts).forEach(key => { delete qualityLimitDrafts[key] })
  clearVersionRevalidation()
  clearSchemaDiff()
  flow.value = cloneJson(result)
  rawDefinition.value = cloneJson(result.definition)
  supported.value = canEditDefinition(result.definition)
  Object.assign(form, supported.value ? readDraft(result) : { ...emptyDraft(), name: result.name, description: result.description || '' })
  dagInputValid.value = true
  if (fileAsset.value?.assetId !== form.fileSource.assetId) fileAsset.value = null
  baseline.value = fingerprint.value
  validation.value = null
  conflict.value = false
  saveUnknown.value = false
  hydrating = false
}
function hydrateWorkbenchDraft() {
  if (typeof sessionStorage === 'undefined') return
  const raw = sessionStorage.getItem('workbench_etl_draft')
  if (!raw) return
  sessionStorage.removeItem('workbench_etl_draft')
  try {
    const imported = importWorkbenchQuery(JSON.parse(raw))
    hydrating = true
    Object.assign(form, imported)
    activeStart.value = ''
    activeTab.value = 'design'
    selectedStage.value = 'source'
    hydrating = false
  } catch {
    hydrating = false
    operationError.value = t('jobs.query.importInvalid')
  }
}
async function initialize() {
  ++epoch
  aiOriginal.value = null
  resetAssetCatalog()
  activeTab.value = routeTab()
  selectedStage.value = 'source'
  invalidateFileWork(true)
  hydrating = true
  loaded.value = false
  flow.value = null
  rawDefinition.value = null
  Object.keys(predicateJsonDrafts).forEach(key => { delete predicateJsonDrafts[key] })
  Object.keys(qualityLimitDrafts).forEach(key => { delete qualityLimitDrafts[key] })
  const creating = route.name === 'FlowCreate' && !route.params.id
  Object.assign(form, creating ? buildFlowStart() : emptyDraft())
  activeStart.value = creating ? 'union' : ''
  initialDagSelection.value = ''
  initialShape = creating ? startShape() : ''
  dagInputValid.value = true
  dagPendingInput.value = false
  dagEditorKey.value++
  queryParameterError.value = ''
  baseline.value = fingerprint.value
  supported.value = true
  loadError.value = operationError.value = ''
  noticeMessage.value = null
  busy.value = ''
  pendingOperation.value = null
  runtimeReadRequest++
  clearArtifactState()
  runtimeRun.value = null
  runtimeReconciled.value = runtimeRefreshing.value = false
  runtimeError.value = cancelId.value = ''
  validation.value = null
  conflict.value = saveUnknown.value = false
  sources.value = []
  sourcesTotal.value = 0
  sourcesError.value = ''
  sourcesLoading.value = false
  environmentRequest++
  environment.value = null
  environmentError.value = ''
  for (const side of ['source', 'sink']) {
    metadataRequest[side]++
    Object.assign(metadata[side], newMetadata())
    resetResolvedDataSource(side)
  }
  clearVersionRevalidation()
  clearSchemaDiff()
  for (const kind of historyKinds) {
    historyRequest[kind]++; detailRequest[kind]++
    Object.assign(history[kind], newHistory())
    details[kind] = null; detailErrors[kind] = ''; detailLoading[kind] = false
  }
  releaseRequest++
  Object.assign(releaseHistory, newReleaseHistory())
  releaseBusy.value = ''
  rollbackReleaseId.value = ''
  hydrating = false
  loading.value = false
  if (!sessionReady()) return
  const current = currentScope()
  void loadEnvironment(current)
  loading.value = true
  try {
    if (route.params.id) {
      const result = await getFlow(route.params.id)
      if (!current()) return
      assertFlow(result, route.params.id)
      applyFlow(result)
      activeTab.value = routeTab(supported.value)
    } else {
      hydrateWorkbenchDraft()
    }
    if (!current()) return
    loaded.value = true
    if (userStore.canOperate && supported.value) {
      if (form.sourceKind === 'JDBC_SOURCE' || !isFileSink.value) void loadSources()
      if (isFileSource.value && !dagEnabled.value) void loadFileAsset()
      else if (!isHttpSource.value && !isQuerySource.value) void loadMetadata('source')
      if (!isFileSink.value && !isQuerySource.value) void loadMetadata('sink')
    }
    if (flow.value) {
      historyKinds.forEach(kind => { void loadHistory(kind) })
      void loadLinkedRun()
    }
  } catch (error) {
    if (current()) loadError.value = diagnosticText(error, t('common.loadingFailed'))
  } finally {
    if (current()) loading.value = false
  }
}

async function loadSources(query = '') {
  if (!sessionReady() || !userStore.canOperate) return
  const current = currentScope()
  const seq = ++sourceRequest
  sourcesLoading.value = true
  sourcesError.value = ''
  try {
    const result = await getSourceList({ page: 1, size: 100, ...(query ? { name: query } : {}) }, { silent: true })
    if (!current() || seq !== sourceRequest) return
    if (!Array.isArray(result?.records)) throw new Error(t('jobs.invalidResponse'))
    const supportedDialects = [
      'MYSQL', 'TIDB', 'OCEANBASE', 'GBASE8A',
      'POSTGRESQL', 'OPENGAUSS', 'GAUSSDB', 'ANTDB', 'POLARDB_PG', 'KINGBASE',
      'ORACLE', 'SQLSERVER', 'MSSQL', 'CLICKHOUSE', 'DORIS', 'STARROCKS', 'DAMENG', 'DM'
    ]
    sources.value = result.records.filter(source => supportedDialects.includes(source.dbType?.toUpperCase()))
    sourcesTotal.value = result.total ?? result.records.length
  } catch (error) {
    if (current() && seq === sourceRequest) sourcesError.value = diagnosticText(error, t('common.loadingFailed'))
  } finally {
    if (current() && seq === sourceRequest) sourcesLoading.value = false
  }
}

async function loadEnvironment(current) {
  const seq = ++environmentRequest
  environment.value = null
  environmentError.value = ''
  try {
    const result = await getEtlEnvironment()
    if (!current() || seq !== environmentRequest) return
    if (typeof result?.code !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(result.code)
      || typeof result.name !== 'string' || !result.name) throw new Error(t('jobs.invalidResponse'))
    environment.value = { code: result.code, name: result.name,
      resolution: typeof result.resolution === 'string' ? result.resolution : '' }
  } catch (error) {
    if (current() && seq === environmentRequest) {
      // No environment code is invented: publishing stays disabled until the deployment answers.
      environment.value = null
      environmentError.value = diagnosticText(error, t('common.loadingFailed'))
    }
  }
}

async function loadMetadata(side) {
  if (!sessionReady() || !userStore.canOperate || !supported.value || isQuerySource.value || (side === 'source' && isExplicitSource.value) || (side === 'sink' && isFileSink.value)) return
  const current = currentScope()
  const seq = ++metadataRequest[side]
  const connectionId = bindingConnectionId(side)
  const selected = cloneJson(form[side])
  const identity = JSON.stringify([connectionId, selected.schema, selected.table])
  const active = () => current() && seq === metadataRequest[side] && !(side === 'source' && isExplicitSource.value)
    && !(side === 'sink' && isFileSink.value) && identity === JSON.stringify([bindingConnectionId(side), form[side].schema, form[side].table])
  metadata[side].loading = false
  metadata[side].error = ''
  if (!connectionId) return
  metadata[side].loading = true
  try {
    const tableList = selected.schema ? getSourceTables(connectionId, selected.schema) : Promise.resolve([])
    const columnsForTable = () => getSourceColumns(connectionId, selected.schema, selected.table)
    // A manually typed target may not exist yet. Catalogue results are hints,
    // never authorization to create. Existing-only metadata stays concurrent.
    const [schemas, tables, columns] = await Promise.all([
      getSourceSchemas(connectionId), tableList,
      !selected.schema || !selected.table ? [] : !selected.tableCreation ? columnsForTable()
        : tableList.then(items => active() && items.some(item => item.tableName === selected.table
          && (item.schema == null || item.schema === selected.schema)) ? columnsForTable() : [])
    ])
    if (!active()) return
    if (!Array.isArray(schemas) || !Array.isArray(tables) || !Array.isArray(columns)
      || schemas.some(schema => typeof schema !== 'string')
      || tables.some(table => typeof table?.tableName !== 'string')
      || columns.some(column => typeof column?.columnName !== 'string')) throw new Error(t('jobs.invalidResponse'))
    metadata[side].schemas = schemas
    metadata[side].tables = tables
    metadata[side].columns = columns
  } catch (error) {
    if (active()) metadata[side].error = diagnosticText(error, t('common.loadingFailed'))
  } finally {
    if (active()) metadata[side].loading = false
  }
}
function setField(key, value) { if (!editorLocked.value) form[key] = value }
function setConfig(side, key, value) {
  if (editorLocked.value || (side === 'source' && isExplicitSource.value)) return
  form[side][key] = value
  if (side === 'source' && key === 'watermarkMode' && !value) form.source.watermarkColumns = []
}
const queryParameterText = computed(() => stringifyEtlJson(Array.isArray(form.parameters) ? form.parameters : [], undefined, 2))
const queryParameterError = ref('')
const queryDraftError = computed(() => isQuerySource.value && !draftBody.value ? t('jobs.query.sqlInvalid') : '')
function changeQuerySourceMode(mode) {
  if (editorLocked.value || form.sourceKind !== 'JDBC_SOURCE' || !['TABLE', 'QUERY'].includes(mode)) return
  if (mode === 'QUERY') {
    form.source.sourceMode = 'QUERY'
    if (typeof form.source.querySql !== 'string') form.source.querySql = ''
    form.source.schema = form.source.table = form.source.whereCondition = ''
    form.source.watermarkMode = ''
    form.source.watermarkColumns = []
    form.source.deleteFlagColumn = ''
    form.chain.enabled = true
    if (!form.chain.steps.length) form.chain.steps = [emptyChainStep('MAP')]
    if (!form.chain.steps.some(step => step.kind === 'MAP')) form.chain.steps.unshift(emptyChainStep('MAP'))
    form.sinkKind = 'JDBC_SINK'
    form.sink.writeMode = 'INSERT'
    const sourceChangedSink = form.sink.bindingMode !== form.source.bindingMode
      || form.sink.dataSourceId !== form.source.dataSourceId
      || form.sink.dataSourceRef !== form.source.dataSourceRef
    if (form.source.bindingMode) form.sink.bindingMode = form.source.bindingMode
    if (form.source.dataSourceId != null) form.sink.dataSourceId = form.source.dataSourceId
    if (form.source.dataSourceRef) form.sink.dataSourceRef = form.source.dataSourceRef
    if (sourceChangedSink) {
      form.sink.schema = ''
      form.sink.table = ''
    }
  } else {
    delete form.source.sourceMode
    delete form.source.querySql
    form.parameters = []
    queryParameterError.value = ''
  }
  metadataRequest.source++
  metadataRequest.sink++
  Object.assign(metadata.source, newMetadata())
  Object.assign(metadata.sink, newMetadata())
  validation.value = null
}
function updateQuerySql(value) {
  if (editorLocked.value || !isQuerySource.value || typeof value !== 'string') return
  form.source.querySql = value
  validation.value = null
}
function updateQueryParameters(value) {
  if (editorLocked.value || !isQuerySource.value || typeof value !== 'string') return
  try {
    const parsed = parseEtlJson(value)
    if (!Array.isArray(parsed)) throw new Error('array')
    form.parameters = parsed
    queryParameterError.value = ''
    validation.value = null
  } catch {
    queryParameterError.value = t('jobs.query.parametersInvalid')
  }
}

function invalidateFileWork(clear = false) {
  ++fileGeneration
  fileController?.abort()
  fileMetadataController?.abort()
  fileController = fileMetadataController = null
  ++fileMetadataRequest
  fileBusy.value = ''
  fileMetadataLoading.value = false
  fileError.value = fileNoticeKey.value = ''
  if (clear) { selectedFile.value = pendingUpload.value = fileAsset.value = null; fileTargetId.value = dagUploadNodeId.value = '' }
}
function fileScope() {
  const scope = currentScope()
  const generation = fileGeneration
  return () => scope() && generation === fileGeneration && (isFileSource.value || dagEnabled.value) && supported.value && userStore.canOperate
}
function changeSourceKind(kind) {
  if (editorLocked.value || !['JDBC_SOURCE', 'FILE_SOURCE', 'HTTP_SOURCE'].includes(kind) || kind === form.sourceKind) return
  // Retain an indeterminate upload across source switches; never replace its bytes or key.
  invalidateFileWork()
  metadataRequest.source++
  Object.assign(metadata.source, newMetadata())
  form.sourceKind = kind
  form.mappings = []
  if (kind === 'JDBC_SOURCE' && !sources.value.length) void loadSources()
  if (isFileSource.value) { if (!pendingUpload.value) void loadFileAsset() }
  else if (!isHttpSource.value && !isQuerySource.value) void loadMetadata('source')
}
function changeSinkKind(kind) {
  if (editorLocked.value || !chainEnabled.value || !['JDBC_SINK', 'FILE_SINK'].includes(kind)
    || kind === form.sinkKind) return
  form.sinkKind = kind
  if (kind === 'FILE_SINK') delete form.sink.tableCreation
  validation.value = null
  metadataRequest.sink++
  Object.assign(metadata.sink, newMetadata())
  if (kind === 'JDBC_SINK' && !isQuerySource.value) void loadMetadata('sink')
}
function createFileDag() {
  if (editorLocked.value || !sessionReady() || flow.value || !isFileSource.value || chainEnabled.value
    || form.mappings.length || fileBusy.value || pendingUpload.value || selectedFile.value) return
  activeStart.value = ''
  initialDagSelection.value = ''
  form.dag = { enabled: true, definition: createFileDagDefinition(form.fileSource, form.sink) }
  dagInputValid.value = true
  dagPendingInput.value = false
  dagEditorKey.value++
}
const workflowConversion = computed(() => {
  if (dagEnabled.value || !userStore.canOperate) return {}
  if (hasRejectPolicy.value) return { error: t('dfDesign.rejectLinearOnly') }
  if (chainDraftError.value) return { error: chainDraftError.value }
  try {
    return { definition: createWorkflowDagDefinition(form) }
  } catch (error) {
    const key = error instanceof TypeError && error.message.startsWith('dfDagLogic.')
      ? error.message : 'dfDagEntry.cannotConvert'
    return { error: t(key) }
  }
})
function convertToWorkflowDag() {
  if (editorLocked.value || !sessionReady() || dagEnabled.value || fileBusy.value || pendingUpload.value || selectedFile.value) return
  const { definition, error } = workflowConversion.value
  if (error || !definition) return
  operationError.value = ''
  form.dag = { enabled: true, definition }
  activeStart.value = ''
  initialDagSelection.value = definition.nodes.at(-1)?.id || ''
  noticeMessage.value = { key: 'dfDagEntry.branchAdded' }
  dagInputValid.value = true
  dagPendingInput.value = false
  dagEditorKey.value++
  if (!sources.value.length && userStore.canOperate) void loadSources()
}
function updateDagDefinition(definition) {
  if (editorLocked.value || fileBusy.value || pendingUpload.value || selectedFile.value || !sessionReady() || !dagEnabled.value) return
  if (activeStart.value && stringifyEtlJson(form.dag.definition.edges) !== stringifyEtlJson(definition.edges)) activeStart.value = ''
  form.dag.definition = cloneJson(definition)
}
function toggleChain(enabled) {
  if (editorLocked.value || !sessionReady() || (enabled !== true && (form.sinkKind === 'FILE_SINK' || hasRestrictedTransform.value))) return
  form.chain.enabled = enabled === true
  if (form.chain.enabled && !form.chain.steps.length) addChainStep('MAP')
}
function nextChainId() {
  const used = new Set(form.chain.steps.map(step => step.id))
  let index = form.chain.steps.length + 1
  while (used.has(`step_${index}`)) index++
  return `step_${index}`
}
function chainEditable() {
  return chainEnabled.value && !editorLocked.value && sessionReady()
}
function editableChainStep(stepIndex, kind) {
  return chainEditable() && Number.isInteger(stepIndex) && stepIndex >= 0
    && (Array.isArray(kind) ? kind.includes(form.chain.steps[stepIndex]?.kind) : form.chain.steps[stepIndex]?.kind === kind)
}
function defaultTypeCastFields(index) {
  return chainInputFields(index).map(field => ({ ...cloneJson(field), type: field.type || 'STRING' }))
}
// A new stateful step binds the first legal input field so the draft is one click from valid.
function defaultStatefulStep(step, index) {
  if (step.kind === 'SORT') {
    const input = chainInputFields(index).find(field => field.type !== 'BINARY')
    if (input) step.config.keys[0].field = input.name
  }
  if (step.kind === 'DEDUP') {
    const input = chainInputFields(index)[0]
    if (input) step.config.keys[0] = input.name
  }
  return step
}
function addChainStep(kind = 'MAP', configure = false) {
  if (!chainEditable() || form.chain.steps.length >= 16 || !allowedChainStepKinds.value.includes(kind)) return
  const index = form.chain.steps.length
  const step = emptyChainStep(kind, index + 1)
  step.id = nextChainId()
  if (kind === 'TYPE_CAST') step.config.fields = defaultTypeCastFields(index)
  defaultStatefulStep(step, index)
  form.chain.steps.push(step)
  if (configure) openById(`chain:${step.id}`)
  else if (!linearDialogOpen.value) selectedStage.value = `chain:${step.id}`
}
function removeChainStep(index) {
  if (!chainEditable() || form.chain.steps.length <= 1 || !Number.isInteger(index)
    || index < 0 || index >= form.chain.steps.length) return
  delete predicateJsonDrafts[form.chain.steps[index].id]
  delete qualityLimitDrafts[form.chain.steps[index].id]
  form.chain.steps.splice(index, 1)
}
function moveChainStep(index, delta) {
  if (!chainEditable() || !Number.isInteger(index) || ![-1, 1].includes(delta)
    || index < 0 || index >= form.chain.steps.length) return
  const target = index + delta
  if (target < 0 || target >= form.chain.steps.length) return
  const steps = [...form.chain.steps]
  const [step] = steps.splice(index, 1)
  steps.splice(target, 0, step)
  form.chain.steps = steps
}
function updateChainStepKind(index, kind) {
  if (!chainEditable() || !Number.isInteger(index) || index < 0 || index >= form.chain.steps.length
    || !allowedChainStepKinds.value.includes(kind)) return
  const replacement = emptyChainStep(kind, index + 1)
  delete predicateJsonDrafts[form.chain.steps[index].id]
  delete qualityLimitDrafts[form.chain.steps[index].id]
  if (kind === 'TYPE_CAST') replacement.config.fields = defaultTypeCastFields(index)
  defaultStatefulStep(replacement, index)
  form.chain.steps[index].kind = replacement.kind
  form.chain.steps[index].config = replacement.config
}
function updateChainMapping(stepIndex, index, key, value) {
  const step = form.chain.steps[stepIndex]
  const mapping = step?.config?.mappings?.[index]
  if (!editableChainStep(stepIndex, 'MAP') || !Number.isInteger(index) || !mapping
    || !['source', 'target'].includes(key) || typeof value !== 'string') return
  if (key === 'target' && value && step.config.mappings.some((item, itemIndex) => itemIndex !== index && item.target === value)) return
  if (isQuerySource.value && key === 'source' && typeof value === 'string' && value.trim()) {
    mapping[key] = value
    return
  }
  mapping[key] = value
}
function addChainMapping(stepIndex) {
  if (!editableChainStep(stepIndex, 'MAP')) return
  form.chain.steps[stepIndex].config.mappings.push({ source: '', target: '' })
}
function removeChainMapping(stepIndex, index) {
  const step = form.chain.steps[stepIndex]
  if (!editableChainStep(stepIndex, 'MAP') || !Number.isInteger(index)
    || index < 0 || index >= step.config.mappings.length) return
  step.config.mappings.splice(index, 1)
}
function updateAssertionAction(stepIndex, action) {
  if (!editableChainStep(stepIndex, 'ASSERT') || !assertionActions(stepIndex).includes(action)) return
  const config = form.chain.steps[stepIndex].config
  if (action === 'STRICT') {
    delete config.quality
    delete qualityLimitDrafts[form.chain.steps[stepIndex].id]
  }
  else config.quality = { ...config.quality, action }
}
function qualityLimitText(stepIndex, key) {
  const draft = qualityLimitDrafts[form.chain.steps[stepIndex]?.id]
  if (draft && key in draft) return draft[key]
  const value = form.chain.steps[stepIndex]?.config?.quality?.[key]
  if (value === undefined) return ''
  return key === 'maxFailureRatioBps' && Number.isInteger(value) ? String(value / 100) : String(value)
}
function updateQualityLimit(stepIndex, key, text) {
  if (!editableChainStep(stepIndex, 'ASSERT') || !['maxFailures', 'maxFailureRatioBps'].includes(key)
    || typeof text !== 'string') return
  const quality = form.chain.steps[stepIndex].config.quality
  if (!quality) return
  const id = form.chain.steps[stepIndex].id
  qualityLimitDrafts[id] = { ...qualityLimitDrafts[id], [key]: text }
  if (text === '') { delete quality[key]; return }
  // Keep invalid text visible and unsaveable. Percent input becomes integer basis points without float rounding.
  let value = text
  if (key === 'maxFailures' && /^(0|[1-9][0-9]{0,18})$/.test(text) && BigInt(text) <= 9223372036854775807n) value = etlNumericValue(text)
  if (key === 'maxFailureRatioBps' && /^(0|[1-9][0-9]{0,2})(\.[0-9]{1,2})?$/.test(text)) {
    const [whole, fraction = ''] = text.split('.')
    const bps = Number(whole) * 100 + Number(fraction.padEnd(2, '0'))
    if (bps <= 10000) value = bps
  }
  quality[key] = value
}
function updateChainPredicate(stepIndex, key, value) {
  const step = form.chain.steps[stepIndex]
  const predicate = step?.config?.predicate
  if (!editableChainStep(stepIndex, ['FILTER', 'ASSERT']) || !predicate || ['AND', 'OR', 'NOT'].includes(predicate.op)
    || !['field', 'op', 'value'].includes(key)) return
  if (key === 'field') {
    if (typeof value !== 'string' || (value && !chainInputFields(stepIndex).some(field => field.name === value))) return
    const previous = chainPredicateField(stepIndex)
    const next = chainField(stepIndex, value)
    predicate.field = value
    if (!chainFilterOperators(stepIndex).includes(predicate.op) || previous?.type !== next?.type) {
      predicate.op = 'IS_NOT_NULL'
      delete predicate.value
    }
    return
  }
  if (key === 'op') {
    if (!chainFilterOperators(stepIndex).includes(value)) return
    predicate.op = value
    if (['IS_NULL', 'IS_NOT_NULL'].includes(value)) delete predicate.value
    return
  }
  if (['IS_NULL', 'IS_NOT_NULL'].includes(predicate.op)
    || !(typeof value === 'string' || typeof value === 'boolean' || (typeof value === 'number' && Number.isFinite(value)))) return
  const field = chainPredicateField(stepIndex)
  if (field) predicate.value = typedChainValue(field, value)
}

function openPredicateJson(stepIndex) {
  if (!editableChainStep(stepIndex, ['FILTER', 'ASSERT'])) return
  const step = form.chain.steps[stepIndex]
  predicateJsonDrafts[step.id] = { text: stringifyEtlJson(step.config.predicate, undefined, 2), error: '' }
}

function closePredicateJson(stepIndex) {
  if (!editableChainStep(stepIndex, ['FILTER', 'ASSERT']) || predicateJsonError(stepIndex)) return
  const step = form.chain.steps[stepIndex]
  if (['AND', 'OR', 'NOT'].includes(step.config.predicate?.op)) return
  delete predicateJsonDrafts[step.id]
}

function updateChainPredicateJson(stepIndex, text) {
  if (!editableChainStep(stepIndex, ['FILTER', 'ASSERT']) || typeof text !== 'string') return
  const step = form.chain.steps[stepIndex]
  const draft = { text, error: '' }
  try {
    const predicate = parseEtlJson(text)
    if (!validPredicate(predicate)) throw new TypeError('ETL_FILTER_INVALID')
    step.config.predicate = predicate
  } catch {
    draft.error = t('jobs.chain.predicateInvalid')
  }
  predicateJsonDrafts[step.id] = draft
}
function updateTypeCastField(stepIndex, index, name) {
  const step = form.chain.steps[stepIndex]
  const field = step?.config?.fields?.[index]
  const input = chainInputFields(stepIndex).find(item => item.name === name)
  if (!editableChainStep(stepIndex, 'TYPE_CAST') || !Number.isInteger(index) || !field || !input
    || step.config.fields.some((item, fieldIndex) => fieldIndex !== index && item.name === name)) return
  if (field.name !== name) step.config.fields[index] = cloneJson(input)
}
function updateTypeCastType(stepIndex, index, type) {
  const step = form.chain.steps[stepIndex]
  const field = step?.config?.fields?.[index]
  if (!editableChainStep(stepIndex, 'TYPE_CAST') || !Number.isInteger(index) || !field
    || !chainCastTypes(stepIndex, field.name).includes(type)) return
  step.config.fields[index] = { name: field.name, nullable: field.nullable, type, ...cloneJson(fieldTypeDefaults[type]) }
}
function updateTypeCastConstraint(stepIndex, index, key, value) {
  const step = form.chain.steps[stepIndex]
  const field = step?.config?.fields?.[index]
  if (!editableChainStep(stepIndex, 'TYPE_CAST') || !Number.isInteger(index) || !field
    || !fieldConstraintKeys(field.type).includes(key) || !validFieldConstraint(field, key, value)) return
  field[key] = value
  if (key === 'precision' && field.scale > value) field.scale = value
}
function addTypeCastField(stepIndex) {
  if (!editableChainStep(stepIndex, 'TYPE_CAST')) return
  const step = form.chain.steps[stepIndex]
  const used = new Set(step.config.fields.map(field => field.name))
  const input = chainInputFields(stepIndex).find(field => !used.has(field.name))
  if (input) step.config.fields.push(cloneJson(input))
}
function removeTypeCastField(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'TYPE_CAST') || !Number.isInteger(index)) return
  const fields = form.chain.steps[stepIndex].config.fields
  if (index >= 0 && index < fields.length) fields.splice(index, 1)
}
function updateNullPolicyField(stepIndex, index, key, value) {
  const step = form.chain.steps[stepIndex]
  const field = step?.config?.fields?.[index]
  if (!editableChainStep(stepIndex, 'NULL_POLICY') || !Number.isInteger(index) || !field
    || !['name', 'action', 'value'].includes(key)) return
  if (key === 'name') {
    if (typeof value !== 'string' || (value && !chainInputFields(stepIndex).some(input => input.name === value))
      || step.config.fields.some((item, itemIndex) => itemIndex !== index && item.name === value)) return
    if (field.name !== value) delete field.value
    field.name = value
  } else if (key === 'action') {
    if (!['FAIL', 'DEFAULT'].includes(value)) return
    field.action = value
    if (value === 'FAIL') delete field.value
  } else {
    const source = field.action === 'DEFAULT' ? chainField(stepIndex, field.name) : null
    if (!source || !(typeof value === 'string' || typeof value === 'boolean' || (typeof value === 'number' && Number.isFinite(value)))) return
    field.value = typedChainValue(source, value)
  }
}
function addStringField(stepIndex) {
  if (!editableChainStep(stepIndex, ['STRING', 'TEXT'])) return
  const fields = form.chain.steps[stepIndex].config?.fields
  if (!Array.isArray(fields) || fields.length >= 256) return
  const input = chainStringFields(stepIndex).find(field => !fields.some(rule => rule.name === field.name))
  if (input) fields.push({ name: input.name, action: 'TRIM' })
}
function updateStringField(stepIndex, index, key, value) {
  if (!editableChainStep(stepIndex, ['STRING', 'TEXT']) || !Number.isInteger(index) || index < 0 || !['name', 'action'].includes(key)) return
  const fields = form.chain.steps[stepIndex].config?.fields
  const field = Array.isArray(fields) ? fields[index] : null
  if (!field) return
  if (key === 'name') {
    if (typeof value !== 'string' || !chainStringFields(stepIndex).some(input => input.name === value)
      || fields.some((rule, ruleIndex) => ruleIndex !== index && rule.name === value)) return
  } else {
    const actions = form.chain.steps[stepIndex].kind === 'TEXT' ? textActions : stringActions
    if (!actions.includes(value)) return
    if (field.action !== value) {
      for (const parameter of textRuleParameters(field.action)) delete field[parameter]
      for (const parameter of textRuleParameters(value)) field[parameter] = ['start', 'length'].includes(parameter) ? 0 : ''
    }
  }
  field[key] = value
}
function removeStringField(stepIndex, index) {
  if (!editableChainStep(stepIndex, ['STRING', 'TEXT']) || !Number.isInteger(index) || index < 0) return
  const fields = form.chain.steps[stepIndex].config?.fields
  if (Array.isArray(fields) && index < fields.length) fields.splice(index, 1)
}
function textRuleParameters(action) {
  if (action === 'REPLACE') return ['search', 'replacement']
  if (action === 'PREFIX' || action === 'SUFFIX') return ['value']
  return action === 'SUBSTRING' ? ['start', 'length'] : []
}
function updateTextParameter(stepIndex, index, key, value) {
  if (!editableChainStep(stepIndex, 'TEXT') || !Number.isInteger(index) || index < 0) return
  const field = form.chain.steps[stepIndex].config.fields[index]
  if (!field || !textRuleParameters(field.action).includes(key)) return
  if (['start', 'length'].includes(key)) {
    if (!Number.isSafeInteger(value) || value < 0 || value > 1048576) return
  } else if (typeof value !== 'string' || value.length > 1024) return
  field[key] = value
}
function addDateField(stepIndex) {
  if (!editableChainStep(stepIndex, 'DATE')) return
  const fields = form.chain.steps[stepIndex].config.fields
  const input = chainDateFields(stepIndex).find(field => !fields.some(rule => rule.name === field.name))
  if (input && fields.length < 256) fields.push({ name: input.name, action: 'ADD', unit: dateFieldUnits(input.type)[0], amount: 0 })
}
function updateDateField(stepIndex, index, key, value) {
  if (!editableChainStep(stepIndex, 'DATE') || !Number.isInteger(index) || index < 0) return
  const fields = form.chain.steps[stepIndex].config.fields
  const field = fields[index]
  if (!field) return
  if (key === 'name') {
    const input = chainDateFields(stepIndex).find(input => input.name === value)
    if (!input || fields.some((rule, ruleIndex) => ruleIndex !== index && rule.name === value)) return
    if (!dateFieldUnits(input.type).includes(field.unit)) field.unit = dateFieldUnits(input.type)[0]
  } else if (key === 'action') {
    if (!dateActions.includes(value)) return
    if (value === 'TRUNCATE') delete field.amount
    else if (!('amount' in field)) field.amount = 0
  } else if (key === 'unit') {
    if (!dateFieldUnits(chainField(stepIndex, field.name)?.type).includes(value)) return
  } else if (key !== 'amount' || field.action !== 'ADD' || !Number.isSafeInteger(value) || value < -366000 || value > 366000) return
  field[key] = value
}
function removeDateField(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'DATE') || !Number.isInteger(index) || index < 0) return
  const fields = form.chain.steps[stepIndex].config.fields
  if (index < fields.length) fields.splice(index, 1)
}
function addNumberField(stepIndex) {
  if (!editableChainStep(stepIndex, 'NUMBER')) return
  const fields = form.chain.steps[stepIndex].config?.fields
  if (!Array.isArray(fields) || fields.length >= 256) return
  const input = chainNumberFields(stepIndex).find(field => !fields.some(rule => rule.name === field.name))
  if (input) fields.push({ name: input.name, action: 'ADD', operand: '0', roundingMode: 'UNNECESSARY' })
}
function updateNumberField(stepIndex, index, key, value) {
  if (!editableChainStep(stepIndex, 'NUMBER') || !Number.isInteger(index) || index < 0
    || !['name', 'action', 'operand', 'roundingMode'].includes(key) || typeof value !== 'string') return
  const fields = form.chain.steps[stepIndex].config?.fields
  const field = Array.isArray(fields) ? fields[index] : null
  if (!field) return
  if (key === 'name') {
    if (!chainNumberFields(stepIndex).some(input => input.name === value)
      || fields.some((rule, ruleIndex) => ruleIndex !== index && rule.name === value)) return
  } else if (key === 'action') {
    if (!numberActions.includes(value)) return
    if (!binaryNumberAction(value)) delete field.operand
    else if (!('operand' in field)) field.operand = ''
  } else if (key === 'roundingMode') {
    if (!numberRoundingModes.includes(value)) return
  } else if (!binaryNumberAction(field.action) || value.length > 128) return
  field[key] = value
}
function removeNumberField(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'NUMBER') || !Number.isInteger(index) || index < 0) return
  const fields = form.chain.steps[stepIndex].config?.fields
  if (Array.isArray(fields) && index < fields.length) fields.splice(index, 1)
}
function addNullPolicyField(stepIndex) {
  if (!editableChainStep(stepIndex, 'NULL_POLICY')) return
  const step = form.chain.steps[stepIndex]
  const used = new Set(step.config.fields.map(field => field.name))
  const input = chainInputFields(stepIndex).find(field => !used.has(field.name))
  if (input) step.config.fields.push({ name: input.name, action: 'FAIL' })
}
function removeNullPolicyField(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'NULL_POLICY') || !Number.isInteger(index)) return
  const fields = form.chain.steps[stepIndex].config.fields
  if (index >= 0 && index < fields.length) fields.splice(index, 1)
}
// Stateful operator edits keep the draft saveable only while the bound fields stay unique and typed.
function updateSortKey(stepIndex, index, key, value) {
  const step = form.chain.steps[stepIndex]
  const target = step?.config?.keys?.[index]
  if (!editableChainStep(stepIndex, 'SORT') || !target || !['field', 'direction', 'nulls'].includes(key)) return
  if (key === 'field') {
    if (typeof value !== 'string' || (value && !chainSortFields(stepIndex).some(field => field.name === value))
      || step.config.keys.some((item, itemIndex) => itemIndex !== index && item.field === value)) return
  } else if (key === 'direction') {
    if (!sortDirections.includes(value)) return
  } else if (!sortNullOrders.includes(value)) return
  target[key] = value
}
function addSortKey(stepIndex) {
  if (!editableChainStep(stepIndex, 'SORT')) return
  const keys = form.chain.steps[stepIndex].config.keys
  if (!Array.isArray(keys) || keys.length >= 8) return
  const input = chainSortFields(stepIndex).find(field => !keys.some(item => item.field === field.name))
  keys.push({ field: input?.name || '', direction: 'ASC', nulls: 'LAST' })
}
function removeSortKey(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'SORT') || !Number.isInteger(index)) return
  const keys = form.chain.steps[stepIndex].config.keys
  if (keys.length > 1 && index >= 0 && index < keys.length) keys.splice(index, 1)
}
function updateDedupKey(stepIndex, index, value) {
  const step = form.chain.steps[stepIndex]
  if (!editableChainStep(stepIndex, 'DEDUP') || !Array.isArray(step?.config?.keys) || !(index in step.config.keys)) return
  if (typeof value !== 'string' || (value && !chainDedupFields(stepIndex).some(field => field.name === value))
    || step.config.keys.some((item, itemIndex) => itemIndex !== index && item === value)) return
  step.config.keys[index] = value
}
function addDedupKey(stepIndex) {
  if (!editableChainStep(stepIndex, 'DEDUP')) return
  const keys = form.chain.steps[stepIndex].config.keys
  if (!Array.isArray(keys) || keys.length >= 8) return
  const input = chainDedupFields(stepIndex).find(field => !keys.includes(field.name))
  keys.push(input?.name || '')
}
function removeDedupKey(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'DEDUP') || !Number.isInteger(index)) return
  const keys = form.chain.steps[stepIndex].config.keys
  if (keys.length > 1 && index >= 0 && index < keys.length) keys.splice(index, 1)
}
function updateGroupByField(stepIndex, index, value) {
  const step = form.chain.steps[stepIndex]
  if (!editableChainStep(stepIndex, 'GROUP_BY') || !Array.isArray(step?.config?.groupBy) || !(index in step.config.groupBy)) return
  if (typeof value !== 'string' || (value && !chainGroupByFields(stepIndex).some(field => field.name === value))
    || step.config.groupBy.some((item, itemIndex) => itemIndex !== index && item === value)) return
  step.config.groupBy[index] = value
}
function addGroupByField(stepIndex) {
  if (!editableChainStep(stepIndex, 'GROUP_BY')) return
  const groupBy = form.chain.steps[stepIndex].config.groupBy
  if (!Array.isArray(groupBy) || groupBy.length >= 8) return
  const input = chainGroupByFields(stepIndex).find(field => !groupBy.includes(field.name))
  groupBy.push(input?.name || '')
}
function removeGroupByField(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'GROUP_BY') || !Number.isInteger(index)) return
  const groupBy = form.chain.steps[stepIndex].config.groupBy
  if (index >= 0 && index < groupBy.length) groupBy.splice(index, 1)
}
function updateAggregate(stepIndex, index, key, value) {
  const step = form.chain.steps[stepIndex]
  const aggregate = step?.config?.aggregates?.[index]
  if (!editableChainStep(stepIndex, 'GROUP_BY') || !aggregate || !['name', 'function', 'field'].includes(key)) return
  if (key === 'name') {
    if (typeof value !== 'string' || value.length > 128) return
    const duplicate = step.config.aggregates.some((item, itemIndex) => itemIndex !== index && item.name === value)
    if (duplicate || (value && step.config.groupBy.includes(value))) return
    aggregate.name = value
    return
  }
  if (key === 'function') {
    if (!aggregateFunctions.includes(value)) return
    aggregate.function = value
    // COUNT may omit the field; SUM/MIN/MAX require one that is valid for the function.
    if (value === 'COUNT' && aggregate.field === undefined) return
    if (!('field' in aggregate)) aggregate.field = chainAggregateFields(stepIndex, value)[0]?.name || ''
    else if (aggregate.field && !chainAggregateFields(stepIndex, value).some(field => field.name === aggregate.field)) aggregate.field = chainAggregateFields(stepIndex, value)[0]?.name || ''
    return
  }
  if (value === '' || value == null) {
    // Only COUNT(*) may omit the field, and clearing it must stay explicit.
    if (aggregate.function === 'COUNT') delete aggregate.field
    return
  }
  if (typeof value !== 'string' || !chainAggregateFields(stepIndex, aggregate.function).some(field => field.name === value)) return
  aggregate.field = value
}
function addAggregate(stepIndex) {
  if (!editableChainStep(stepIndex, 'GROUP_BY')) return
  const aggregates = form.chain.steps[stepIndex].config.aggregates
  if (!Array.isArray(aggregates) || aggregates.length >= 16) return
  const used = new Set([...form.chain.steps[stepIndex].config.groupBy, ...aggregates.map(item => item.name)])
  let name = `row_count_${aggregates.length + 1}`
  while (used.has(name)) name += '_'
  aggregates.push({ name, function: 'COUNT' })
}
function removeAggregate(stepIndex, index) {
  if (!editableChainStep(stepIndex, 'GROUP_BY') || !Number.isInteger(index)) return
  const aggregates = form.chain.steps[stepIndex].config.aggregates
  if (aggregates.length > 1 && index >= 0 && index < aggregates.length) aggregates.splice(index, 1)
}
function statefulBudgetValue(stepIndex, key) {
  const value = form.chain.steps[stepIndex]?.config?.[key]
  if (Number.isSafeInteger(value)) return value
  return key === 'maxRows' || key === 'maxGroups' ? 10000 : 8388608
}
function updateStatefulBudget(stepIndex, key, value) {
  const step = form.chain.steps[stepIndex]
  if (!editableChainStep(stepIndex, [...statefulChainStepKinds]) || !step || !statefulChainStepKinds.includes(step.kind)
    || !['maxRows', 'maxBufferBytes', 'maxGroups', 'maxStateBytes'].includes(key)) return
  // A cleared number input must not silently become 0; the budget stays at its last legal value.
  if (value == null) return
  const range = key === 'maxRows' || key === 'maxGroups' ? [1, 100000] : [1024, 67108864]
  if (!Number.isSafeInteger(value) || value < range[0] || value > range[1]) return
  step.config[key] = value
}
function updateHttpSource(key, value) {
  if (!isHttpSource.value || editorLocked.value) return
  if (key === 'url') {
    if (typeof value !== 'string' || value.length > 4096) { operationError.value = t('jobs.http.urlInvalid'); return }
  } else if (key === 'format') {
    if (!fileFormats.includes(value)) return
  } else if (key === 'maxBytes') {
    if (!Number.isSafeInteger(value) || value < 1 || value > maxFileBytes) { operationError.value = t('jobs.http.maxBytesInvalid'); return }
  } else if (key === 'maxPages') {
    if (!Number.isSafeInteger(value) || value < 1 || value > 100) { operationError.value = t('jobs.http.maxPagesInvalid'); return }
  } else return
  form.httpSource[key] = value
  operationError.value = ''
}
function toggleHttpRetry(enabled) {
  if (!isHttpSource.value || editorLocked.value || typeof enabled !== 'boolean') return
  if (enabled) {
    if (!httpRetryEnabled.value) form.httpSource.retry = { policyId: httpRetryPolicyId, maxRetries: 1 }
  } else delete form.httpSource.retry
  operationError.value = ''
}
function updateHttpRetry(maxRetries) {
  if (!isHttpSource.value || editorLocked.value || !httpRetryEnabled.value) return
  if (!Number.isInteger(maxRetries) || maxRetries < 0 || maxRetries > 3) {
    operationError.value = t('jobs.http.retryInvalid')
    return
  }
  form.httpSource.retry.maxRetries = maxRetries
  operationError.value = ''
}
function changeFileFormat(format) {
  if (!isFileSource.value || fileControlsLocked.value || !fileFormats.includes(format)) return
  form.fileSource.format = format
}
function selectFile(event, nodeId = '') {
  const file = event?.target?.files?.[0]
  if (event?.target) event.target.value = ''
  if ((!dagEnabled.value && !isFileSource.value) || fileControlsLocked.value || !sessionReady()) return
  if (dagEnabled.value && !form.dag.definition.nodes.some(node => node.id === nodeId && node.kind === 'FILE_SOURCE')) return
  if (!file) return
  invalidateFileWork()
  if (!(file instanceof File) || !Number.isSafeInteger(file.size) || file.size < 1 || file.size > maxFileBytes) {
    selectedFile.value = null
    fileError.value = t('jobs.file.sizeInvalid')
    return
  }
  dagUploadNodeId.value = dagEnabled.value ? nodeId : ''
  fileTargetId.value = dagUploadNodeId.value
  selectedFile.value = file
}
function clearSelectedFile() {
  if ((!isFileSource.value && !dagEnabled.value) || fileControlsLocked.value) return
  selectedFile.value = null
  dagUploadNodeId.value = ''
  fileTargetId.value = ''
  fileError.value = fileNoticeKey.value = ''
}
function validFieldConstraint(field, key, value) {
  const min = ['scale', 'fractionalSecondPrecision'].includes(key) ? 0 : 1
  return Number.isSafeInteger(value) && value >= min && value <= fieldConstraintMax(field, key)
}
function addFileField() {
  if (isExplicitSource.value && !schemaControlsLocked.value) explicitSource.value.fields.push({ name: '', type: 'STRING', nullable: true, maxLength: 255 })
}
function removeFileField(index) {
  if (!isExplicitSource.value || schemaControlsLocked.value || !explicitSource.value.fields[index]) return
  explicitSource.value.fields.splice(index, 1)
  form.mappings = []
}
function updateFileField(index, key, value) {
  if (!isExplicitSource.value || schemaControlsLocked.value) return
  const field = explicitSource.value.fields[index]
  if (!field || field[key] === value) return
  if (key === 'type') {
    if (!fileFieldTypes.includes(value)) return
    explicitSource.value.fields[index] = { name: field.name || '', type: value, nullable: field.nullable ?? true, ...fieldTypeDefaults[value] }
  } else if (key === 'name' && typeof value === 'string') {
    field.name = value
    form.mappings = []
  } else if (key === 'nullable' && typeof value === 'boolean') field.nullable = value
  else if (fieldConstraintKeys(field.type).includes(key) && validFieldConstraint(field, key, value)) {
    field[key] = value
    if (key === 'precision' && field.scale > value) field.scale = value
  }
}
function assertFileAsset(result, expected = null) {
  if (typeof result?.assetId !== 'string' || !result.assetId || !Number.isSafeInteger(result.sizeBytes)
    || result.sizeBytes < 1 || result.sizeBytes > maxFileBytes || !/^[0-9a-f]{64}$/.test(result.sha256)
    || (expected && (result.sizeBytes !== expected.sizeBytes || result.sha256 !== expected.sha256))) throw new Error(t('jobs.invalidResponse'))
}
function acceptUpload(result, pending) {
  assertFileAsset(result, pending)
  fileAsset.value = { assetId: result.assetId, sizeBytes: result.sizeBytes, sha256: result.sha256 }
  if (pending.nodeId) {
    if (!form.dag.definition.nodes.some(node => node.id === pending.nodeId && node.kind === 'FILE_SOURCE')) {
      pendingUpload.value = Object.freeze({ ...pending, blocked: true })
      fileError.value = t('jobs.invalidResponse')
      return
    }
    const definition = cloneJson(form.dag.definition)
    definition.nodes.find(node => node.id === pending.nodeId).config.assetId = result.assetId
    form.dag.definition = definition
  } else form.fileSource.assetId = result.assetId
  pendingUpload.value = selectedFile.value = null
  dagUploadNodeId.value = ''
  fileError.value = ''
  fileNoticeKey.value = 'jobs.file.uploaded'
}
async function loadFileAsset() {
  if (!sessionReady() || !userStore.canOperate || !supported.value || dagEnabled.value || !isFileSource.value || !form.fileSource.assetId || pendingUpload.value || fileBusy.value) return
  const current = fileScope()
  const seq = ++fileMetadataRequest
  const assetId = form.fileSource.assetId
  fileMetadataController?.abort()
  const controller = new AbortController()
  fileMetadataController = controller
  fileMetadataLoading.value = true
  fileError.value = ''
  try {
    const result = await getEtlFile(assetId, { signal: controller.signal })
    if (!current() || seq !== fileMetadataRequest || assetId !== form.fileSource.assetId) return
    assertFileAsset(result)
    if (result.assetId !== assetId) throw new Error(t('jobs.invalidResponse'))
    fileAsset.value = { assetId: result.assetId, sizeBytes: result.sizeBytes, sha256: result.sha256 }
  } catch (error) {
    if (current() && seq === fileMetadataRequest) fileError.value = diagnosticText(error, t('common.loadingFailed'))
  } finally {
    if (current() && seq === fileMetadataRequest) { fileMetadataLoading.value = false; fileMetadataController = null }
  }
}
async function inspectPendingUpload(pending, current, signal) {
  fileBusy.value = 'reconciling'
  try {
    const result = await getEtlFileUpload(pending.key, { signal })
    if (!current()) return 'stale'
    acceptUpload(result, pending)
    return 'found'
  } catch (error) {
    if (current()) {
      fileError.value = diagnosticText(error, t('common.loadingFailed'))
      if (errorStatus(error) === 409) pendingUpload.value = Object.freeze({ ...pending, blocked: true })
    }
    // A 404 or failed read does not prove that the original POST cannot still commit.
    return [401, 403, 409].includes(errorStatus(error)) ? 'blocked' : 'unknown'
  }
}
async function submitFileUpload(pending, current, signal, retry = false) {
  fileBusy.value = 'uploading'
  try {
    const result = await uploadEtlFile(pending.file, pending.key, pending.sizeBytes, pending.sha256, { signal })
    if (current()) acceptUpload(result, pending)
  } catch (error) {
    if (!current()) return
    fileError.value = diagnosticText(error, t('common.operationFailed'))
    if (retry && [401, 403].includes(errorStatus(error))) return
    if (uncertainFailure(error) || errorStatus(error) === 409 || retry) {
      if (errorStatus(error) === 409) pendingUpload.value = Object.freeze({ ...pending, blocked: true })
      const diagnostic = fileError.value
      const outcome = await inspectPendingUpload(pendingUpload.value, current, signal)
      // A failed status lookup neither explains nor disproves the original timeout.
      if (outcome === 'unknown' && current() && diagnostic !== fileError.value
        && ([408, 504].includes(errorStatus(error)) || ['ECONNABORTED', 'ETIMEDOUT'].includes(error.code))) {
        fileError.value = `${diagnostic}\n${fileError.value}`
      }
    } else pendingUpload.value = null
  }
}
async function uploadFile() {
  if (!sessionReady() || (!isFileSource.value && !dagEnabled.value) || fileControlsLocked.value || !selectedFile.value) return
  const nodeId = dagEnabled.value ? dagUploadNodeId.value : ''
  if (dagEnabled.value && (!nodeId || !form.dag.definition.nodes.some(node => node.id === nodeId && node.kind === 'FILE_SOURCE'))) return
  const file = selectedFile.value
  if (!(file instanceof File) || file.size < 1 || file.size > maxFileBytes) { fileError.value = t('jobs.file.sizeInvalid'); return }
  const current = fileScope()
  const controller = new AbortController()
  fileController = controller
  fileBusy.value = 'hashing'
  fileError.value = fileNoticeKey.value = ''
  try {
    if (!globalThis.crypto?.subtle) throw new Error(t('jobs.file.cryptoUnavailable'))
    const buffer = await file.arrayBuffer()
    if (!current()) return
    const digest = await globalThis.crypto.subtle.digest('SHA-256', buffer)
    if (!current()) return
    const sha256 = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
    const pending = Object.freeze({ file, key: idempotencyKey(), sizeBytes: file.size, sha256, nodeId })
    pendingUpload.value = pending
    await submitFileUpload(pending, current, controller.signal)
  } catch (error) {
    if (current()) fileError.value = diagnosticText(error, t('common.operationFailed'))
  } finally {
    if (current()) { fileBusy.value = ''; fileController = null }
  }
}
async function reconcileUpload() {
  if (!sessionReady() || (!isFileSource.value && !dagEnabled.value) || editorLocked.value || fileBusy.value || !pendingUpload.value) return
  const current = fileScope()
  const controller = new AbortController()
  fileController = controller
  fileError.value = ''
  try { await inspectPendingUpload(pendingUpload.value, current, controller.signal) }
  finally { if (current()) { fileBusy.value = ''; fileController = null } }
}
async function retryUpload() {
  if (!sessionReady() || (!isFileSource.value && !dagEnabled.value) || editorLocked.value || fileBusy.value || !pendingUpload.value || pendingUpload.value.blocked) return
  const current = fileScope()
  const pending = pendingUpload.value
  const controller = new AbortController()
  fileController = controller
  fileError.value = ''
  try {
    // Reconcile first even on an explicit retry; a lost POST may have committed meanwhile.
    const outcome = await inspectPendingUpload(pending, current, controller.signal)
    if (outcome === 'unknown' && current() && pendingUpload.value === pending && !pending.blocked) await submitFileUpload(pending, current, controller.signal, true)
  } finally { if (current()) { fileBusy.value = ''; fileController = null } }
}
function clearSelection(side) {
  metadataRequest[side]++
  metadata[side].columns = []
  metadata[side].error = ''
  form.mappings = []
  if (side === 'source') form.source.whereCondition = ''
  validation.value = null
}
function resetResolvedDataSource(side) {
  resolveRequest[side]++
  resolvedDataSources[side] = null
  resolveLoading[side] = false
  resolveErrors[side] = ''
}
/** Switching modes drops the opposite key so an id and a name can never be submitted together. */
function changeBindingMode(side, mode) {
  if (editorLocked.value || !['source', 'sink'].includes(side) || !['ID', 'REF'].includes(mode)
    || form[side].bindingMode === mode || (side === 'source' && isExplicitSource.value)) return
  resetResolvedDataSource(side)
  clearSelection(side)
  form[side].bindingMode = mode
  if (mode === 'REF') form[side].dataSourceId = null
  else form[side].dataSourceRef = ''
  form[side].schema = form[side].table = ''
  metadata[side].schemas = metadata[side].tables = []
  metadata[side].error = ''
  validation.value = null
}
function setBindingRef(side, value) {
  if (editorLocked.value || !['source', 'sink'].includes(side) || form[side].bindingMode !== 'REF'
    || typeof value !== 'string' || value === form[side].dataSourceRef) return
  form[side].dataSourceRef = value
  resetResolvedDataSource(side)
  metadataRequest[side]++
  Object.assign(metadata[side], newMetadata())
  form[side].schema = form[side].table = ''
  form.mappings = []
  if (side === 'source') form.source.whereCondition = ''
  validation.value = null
}
/** Resolve a name inside this deployment and reuse the existing id-based metadata endpoints. */
async function resolveDataSource(side) {
  if (editorLocked.value || !userStore.canOperate || !sessionReady() || !['source', 'sink'].includes(side)
    || form[side].bindingMode !== 'REF' || (side === 'source' && isExplicitSource.value)) return
  const ref = form[side].dataSourceRef.trim()
  if (!ref) { resolveErrors[side] = t('jobs.binding.refRequired'); return }
  if (!validDataSourceRefText(ref)) { resolveErrors[side] = t('jobs.binding.refInvalid'); return }
  const current = currentScope()
  const seq = ++resolveRequest[side]
  const active = () => current() && seq === resolveRequest[side] && form[side].bindingMode === 'REF'
    && form[side].dataSourceRef.trim() === ref
  resolveLoading[side] = true
  resolveErrors[side] = ''
  try {
    const result = await resolveEtlDataSource(ref)
    if (!active()) return
    const dataSource = result?.dataSource
    if (result?.ref !== ref || !dataSource || !Number.isSafeInteger(dataSource.id) || dataSource.id < 1
      || typeof dataSource.name !== 'string' || !dataSource.name) throw new Error(t('jobs.invalidResponse'))
    resolvedDataSources[side] = { id: dataSource.id, name: dataSource.name,
      dbType: typeof dataSource.dbType === 'string' ? dataSource.dbType : '' }
    metadataRequest[side]++
    Object.assign(metadata[side], newMetadata())
    validation.value = null
    void loadMetadata(side)
  } catch (error) {
    if (!active()) return
    resolvedDataSources[side] = null
    metadataRequest[side]++
    Object.assign(metadata[side], newMetadata())
    // Never fabricate an id: the server diagnostic is the only evidence of a failed resolution.
    resolveErrors[side] = diagnosticText(error, t('common.operationFailed'))
  } finally {
    if (current() && seq === resolveRequest[side]) resolveLoading[side] = false
  }
}
function changeDataSource(side, value) {
  if (editorLocked.value || (side === 'source' && isExplicitSource.value) || form[side].bindingMode === 'REF'
    || value === form[side].dataSourceId) return
  clearSelection(side)
  form[side].dataSourceId = value || null
  form[side].schema = form[side].table = ''
  metadata[side].schemas = metadata[side].tables = []
  void loadMetadata(side)
}
function changeTableCreation(policy) {
  if (editorLocked.value || isFileSink.value || dagEnabled.value) return
  const hadPolicy = !!form.sink.tableCreation
  setTableCreation(form.sink, policy)
  if (hadPolicy !== !!policy) void loadMetadata('sink')
}
// A new table has no column catalogue. Preserve aliases and avoid issuing a
// request (or clearing a mapping) on each keystroke of the target name.
function typeTargetName(key, value) {
  if (editorLocked.value || !form.sink.tableCreation || value === form.sink[key]) return
  metadataRequest.sink++
  Object.assign(metadata.sink, { columns: [], loading: false, error: '' })
  if (key === 'schema') {
    form.sink.table = ''
    metadata.sink.tables = []
  }
  form.sink[key] = value
}
function changeSchema(side, value) {
  if (editorLocked.value || (side === 'source' && isExplicitSource.value) || value === form[side].schema) return
  clearSelection(side)
  form[side].schema = value || ''
  form[side].table = ''
  metadata[side].tables = []
  void loadMetadata(side)
}
function changeTable(side, value) {
  if (editorLocked.value || (side === 'source' && isExplicitSource.value) || value === form[side].table) return
  clearSelection(side)
  form[side].table = value || ''
  void loadMetadata(side)
}
function columnLabel(column) {
  return [column.columnName, column.typeName || column.dataType, column.primaryKey ? t('jobs.primaryKey') : ''].filter(value => value !== undefined && value !== '').join(' · ')
}
function columnUsed(index, key, name) { return key === 'target' && form.mappings.some((row, rowIndex) => rowIndex !== index && row.target === name) }
function addMapping() { if (!mappingLocked.value) form.mappings.push({ source: '', target: '' }) }
function removeMapping(index) { if (!editorLocked.value) form.mappings.splice(index, 1) }
function updateMapping(index, key, value) {
  if (mappingLocked.value || !form.mappings[index]) return
  if (key === 'target' && form.sink.tableCreation && typeof value === 'string') {
    form.mappings[index].target = value
    return
  }
  if (columnUsed(index, key, value)) return
  const candidates = key === 'source' ? sourceColumns.value : metadata.sink.columns
  if (isQuerySource.value && key === 'source' && typeof value === 'string' && value.trim()) {
    form.mappings[index][key] = value
    return
  }
  if (candidates.some(column => column.columnName === value)) form.mappings[index][key] = value
}

async function saveDraft() {
  if (editorLocked.value || fileDraftBlocked.value || !sessionReady()) return
  operationError.value = ''
  noticeMessage.value = null
  if (chainDraftError.value) { operationError.value = chainDraftError.value; return }
  if (!form.name.trim()) {
    operationError.value = t('jobs.nameRequired')
    void selectTab('settings')
    await nextTick()
    document.getElementById('flow-name')?.focus()
    return
  }
  if (httpDraftError.value || !draftBody.value) { operationError.value = httpDraftError.value || t('jobs.invalidResponse'); return }
  const body = immutableBody(draftBody.value)
  if (!flow.value) {
    try { pendingOperation.value = { kind: 'create', key: idempotencyKey(), body } }
    catch (error) { operationError.value = diagnosticText(error, t('common.operationFailed')); return }
    await submitPending()
    return
  }
  const current = currentScope()
  const id = flow.value.id
  const revision = flow.value.revision
  busy.value = 'save'
  try {
    const result = await saveFlowDraft(id, immutableBody({ expectedRevision: revision, ...body }))
    if (!current()) return
    assertFlow(result, id)
    applyFlow(result)
    noticeMessage.value = { key: 'common.saved' }
  } catch (error) {
    if (!current()) return
    operationError.value = diagnosticText(error, t('common.operationFailed'))
    conflict.value = errorStatus(error) === 409
    saveUnknown.value = uncertainFailure(error)
  } finally { if (current()) busy.value = '' }
}
async function preflight() {
  if (!canValidate.value || !sessionReady()) return
  if (httpPreflightError.value) { operationError.value = httpPreflightError.value; return }
  const current = currentScope()
  const revision = flow.value.revision
  const signature = fingerprint.value
  const edits = editRevision
  const id = flow.value.id
  busy.value = 'validate'
  operationError.value = ''
  noticeMessage.value = null
  validation.value = null
  try {
    const result = await validateFlow(id, revision, environment.value?.code || undefined)
    if (!current() || edits !== editRevision || signature !== fingerprint.value || revision !== flow.value?.revision) return
    if (result?.draftRevision !== revision || typeof result?.valid !== 'boolean') throw new Error(t('jobs.invalidResponse'))
    validation.value = { valid: result.valid, draftRevision: revision, fingerprint: signature, result }
  } catch (error) {
    if (!current()) return
    operationError.value = diagnosticText(error, t('common.operationFailed'))
    conflict.value = errorStatus(error) === 409
  } finally { if (current()) busy.value = '' }
}
async function publish() {
  if (!canPublish.value || !sessionReady()) return
  operationError.value = ''
  noticeMessage.value = null
  // The flag is only sent after an explicit acknowledgement of an INCOMPATIBLE schema verdict.
  const acknowledge = schemaDiffIncompatible.value && schemaDiffAcknowledge.value
  try { pendingOperation.value = { kind: 'publish', flowId: flow.value.id, key: idempotencyKey(), body: immutableBody({ expectedRevision: flow.value.revision, ...(environment.value?.code ? { environmentCode: environment.value.code } : {}), ...(acknowledge ? { acknowledgeIncompatible: true } : {}) }) } }
  catch (error) { operationError.value = diagnosticText(error, t('common.operationFailed')); return }
  await submitPending()
}
async function runVersion(version) {
  if (!canStartRun.value || !sessionReady() || typeof version?.id !== 'string'
    || (version.flowId && version.flowId !== flow.value.id)) return
  // The schema probe is an await, so guard re-entry: a second click during the read must not
  // submit a second run for the same or a different version.
  if (runProbePending.value) return
  operationError.value = ''
  noticeMessage.value = null
  // Capture the immutable identity BEFORE any await so a later selection change can never alter
  // the version this submission targets.
  const target = { id: version.id, versionNo: version.versionNo }
  const current = currentScope()
  runProbePending.value = true
  let schema
  try {
    schema = await versionParameterSchema(target.id)
  } finally {
    runProbePending.value = false
  }
  if (!current()) return
  if (schema === null) return
  if (schema.length) {
    openRunParameterDialog(target, schema)
    return
  }
  await startRunWithParameters(target, undefined)
}

/**
 * Declaration of one version. Uses an already-opened detail or the per-instance cache first; only
 * when neither knows the version does it read the published snapshot. Empty results are cached too,
 * so a version without parameters is read at most once. Returns null on failure: without the
 * declaration we cannot prove no parameters are required, so the submission is refused rather than
 * sent as a legacy body that the server would reject.
 */
async function versionParameterSchema(versionId) {
  if (details.versions?.id === versionId) {
    const loaded = details.versions?.snapshot?.definition?.parameters
    return Array.isArray(loaded) ? cloneJson(loaded) : []
  }
  if (parameterSchemas.has(versionId)) return cloneJson(parameterSchemas.get(versionId))
  try {
    const detail = await getFlowVersion(flow.value.id, versionId)
    const declared = detail?.snapshot?.definition?.parameters
    const schema = Array.isArray(declared) ? cloneJson(declared) : []
    parameterSchemas.set(versionId, schema)
    return cloneJson(schema)
  } catch (error) {
    operationError.value = diagnosticText(error, t('common.loadingFailed'))
    return null
  }
}

/** Remember the declaration whenever a version detail is opened, so the run button can reuse it. */
function rememberParameterSchema(version) {
  const declared = version?.snapshot?.definition?.parameters
  if (version?.id && Array.isArray(declared)) parameterSchemas.set(version.id, cloneJson(declared))
}

function openRunParameterDialog(version, schema) {
  // A declared default (including an explicit null or empty string) counts as explicit.
  const inputs = {}
  const explicit = {}
  for (const parameter of schema) {
    if (!Object.prototype.hasOwnProperty.call(parameter, 'default')) continue
    inputs[parameter.name] = parameter.default === null ? null : String(parameter.default)
    explicit[parameter.name] = true
  }
  runParameterDialog.version = version
  runParameterDialog.schema = schema
  runParameterDialog.inputs = inputs
  runParameterDialog.explicit = explicit
  runParameterDialog.open = true
}

function closeRunParameterDialog() {
  runParameterDialog.open = false
  runParameterDialog.version = null
  runParameterDialog.schema = []
  runParameterDialog.inputs = {}
  runParameterDialog.explicit = {}
}

function runParameterValue(parameter) {
  const raw = runParameterDialog.inputs[parameter.name]
  if (raw === null || raw === undefined) return ''
  return raw
}

function runBooleanPlaceholder(parameter) {
  if (parameter.default !== undefined) return `${t('jobs.runParameters.defaultValue')} (${parameter.default})`
  return parameter.required ? t('jobs.runParameters.required') : t('jobs.runParameters.optional')
}

function setRunParameterValue(parameter, value) {
  // Clearing a BOOLEAN removes the override. An empty text input still supplies a real string.
  const explicit = parameter.type !== 'BOOLEAN' || value !== ''
  runParameterDialog.inputs = { ...runParameterDialog.inputs, [parameter.name]: value }
  runParameterDialog.explicit = { ...runParameterDialog.explicit, [parameter.name]: explicit }
}

function runParameterOverrides() {
  const overrides = {}
  for (const parameter of runParameterDialog.schema) {
    if (!runParameterDialog.explicit[parameter.name]) continue
    const raw = runParameterDialog.inputs[parameter.name]
    if (parameter.type === 'BOOLEAN' && (raw === 'true' || raw === 'false')) {
      overrides[parameter.name] = raw === 'true'
    } else {
      overrides[parameter.name] = raw
    }
  }
  return overrides
}

const runParameterValidation = computed(() => validateRunParameters(runParameterDialog.schema, runParameterOverrides()))

function runParameterError(name) {
  const found = runParameterValidation.value.errors.find(item => item.name === name)
  return found ? found.code : ''
}

async function submitRunParameters() {
  if (!runParameterValidation.value.ok || !runParameterDialog.version) return
  const version = runParameterDialog.version
  const parameters = runParameterValidation.value.values
  closeRunParameterDialog()
  await startRunWithParameters(version, parameters)
}

async function startRunWithParameters(version, parameters) {
  operationError.value = ''
  noticeMessage.value = null
  try {
    const body = parameters ? { versionId: version.id, parameters } : { versionId: version.id }
    pendingOperation.value = { kind: 'run', flowId: flow.value.id, versionNo: version.versionNo,
      key: idempotencyKey(), body: immutableBody(body) }
    detailRequest.versions++; detailRequest.runs++
    detailLoading.versions = detailLoading.runs = false
  } catch (error) { operationError.value = diagnosticText(error, t('common.operationFailed')); return }
  await submitPending()
}

/**
 * Read-only projection of the parameters frozen on the run. Declaration order comes from the
 * published version schema; without one the keys fall back to name order. An empty string and a
 * null stay visually distinct.
 */
const resolvedRunParameters = computed(() => {
  const values = details.runs?.parameters
  if (!values || typeof values !== 'object' || Array.isArray(values)) return null
  const declared = details.versions?.snapshot?.definition?.parameters
  const order = Array.isArray(declared) ? declared.map(parameter => parameter.name) : []
  const names = Object.keys(values).sort((left, right) => {
    const a = order.indexOf(left)
    const b = order.indexOf(right)
    if (a < 0 && b < 0) return left.localeCompare(right)
    if (a < 0) return 1
    if (b < 0) return -1
    return a - b
  })
  const entries = names.map(name => {
    const value = values[name]
    const display = value === null ? 'null' : typeof value === 'boolean' ? String(value) : value === '' ? '""' : String(value)
    return { name, display }
  })
  return entries.length ? entries : null
})
function assertRun(result, id, flowId, versionId) {
  if (typeof result?.id !== 'string' || (id && result.id !== id) || result.flowId !== flowId
    || typeof result.status !== 'string' || (versionId && result.versionId !== versionId)) throw new Error(t('jobs.invalidResponse'))
}
function updateRunRow(result) {
  history.runs.records = history.runs.records.map(row => row.id === result.id ? cloneJson(result) : row)
}
async function refreshRuntimeRun() {
  if (!runtimeRun.value || runtimeRefreshing.value || !sessionReady()) return
  const current = currentScope()
  const seq = ++runtimeReadRequest
  const selected = runtimeRun.value
  const flowId = flow.value.id
  detailRequest.runs++
  detailLoading.runs = false
  runtimeRefreshing.value = true
  runtimeReconciled.value = false
  runtimeError.value = ''
  try {
    const result = await getEtlRun(selected.id)
    if (!current() || seq !== runtimeReadRequest || runtimeRun.value?.id !== selected.id) return
    assertRun(result, selected.id, flowId, selected.versionId)
    runtimeRun.value = cloneJson(result)
    runtimeReconciled.value = true
    clearArtifactState()
    if (!route.query?.run || route.query.run === result.id) details.runs = cloneJson(result)
    updateRunRow(result)
  } catch (error) {
    if (current() && seq === runtimeReadRequest) runtimeError.value = diagnosticText(error, t('common.loadingFailed'))
  } finally { if (current() && seq === runtimeReadRequest) runtimeRefreshing.value = false }
}
async function cancelRun(run) {
  if (runtimeActionLocked.value || !cancellableRun(run) || !sessionReady()) return
  const current = currentScope()
  const selected = immutableBody(run)
  const flowId = flow.value.id
  if (selected.flowId && selected.flowId !== flowId) return
  busy.value = 'cancel'
  cancelId.value = selected.id
  detailRequest.runs++
  detailLoading.runs = false
  operationError.value = ''
  noticeMessage.value = null
  clearArtifactState()
  runtimeRun.value = selected
  runtimeReconciled.value = false
  try {
    const result = await cancelEtlRun(selected.id)
    if (!current()) return
    assertRun(result, selected.id, flowId, selected.versionId)
    runtimeRun.value = cloneJson(result)
    runtimeReconciled.value = true
    updateRunRow(result)
    noticeMessage.value = { key: 'jobs.cancelResponse' }
  } catch (error) {
    if (!current()) return
    operationError.value = diagnosticText(error, t('common.operationFailed'))
    if (errorStatus(error) === 409) noticeMessage.value = { key: 'jobs.cancelConflict' }
  } finally {
    if (current()) {
      await refreshRuntimeRun()
      if (current()) {
        void loadHistory('runs')
        busy.value = cancelId.value = ''
      }
    }
  }
}
async function retryPending() {
  if (!pendingOperation.value || pendingOperation.value.blocked || busy.value || !userStore.canOperate || !sessionReady()) return
  await submitPending()
}
async function restoreVersion(version) {
  if (editorLocked.value || fileBusy.value || pendingUpload.value || selectedFile.value || !flow.value || !sessionReady()
    || typeof version?.id !== 'string' || version.flowId !== flow.value.id) return
  const current = currentScope()
  try {
    await ElMessageBox.confirm(t('jobs.lifecycle.restoreConfirm', { version: version.versionNo }), t('jobs.lifecycle.restore'),
      { confirmButtonText: t('jobs.lifecycle.restore'), cancelButtonText: t('common.cancel'), type: 'warning' })
  } catch { return }
  if (!current() || editorLocked.value) return
  pendingOperation.value = { kind: 'restore', flowId: flow.value.id, versionId: version.id, key: idempotencyKey(),
    body: immutableBody({ expectedRevision: flow.value.revision }) }
  await submitPending()
}
async function submitPending() {
  const pending = pendingOperation.value
  if (!pending || pending.blocked || busy.value || !userStore.canOperate || !sessionReady()) return
  const current = currentScope()
  busy.value = pending.kind
  operationError.value = ''
  noticeMessage.value = null
  try {
    const result = pending.kind === 'create'
      ? await createFlow(pending.body, pending.key)
      : pending.kind === 'publish' ? await publishFlow(pending.flowId, pending.body, pending.key)
        : pending.kind === 'restore' ? await restoreFlowVersion(pending.flowId, pending.versionId, pending.body, pending.key)
          : await startFlowRun(pending.flowId, pending.body, pending.key)
    if (!current() || pending !== pendingOperation.value) return
    if (pending.kind === 'create') {
      assertFlow(result)
      applyFlow(result)
      pendingOperation.value = null
      busy.value = ''
      await router.replace({ name: 'FlowDesigner', params: { id: result.id } })
    } else if (pending.kind === 'publish') {
      if (typeof result?.id !== 'string' || result.flowId !== pending.flowId || result.draftRevision !== pending.body.expectedRevision) throw new Error(t('jobs.invalidResponse'))
      pendingOperation.value = null
      noticeMessage.value = { key: 'jobs.published', params: { version: result.versionNo } }
      void selectTab('versions')
      void loadHistory('versions', 1)
    } else if (pending.kind === 'restore') {
      assertFlow(result)
      if (result.id !== pending.flowId || result.revision !== pending.body.expectedRevision + 1) throw new Error(t('jobs.invalidResponse'))
      // POST retries return the original acceptance. Read the current draft before unlocking editing.
      const latest = await getFlow(pending.flowId)
      if (!current() || pending !== pendingOperation.value) return
      assertFlow(latest, pending.flowId)
      if (latest.revision < result.revision) throw new Error(t('jobs.invalidResponse'))
      invalidateFileWork(true)
      for (const side of ['source', 'sink']) { metadataRequest[side]++; Object.assign(metadata[side], newMetadata()) }
      applyFlow(latest)
      pendingOperation.value = null
      validation.value = null
      noticeMessage.value = { key: 'jobs.lifecycle.restored' }
      if (supported.value && userStore.canOperate) {
        if (isFileSource.value && !dagEnabled.value) void loadFileAsset()
        else if (!isHttpSource.value && !isQuerySource.value) void loadMetadata('source')
        if (!isFileSink.value && !isQuerySource.value) void loadMetadata('sink')
        if (!isFileSink.value || form.sourceKind === 'JDBC_SOURCE') void loadSources()
      }
    } else {
      assertRun(result, null, pending.flowId, pending.body.versionId)
      clearArtifactState()
      runtimeRun.value = cloneJson(result)
      runtimeReconciled.value = false
      pendingOperation.value = null
      noticeMessage.value = { key: 'jobs.runAccepted', params: { id: result.id, version: pending.versionNo } }
      void selectTab('runs')
      void loadHistory('runs', 1)
      // Idempotent POST replays are frozen acceptances; only GET is current evidence.
      await refreshRuntimeRun()
    }
  } catch (error) {
    if (!current() || pending !== pendingOperation.value) return
    operationError.value = diagnosticText(error, t('common.operationFailed'))
    if (pending.kind === 'run' && errorStatus(error) === 409) {
      pendingOperation.value = { ...pending, blocked: true }
    } else if (!uncertainFailure(error)) {
      pendingOperation.value = null
      conflict.value = pending.kind !== 'run' && errorStatus(error) === 409
    }
  } finally { if (current()) busy.value = '' }
}

async function loadHistory(kind, page = history[kind].page) {
  if (!flow.value || !sessionReady()) return
  const current = currentScope()
  const seq = ++historyRequest[kind]
  const id = flow.value.id
  const state = history[kind]
  state.page = page
  state.loading = true
  state.error = ''
  state.records = []
  state.total = 0
  if (kind === 'versions') void loadReleases(1)
  try {
    const result = await (kind === 'versions' ? getFlowVersions : getFlowRuns)(id, { page, pageSize: 20 })
    if (!current() || seq !== historyRequest[kind] || flow.value?.id !== id) return
    if (!Array.isArray(result?.records) || !Number.isInteger(result.total) || result.total < 0) throw new Error(t('jobs.invalidResponse'))
    state.records = result.records
    state.total = result.total
  } catch (error) {
    if (current() && seq === historyRequest[kind]) state.error = diagnosticText(error, t('common.loadingFailed'))
  } finally { if (current() && seq === historyRequest[kind]) state.loading = false }
}

async function loadReleases(page = releaseHistory.page) {
  if (!flow.value || !sessionReady()) return
  const current = currentScope()
  const seq = ++releaseRequest
  const id = flow.value.id
  releaseHistory.page = page
  releaseHistory.loading = true
  releaseHistory.error = ''
  try {
    const result = await getFlowReleases(id, { page, pageSize: 20 })
    if (!current() || seq !== releaseRequest || flow.value?.id !== id) return
    if (!Array.isArray(result?.records) || !Number.isInteger(result.total) || result.total < 0) throw new Error(t('jobs.invalidResponse'))
    releaseHistory.records = result.records
    releaseHistory.total = result.total
    releaseHistory.currentReleaseId = typeof result.currentReleaseId === 'string' ? result.currentReleaseId : null
  } catch (error) {
    if (current() && seq === releaseRequest) releaseHistory.error = releaseFailure(error, t('jobs.release.loadFailed'))
  } finally { if (current() && seq === releaseRequest) releaseHistory.loading = false }
}

function releaseFailure(error, fallback) {
  const messageKey = error?.messageKey || error?.payload?.messageKey || error?.response?.data?.messageKey
  const code = typeof messageKey === 'string' ? messageKey.split('.').pop() : ''
  const key = `jobs.release.codes.${code}`
  return code && te(key) ? t(key) : diagnosticText(error, fallback)
}

function releaseActionLabel(action) {
  const key = `jobs.release.actions.${action}`
  return te(key) ? t(key) : (action || '—')
}

function releaseSourceText(row) {
  const kindKey = `jobs.release.sourceKinds.${row?.sourceKind}`
  const parts = [row?.sourceKind ? (te(kindKey) ? t(kindKey) : row.sourceKind) : '—']
  if (row?.sourceRef) parts.push(row.sourceRef)
  if (row?.sourceCommit) parts.push(shortHash(row.sourceCommit))
  if (!row?.sourceRef && !row?.sourceCommit && row?.sourceExportHash) parts.push(shortHash(row.sourceExportHash))
  return parts.join(' · ')
}

async function releaseVersion(version) {
  if (!userStore.canOperate || !sessionReady() || !flow.value || releaseBusy.value) return
  if (typeof version?.id !== 'string' || (version.flowId && version.flowId !== flow.value.id)) return
  let key
  try { key = idempotencyKey() } catch (error) { operationError.value = diagnosticText(error, t('common.operationFailed')); return }
  const current = currentScope()
  const flowId = flow.value.id
  const revision = flow.value.revision
  releaseBusy.value = 'release'
  releaseHistory.error = ''
  try {
    await createFlowRelease(flowId, { expectedRevision: revision, versionId: version.id, source: { kind: 'MANUAL' } }, key)
    if (!current()) return
    noticeMessage.value = { key: 'jobs.release.releaseSuccess', params: { version: version.versionNo } }
    await loadReleases(1)
  } catch (error) {
    if (current()) releaseHistory.error = releaseFailure(error, t('jobs.release.actionFailed'))
  } finally { if (current()) releaseBusy.value = '' }
}

async function rollbackRelease(row) {
  if (!userStore.canOperate || !sessionReady() || !flow.value || releaseBusy.value) return
  if (!row || row.action !== 'RELEASE' || typeof row.id !== 'string') return
  const current = currentScope()
  try {
    await ElMessageBox.confirm(t('jobs.release.rollbackConfirm', { release: row.releaseNo, version: row.versionNo }), t('jobs.release.rollback'),
      { confirmButtonText: t('jobs.release.rollback'), cancelButtonText: t('common.cancel'), type: 'warning' })
  } catch { return }
  if (!current()) return
  let key
  try { key = idempotencyKey() } catch (error) { operationError.value = diagnosticText(error, t('common.operationFailed')); return }
  const flowId = flow.value.id
  const revision = flow.value.revision
  releaseBusy.value = 'rollback'
  rollbackReleaseId.value = row.id
  releaseHistory.error = ''
  try {
    await rollbackFlowRelease(flowId, row.id, { expectedRevision: revision }, key)
    if (!current()) return
    noticeMessage.value = { key: 'jobs.release.rollbackSuccess', params: { release: row.releaseNo } }
    await loadReleases(1)
  } catch (error) {
    if (current()) releaseHistory.error = releaseFailure(error, t('jobs.release.actionFailed'))
  } finally { if (current()) { releaseBusy.value = ''; rollbackReleaseId.value = '' } }
}
function schemaVerdictLabel(verdict) {
  if (verdict === 'INCOMPATIBLE') return t('jobs.lifecycle.schemaDiffIncompatible')
  if (verdict === 'REVIEW_REQUIRED') return t('jobs.lifecycle.schemaDiffReview')
  return t('jobs.lifecycle.schemaDiffCompatible')
}
function schemaSeverityLabel(severity) {
  return schemaVerdictLabel(severity)
}
function clearSchemaDiff() {
  schemaDiffRequest++
  Object.assign(schemaDiffPanel, newSchemaDiff())
  schemaDiffAcknowledge.value = false
}
/**
 * Read-only schema diff for the current draft. The baseline is the flow's latest published version,
 * which is exactly what the publish transaction compares against, so the verdict shown here is the
 * verdict a publication would decide. Nothing is persisted by this call.
 */
async function loadSchemaDiff() {
  if (!flow.value || !supported.value || !sessionReady()) { clearSchemaDiff(); return }
  const current = currentScope()
  const seq = ++schemaDiffRequest
  const flowId = flow.value.id
  const revision = flow.value.revision
  schemaDiffPanel.revision = revision
  schemaDiffPanel.loading = true
  schemaDiffPanel.error = ''
  try {
    const result = await diffFlowSchema(flowId, { expectedRevision: revision, limit: 200 })
    if (!current() || seq !== schemaDiffRequest) return
    if (!result || typeof result.verdict !== 'string' || !Array.isArray(result.changes)) {
      throw new Error(t('jobs.invalidResponse'))
    }
    schemaDiffPanel.result = cloneJson(result)
  } catch (error) {
    if (current() && seq === schemaDiffRequest) {
      // An unsupported or unbuildable draft simply has no diff to show; the error stays visible.
      schemaDiffPanel.result = null
      schemaDiffPanel.error = diagnosticText(error, t('common.operationFailed'))
    }
  } finally {
    if (current() && seq === schemaDiffRequest) schemaDiffPanel.loading = false
  }
}
function clearVersionRevalidation() {
  versionRevalidationRequest++
  versionRevalidation.versionId = ''
  versionRevalidation.loading = false
  versionRevalidation.error = ''
  versionRevalidation.result = null
}
/** Read-only revalidation: the version row is never modified, drift is only surfaced. */
async function revalidateVersion(version) {
  if (!userStore.canOperate || !sessionReady() || !flow.value || editorLocked.value || versionRevalidation.loading
    || typeof version?.id !== 'string' || (version.flowId && version.flowId !== flow.value.id)) return
  const current = currentScope()
  const flowId = flow.value.id
  const versionId = version.id
  const seq = ++versionRevalidationRequest
  versionRevalidation.versionId = versionId
  versionRevalidation.loading = true
  versionRevalidation.error = ''
  versionRevalidation.result = null
  try {
    const result = await validateFlowVersion(flowId, versionId, environment.value?.code)
    if (!current() || seq !== versionRevalidationRequest || details.versions?.id !== versionId) return
    if (result?.versionId !== versionId || typeof result?.valid !== 'boolean') throw new Error(t('jobs.invalidResponse'))
    versionRevalidation.result = cloneJson(result)
    if (result.valid !== true) versionRevalidation.error = typeof result.code === 'string' ? result.code : t('jobs.binding.revalidateInvalid')
  } catch (error) {
    if (current() && seq === versionRevalidationRequest) versionRevalidation.error = diagnosticText(error, t('common.operationFailed'))
  } finally {
    if (current() && seq === versionRevalidationRequest) versionRevalidation.loading = false
  }
}
async function loadDetail(kind, id) {
  if (!flow.value || !sessionReady() || detailSelectionLocked.value) return
  clearArtifactState()
  if (kind === 'versions') clearVersionRevalidation()
  const current = currentScope()
  const seq = ++detailRequest[kind]
  const flowId = flow.value.id
  detailLoading[kind] = true
  detailErrors[kind] = ''
  details[kind] = null
  try {
    const result = await (kind === 'versions' ? getFlowVersion(flowId, id) : getEtlRun(id))
    if (!current() || seq !== detailRequest[kind]) return
    if (result?.id !== id || (result.flowId && result.flowId !== flowId)) throw new Error(t('jobs.invalidResponse'))
    if (kind === 'runs') assertRun(result, id, flowId, runtimeRun.value?.id === id ? runtimeRun.value.versionId : null)
    details[kind] = result
    if (kind === 'versions') {
      rememberParameterSchema(result)
      void loadSchemaDiff()
    }
    if (kind === 'runs') {
      updateRunRow(result)
      if (runtimeRun.value?.id === id) {
        runtimeRun.value = cloneJson(result)
        runtimeReconciled.value = true
        runtimeError.value = ''
      }
    }
  } catch (error) {
    if (current() && seq === detailRequest[kind]) detailErrors[kind] = diagnosticText(error, t('common.loadingFailed'))
  } finally { if (current() && seq === detailRequest[kind]) detailLoading[kind] = false }
}
function statusLabel(status) { return te(`jobs.status.${status}`) ? t(`jobs.status.${status}`) : (status || t('common.unknown')) }
function statusType(status) { return status === 'SUCCEEDED' ? 'success' : status === 'FAILED' ? 'danger' : uncertainRunStatuses.has(status) ? 'warning' : 'info' }
async function confirmDiscard() {
  try {
    await ElMessageBox.confirm(t(pendingOperation.value || busy.value || saveUnknown.value || pendingUpload.value || fileBusy.value || (runtimeRun.value && !runtimeReconciled.value) ? 'jobs.leaveUncertain' : 'jobs.leaveUnsaved'), t('jobs.leaveTitle'), { confirmButtonText: t('jobs.leave'), cancelButtonText: t('common.cancel'), type: 'warning' })
    return true
  } catch { return false }
}
async function reloadDraft() {
  if (busy.value || !flow.value) return
  if (!await leaveGuard()) return
  await initialize()
}
function leaveGuard() {
  if (!sessionReady() || (!dirty.value && dagInputValid.value && !pendingOperation.value && !busy.value && !saveUnknown.value && !selectedFile.value && !pendingUpload.value && !fileBusy.value && (!runtimeRun.value || runtimeReconciled.value))) return true
  return confirmDiscard()
}
function beforeUnload(event) {
  if (sessionReady() && (dirty.value || !dagInputValid.value || pendingOperation.value || busy.value || saveUnknown.value || selectedFile.value || pendingUpload.value || fileBusy.value || (runtimeRun.value && !runtimeReconciled.value))) { event.preventDefault(); event.returnValue = '' }
}
function handleKeydown(event) {
  if (!(event.ctrlKey || event.metaKey) || String(event.key || '').toLowerCase() !== 's') return
  event.preventDefault()
  if (!userStore.canOperate || !loaded.value || !supported.value) return
  if (assetCatalogVisible.value || editorLocked.value || fileDraftBlocked.value || !!chainDraftError.value) return
  void saveDraft()
}
function chooseStart(id) {
  if (activeStart.value === id || !workflowStarts.includes(id)) return
  return replaceNewDraft(buildFlowStart(id), id)
}
function applyFlowTemplate(templateId) {
  return replaceNewDraft(buildFlowTemplate(templateId, t))
}
async function replaceNewDraft(draft, start = '') {
  if (!draft || startLocked.value || !sessionReady()) return
  const current = currentScope()
  const revision = editRevision
  // Invalid text in the child may never reach the model. A missing key in an untouched
  // JOIN starter is not such an edit: the initial definition itself is already incomplete.
  if (startShape() !== initialShape || dagPendingInput.value || chainDraftError.value || (!start && (form.name || form.description))) {
    try {
      await ElMessageBox.confirm(t(start ? 'dfDagEntry.replaceGraph' : 'dfDagEntry.replaceTemplate'), t('dfDagEntry.replaceTitle'), {
        type: 'warning', confirmButtonText: t('dfDagEntry.replace'), cancelButtonText: t('common.cancel')
      })
    } catch { return }
    if (!current() || editRevision !== revision || startLocked.value) return
  }
  if (start) {
    draft.name = form.name
    draft.description = form.description
  }
  aiOriginal.value = null
  installGraphDraft(draft, start)
  if (!start) noticeMessage.value = { key: 'jobs.templates.applied', params: { name: draft.name } }
}
function installGraphDraft(draft, start) {
  invalidateFileWork(true)
  for (const side of ['source', 'sink']) {
    metadataRequest[side]++
    Object.assign(metadata[side], newMetadata())
    resetResolvedDataSource(side)
  }
  Object.keys(predicateJsonDrafts).forEach(key => { delete predicateJsonDrafts[key] })
  Object.keys(qualityLimitDrafts).forEach(key => { delete qualityLimitDrafts[key] })
  queryParameterError.value = ''
  operationError.value = ''
  linearDialogOpen.value = false
  selectedStage.value = 'source'
  dagInputValid.value = true
  dagPendingInput.value = false
  dagEditorKey.value++
  Object.assign(form, draft)
  activeStart.value = start
  initialDagSelection.value = draft.dag.definition?.nodes.find(node =>
    (start === 'join' && node.kind === 'JOIN') || (start === 'route' && node.kind === 'ROUTE'))?.id || ''
  initialShape = start ? startShape() : ''
  if (activeTab.value !== 'design') void selectTab('design')
}

// Keep the original editor model in this component only, never on the bridge or on disk.
// An invalid child input has no lossless model equivalent, so it cannot be replaced.
const canFillAi = computed(() => !editorLocked.value && !fileBusy.value && !pendingUpload.value
  && !selectedFile.value && !dagPendingInput.value && !queryParameterError.value && !chainDraftError.value
  && !linearDialogOpen.value && !assetCatalogVisible.value && !runParameterDialog.open && !runtimeRefreshing.value)
function aiPageSnapshot() {
  const current = flow.value
  const run = activeTab.value === 'runs' && userStore.canOperate && details.runs?.flowId === current?.id ? details.runs : null
  const stamp = JSON.stringify([epoch, editRevision, userStore.sessionRevision, userStore.userInfo?.id, userStore.userRole,
    route.name, route.params.id, activeTab.value, current?.revision, environment.value?.code, canFillAi.value,
    run?.id, run?.executionGeneration, run?.status, dagEditorKey.value])
  return {
    stamp, canApply: canFillAi.value && sessionReady() && (aiOriginal.value?.depth ?? 0) < 10,
    ...(current ? { flowId: current.id, revision: current.revision } : {}),
    ...(run?.id && run.executionGeneration > 0 ? { runId: run.id, generation: run.executionGeneration } : {})
  }
}
function applyAiWorkflow(proposal, stamp) {
  if (disposed || !sessionReady() || !canFillAi.value || proposal?.type !== 'WORKFLOW' || aiPageSnapshot().stamp !== stamp) return false
  const graph = proposal.definition
  if (!canEditDefinition(graph) || graph.protocolVersion !== 2 || graph.parameters?.length) return false
  const allowed = ['JDBC_SOURCE', 'JDBC_SINK', 'JOIN', 'UNION_ALL', 'MAP', 'ROUTE']
  // EtlChainContract.sinkDefaults normalizes each target before the proposal crosses the wire.
  const defaults = { batchSize: 200, maxRows: 10000, timeoutSeconds: 300, maxValueBytes: 65536, writeMode: 'INSERT' }
  for (const { kind, config } of graph.nodes) {
    if (!allowed.includes(kind) || !config || 'tableCreation' in config || 'dataSourceId' in config) return false
    if (!kind.startsWith('JDBC_')) continue
    if (!unboundAiRef(config.dataSourceRef)) return false
    for (const [key, value] of Object.entries(config)) {
      if (['dataSourceRef', 'schema', 'table'].includes(key)) continue
      if (kind !== 'JDBC_SINK' || !Object.hasOwn(defaults, key) || value !== defaults[key]) return false
    }
  }
  const draft = readDraft({ name: form.name, description: form.description, definition: graph })
  if (!draft.dag.enabled || aiPageSnapshot().stamp !== stamp) return false
  // Keep every unsaved predecessor. Refuse further fills instead of silently evicting a draft.
  const previous = aiOriginal.value
  if ((previous?.depth ?? 0) >= 10) return false
  const original = { draft: cloneJson(form), start: activeStart.value, initialShape, current: currentScope(),
    previous, depth: (previous?.depth ?? 0) + 1 }
  installGraphDraft(draft, '')
  aiOriginal.value = { ...original, installedShape: stringifyEtlJson(form) }
  noticeMessage.value = { key: 'dfAi.workflowApplied' }
  return true
}
async function restoreBeforeAi() {
  const original = aiOriginal.value
  if (!original?.current() || !canFillAi.value) return
  const stamp = aiPageSnapshot().stamp
  if (original.installedShape !== stringifyEtlJson(form)) {
    try { await ElMessageBox.confirm(t('dfAi.undoConfirm'), t('dfAi.undoWorkflow'), { type: 'warning' }) } catch { return }
    if (original !== aiOriginal.value || !original.current() || stamp !== aiPageSnapshot().stamp || !canFillAi.value) return
  }
  aiOriginal.value = original.previous
  installGraphDraft(original.draft, original.start)
  initialShape = original.initialShape
  if (!dagEnabled.value && !isQuerySource.value) {
    if (!isExplicitSource.value) void loadMetadata('source')
    if (!isFileSink.value) void loadMetadata('sink')
  }
}
let unregisterAi
onMounted(() => {
  unregisterAi = registerAiPage({ snapshot: aiPageSnapshot, apply: applyAiWorkflow })
})
onBeforeUnmount(() => { unregisterAi?.(); aiOriginal.value = null })

async function checkDraftContract() {
  if (busy.value || editorLocked.value || fileDraftBlocked.value || !!chainDraftError.value) return
  busy.value = 'draftCheck'
  operationError.value = ''
  try {
    const payload = draftPayload(form)
    const result = await validateDraftDefinition(payload.definition)
    const data = result?.data ?? result
    if (data?.valid) {
      noticeMessage.value = {
        key: 'jobs.draftDiagnostics.valid',
        params: {
          mode: data.mode || '-',
          version: data.protocolVersion ?? '-',
          nodes: data.nodeCount ?? 0,
          edges: data.edgeCount ?? 0
        }
      }
    } else {
      operationError.value = t('jobs.draftDiagnostics.invalid', { code: data?.errorCode || 'UNKNOWN' })
    }
  } catch (err) {
    operationError.value = diagnosticText(err, t('common.operationFailed'))
  } finally {
    busy.value = ''
  }
}
watch(form, () => {
  if (hydrating) return
  editRevision++
  validation.value = null
  noticeMessage.value = null
}, { deep: true, flush: 'sync' })
watch(() => artifactRunKey(details.runs), clearArtifactState, { flush: 'sync' })
// Selection belongs to the workspace. Reordering or switching tabs must not mutate the definition.
watch(visibleStages, values => {
  if (!values.includes(selectedStage.value)) {
    linearDialogOpen.value = false
    selectedStage.value = values[0] || 'source'
  }
}, { flush: 'sync' })
watch([activeTab, dagEnabled, loaded], ([tab, dag, ready]) => {
  if (tab !== 'design' || dag || !ready) linearDialogOpen.value = false
}, { flush: 'sync' })
watch(() => [route.query?.tab, route.query?.run], () => {
  activeTab.value = routeTab(supported.value)
  void loadLinkedRun()
})
watch(detailSelectionLocked, locked => {
  if (!locked && route.query?.run && details.runs?.id !== route.query.run) void loadLinkedRun()
})
// Query-only navigation replaces route.params too. Compare the actual scope values
// so switching workspace tabs retains mounted inputs, pending uploads and focus.
watch([() => route.params.id, () => route.name, () => userStore.sessionRevision, () => userStore.isIdentityReady, () => userStore.userRole], initialize, { immediate: true })
onBeforeRouteLeave(leaveGuard)
onBeforeRouteUpdate((to, from) => {
  if (to && from && to.name === from.name && to.params?.id === from.params?.id) return true
  return leaveGuard()
})
window.addEventListener('beforeunload', beforeUnload)
window.addEventListener('keydown', handleKeydown)
onBeforeUnmount(() => { disposed = true; epoch++; clearArtifactState(); invalidateFileWork(true); window.removeEventListener('beforeunload', beforeUnload); window.removeEventListener('keydown', handleKeydown) })
</script>

<style scoped>
/* The editor keeps one mounted form so tab and node changes retain pending input. */
.flow-designer { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; min-width: 0; width: 100%; }
.designer-heading, .history-heading { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; }
.designer-heading { position: sticky; top: -16px; z-index: 10; min-height: 54px; padding: 6px 0; gap: 6px 12px; background: var(--workbench-page); border-bottom: 1px solid var(--workbench-border); }
.designer-identity { min-width: 0; flex: 1 1 200px; }
h1 { margin: 0; font-size: 18px; line-height: 1.35; overflow-wrap: anywhere; }
h2 { font-size: var(--workbench-font-section); display: flex; gap: 8px; align-items: baseline; flex-wrap: wrap; }
h2 code { color: var(--workbench-text-muted); font-size: var(--workbench-font-meta); font-weight: 400; }
.field-hint { color: var(--workbench-text-muted); margin-top: 8px; overflow-wrap: anywhere; line-height: 1.6; font-size: 12px; }
.designer-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.designer-actions :deep(.el-button) { padding-inline: 12px; }
.designer-actions :deep(.el-button + .el-button) { margin-left: 0; }
.template-option { display: flex; flex-direction: column; gap: 2px; line-height: 1.35; padding: 2px 0; }
.template-desc { font-size: 12px; color: var(--workbench-text-muted); }
.draft-state { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-top: 4px; color: var(--workbench-text-muted); font-size: 12px; font-variant-numeric: tabular-nums; }
.environment-badge { padding: 1px 8px; border: 1px solid var(--workbench-border); border-radius: 999px; background: var(--workbench-panel-muted); color: var(--workbench-text-regular); overflow-wrap: anywhere; }
.environment-error { color: var(--el-color-danger); overflow-wrap: anywhere; }
.workspace-tabs { display: flex; gap: 24px; min-width: 0; overflow-x: auto; border-bottom: 1px solid var(--workbench-border); }
.workspace-tabs button { flex-shrink: 0; padding: 7px 2px; background: transparent; color: var(--workbench-text-muted); border: 0; border-bottom: 2px solid transparent; cursor: pointer; }
.workspace-tabs button[aria-selected="true"] { border-bottom-color: var(--workbench-accent); color: var(--workbench-accent); font-weight: 600; }
.workspace-tabs button:disabled { opacity: .5; cursor: default; }
.workspace-tabs button:focus-visible { outline-offset: -3px; }
.flow-designer > .el-form { display: block; width: 100%; min-width: 0; }
.workflow-start { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; margin-bottom: 6px; padding: 6px 10px; border: 1px solid var(--workbench-border); background: var(--workbench-panel); border-radius: 6px; }
.workflow-name { display: flex; align-items: center; gap: 8px; flex: 1 1 246px; min-width: 0; white-space: nowrap; }
.workflow-name :deep(.el-input) { min-width: 0; }
.workflow-options { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.workflow-options > span { color: var(--workbench-text-muted); font-size: 13px; }
.workflow-options button { cursor: pointer; border: 1px solid var(--workbench-control-border); border-radius: 5px; padding: 6px 10px; font: inherit; font-size: 13px; color: var(--workbench-text); background: var(--workbench-panel); }
.workflow-options button:hover:not(:disabled), .workflow-options button[aria-pressed="true"] { border-color: var(--workbench-accent); background: var(--workbench-accent-soft); color: var(--workbench-accent); }
.workflow-options button[aria-pressed="true"] { font-weight: 600; }
.workflow-options button:focus-visible { outline: 2px solid var(--workbench-accent); outline-offset: 2px; }
.workflow-options button:disabled { opacity: .6; cursor: not-allowed; }
.workflow-help[open] { flex-basis: 100%; }
.workflow-help summary, .pipeline-index summary { cursor: pointer; color: var(--workbench-text-muted); font-size: 13px; padding-block: 5px; }
.workflow-hint { flex-basis: 100%; margin: 0; color: var(--workbench-text-regular); font-size: 13px; line-height: 1.5; overflow-wrap: anywhere; }
.flow-designer :deep(.el-card) { border-radius: 6px; }
.flow-designer :deep(.el-card__header) { padding: 12px 16px; background: var(--workbench-panel); }
.capability-help { margin-top: 16px; padding: 12px 16px; border: 1px solid var(--workbench-border); border-radius: 6px; }
.node-help, .execution-limits { margin-block: 12px; }
.node-help summary, .execution-limits summary { color: var(--workbench-text-muted); font-size: 12px; cursor: pointer; }
.execution-limits[open] { padding-bottom: 8px; border-bottom: 1px solid var(--workbench-border); }
.output-fields { width: 100%; border-collapse: collapse; font-size: 12px; text-align: start; }
.output-fields th, .output-fields td { padding: 8px; border-bottom: 1px solid var(--workbench-border); overflow-wrap: anywhere; }
.output-fields th { color: var(--workbench-text-muted); font-weight: 500; }
.run-steps { margin-block: 20px; }
.draft-basics { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; max-width: 760px; }
.draft-basics :deep(.el-form-item) { margin-bottom: 0; }
.design-panel, .pipeline-workspace, .pipeline-canvas { min-width: 0; width: 100%; }
.canvas-toolbar, .linear-issue { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; padding-block: 2px 8px; }
.canvas-toolbar h2 { margin: 0; font-size: 14px; overflow-wrap: anywhere; }
.canvas-tip { flex: 1 1 175px; color: var(--workbench-text-muted); font-size: 12px; }
.configure-node, .linear-issue button, .pipeline-index button { cursor: pointer; border-radius: 5px; border: 1px solid var(--workbench-control-border); font: inherit; font-size: 14px; padding: 6px 12px; background: var(--workbench-panel); color: var(--workbench-text); }
.configure-node { border-color: var(--workbench-accent); background: var(--workbench-accent); color: var(--workbench-on-accent); font-weight: 600; min-height: 32px; }
.configure-node:hover { box-shadow: 0 0 0 2px var(--workbench-accent-soft); }
.linear-issue { color: var(--workbench-text-regular); font-size: 13px; overflow-wrap: anywhere; }
.linear-issue button, .pipeline-index button[aria-pressed="true"] { border-color: var(--workbench-accent); background: var(--workbench-accent-soft); color: var(--workbench-accent); }
.pipeline-index { margin-top: 6px; }
.pipeline-index ol { display: flex; flex-wrap: wrap; list-style: none; padding: 0; margin: 2px 0 8px; gap: 6px; }
.pipeline-index button { text-align: start; overflow-wrap: anywhere; }
.pipeline-canvas button:focus-visible, .pipeline-index summary:focus-visible, .workflow-help summary:focus-visible { outline: 2px solid var(--workbench-accent); outline-offset: 2px; }
.pipeline-stages { list-style: none; padding: 0; margin: 0; min-width: 0; }
.pipeline-stage { min-width: 0; list-style: none; }
.pipeline-stage > :deep(.el-card) { border: 0; }
.pipeline-stage > :deep(.el-card > .el-card__body) { padding: 0; }
.run-summary { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 16px; padding: 16px; margin-top: 12px; background: var(--workbench-panel-muted); border: 1px solid var(--workbench-border); border-radius: 5px; }
.run-summary dt { color: var(--workbench-text-muted); font-size: 12px; }
.table-preparation { margin-block: 14px; overflow-wrap: anywhere; }
.table-preparation p { margin-block: 6px; color: var(--workbench-text-muted); }
.table-preparation ul { padding-inline-start: 20px; line-height: 1.65; }
.table-preparation code { margin-inline-end: 12px; }
.table-preparation strong { color: var(--el-color-danger); }
.run-summary dd { margin-top: 5px; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
.technical-details { margin-top: 16px; }
.endpoint-grid, .budget-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--workbench-space-2); }
.budget-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); margin-top: var(--workbench-space-2); }
.mapping-row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto; align-items: center; gap: var(--workbench-space-2); margin-top: var(--workbench-space-2); }
.number-rule-row { grid-template-columns: minmax(0, 1fr) auto; align-items: end; }
.number-rule-fields { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--workbench-space-2); min-width: 0; }
.number-rule-fields-unary { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.number-rule-fields :deep(.el-form-item) { margin-bottom: 0; }
.number-rule-row > .el-button { align-self: end; }
.text-rule-row { grid-template-columns: minmax(0, 1fr) auto; align-items: end; }
.text-rule-fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--workbench-space-2); min-width: 0; }
.text-rule-fields :deep(.el-form-item) { margin-bottom: 0; }
.stateful-row { display: flex; flex-wrap: wrap; align-items: flex-end; gap: var(--workbench-space-2); margin-top: var(--workbench-space-2); min-width: 0; }
.stateful-fields { display: grid; gap: var(--workbench-space-2); flex: 1 1 240px; min-width: 0; }
.stateful-sort-fields, .aggregate-fields { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.stateful-dedup-fields { grid-template-columns: minmax(0, 1fr); }
.stateful-fields :deep(.el-form-item) { margin-bottom: 0; }
.stateful-budget { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.stateful-title { margin: var(--workbench-space-2) 0 0; font-size: var(--workbench-font-section); }
.chain-step-toolbar { display: flex; align-items: flex-end; justify-content: space-between; gap: var(--workbench-space-2); flex-wrap: wrap; }
.chain-step-toolbar .el-form-item { flex: 1 1 220px; margin-bottom: 0; }
.chain-step-actions { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); }
.chain-step-actions :deep(.el-button + .el-button) { margin-left: 0; }
.chain-preview { margin-top: var(--workbench-space-2); padding: var(--workbench-space-2); border: 1px solid var(--workbench-border); border-radius: 4px; background: var(--workbench-panel-muted); }
.chain-preview h3 { margin: 0; font-size: var(--workbench-font-section); }
.chain-preview ul { margin: var(--workbench-space-1) 0 0; padding-left: 1.25rem; }
.chain-predicate-preview { max-height: 220px; }
.where-field, .write-mode { margin-top: var(--workbench-space-2); }
.flow-designer :deep(.el-select), .flow-designer :deep(.el-input-number) { width: 100%; }
.flow-designer :deep(.el-form-item) { min-width: 0; }
.message-block { display: grid; justify-items: start; gap: var(--workbench-space-1); }
.version-comparison { display: grid; gap: var(--workbench-space-1); min-width: 0; margin-block: var(--workbench-space-2); }
.version-comparison code { white-space: pre-wrap; overflow-wrap: anywhere; }
.binding-mode-field { margin-bottom: var(--workbench-space-2); }
.binding-ref-row { display: flex; flex-wrap: wrap; align-items: center; gap: var(--workbench-space-1); min-width: 0; }
.binding-ref-row :deep(.el-input) { flex: 1 1 180px; min-width: 0; }
.binding-ref-row :deep(.el-button) { min-width: 0; }
.binding-environment { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: var(--workbench-space-1) var(--workbench-space-2); margin: var(--workbench-space-2) 0; }
.binding-environment dt { color: var(--workbench-text-muted); font-size: 12px; }
.binding-environment dd { margin: 4px 0 0; overflow-wrap: anywhere; }
.jobs-table-scroll { overflow-x: auto; min-width: 0; }
.binding-table { width: 100%; border-collapse: collapse; font-size: 12px; text-align: start; }
.binding-table th, .binding-table td { padding: 8px; border-bottom: 1px solid var(--workbench-border); overflow-wrap: anywhere; }
.binding-table th { color: var(--workbench-text-muted); font-weight: 500; white-space: nowrap; }
.version-binding { display: grid; justify-items: start; gap: var(--workbench-space-1); min-width: 0; margin-block: var(--workbench-space-2); }
.version-binding .jobs-table-scroll { width: 100%; }
.version-binding h4 { margin: var(--workbench-space-1) 0 0; font-size: var(--workbench-font-section); }
.preflight-result :deep(.el-alert + .el-alert) { margin-top: var(--workbench-space-1); }
.message-block :deep(.el-alert) { white-space: pre-wrap; overflow-wrap: anywhere; }
.inline-error { color: var(--el-color-danger); white-space: pre-wrap; overflow-wrap: anywhere; margin: var(--workbench-space-1) 0; }
pre { max-width: 100%; max-height: 420px; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; color: var(--workbench-text-regular); background: var(--workbench-panel-muted); border: 1px solid var(--workbench-border); border-radius: 4px; padding: var(--workbench-space-2); margin-top: var(--workbench-space-1); font-size: var(--workbench-font-meta); }
summary { cursor: pointer; color: var(--workbench-accent); }
.history-table-scroll { margin-top: var(--workbench-space-1); }
.history-pagination { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: var(--workbench-space-1); margin-top: var(--workbench-space-2); color: var(--workbench-text-muted); }
.release-panel { display: grid; gap: var(--workbench-space-1); min-width: 0; margin-top: var(--workbench-space-3); padding-top: var(--workbench-space-2); border-top: 1px solid var(--workbench-border); }
.release-panel h3 { margin: 0; font-size: var(--workbench-font-section); }
.release-version-actions { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); margin-block: var(--workbench-space-1); }
.record-details { margin-top: var(--workbench-space-2); }
.artifact-panel { display: grid; justify-items: start; gap: var(--workbench-space-1); min-width: 0; margin-top: var(--workbench-space-2); }
.artifact-panel h3 { margin: 0; font-size: var(--workbench-font-section); }
.artifact-list { display: grid; gap: var(--workbench-space-2); min-width: 0; width: 100%; list-style: none; padding: 0; margin: 0; }
.artifact-list li { display: flex; align-items: center; flex-wrap: wrap; gap: var(--workbench-space-1) var(--workbench-space-2); min-width: 0; }
.artifact-list code { flex: 1 1 100%; min-width: 0; overflow-wrap: anywhere; }
.current-run { display: grid; justify-items: start; gap: var(--workbench-space-1); margin-top: var(--workbench-space-2); padding: var(--workbench-space-2); border: 1px solid var(--workbench-border); border-radius: 4px; }
.current-run p { overflow-wrap: anywhere; max-width: 100%; }
.runtime-actions { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); }
.runtime-actions :deep(.el-button + .el-button), .file-actions :deep(.el-button + .el-button) { margin-left: 0; }
.file-actions { display: flex; flex-wrap: wrap; gap: var(--workbench-space-1); }
.file-controls input[type="file"] { max-width: 100%; color: var(--workbench-text-regular); }
.file-asset { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: var(--workbench-space-1) var(--workbench-space-2); margin: var(--workbench-space-2) 0; }
.file-asset dt { color: var(--workbench-text-muted); }
.file-asset dd { margin: 0; overflow-wrap: anywhere; }
.file-schema-title { margin-top: var(--workbench-space-2); }
.file-field { min-width: 0; margin: var(--workbench-space-2) 0; padding: var(--workbench-space-2); border: 1px solid var(--workbench-border); border-radius: 4px; }
.file-field legend { padding: 0 var(--workbench-space-1); color: var(--workbench-text-muted); }
.action-toggle { display: none; }
@media (max-width: 1024px) {
  .designer-heading { position: static; align-items: center; gap: 6px; }
  .designer-identity { flex: 1 1 0; }
  .designer-identity h1 { font-size: 16px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .draft-state { gap: 4px 8px; }
  .action-toggle { display: inline-flex; gap: 6px; align-items: center; justify-content: center; cursor: pointer; color: var(--workbench-accent); font: inherit; font-size: 13px; min-height: 38px; padding: 6px 10px; border: 1px solid var(--workbench-control-border); border-radius: 5px; background: var(--workbench-panel); }
  .action-toggle:focus-visible { outline: 2px solid var(--workbench-accent); }
  .designer-actions { flex-basis: 100%; }
  .designer-actions:not(.expanded) { display: none; }
  .workspace-tabs { flex-wrap: wrap; gap: 2px 14px; }
  .workflow-options { min-width: 0; max-width: 100%; }
  .endpoint-grid, .budget-grid, .number-rule-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .stateful-sort-fields, .aggregate-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 767px) {
  .designer-heading { align-items: flex-start; }
  .designer-actions { width: 100%; }
  .designer-heading { position: static; }
  .workflow-start { padding: 8px; }
  .workflow-options { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); width: 100%; }
  .workflow-options button { padding: 5px; min-height: 32px; overflow-wrap: anywhere; }
  .workspace-tabs button { font-size: 13px; }
  .canvas-toolbar h2 { flex-basis: 100%; }
  .canvas-tip { display: none; }
  .configure-node { margin-inline-start: auto; }
  .draft-state { justify-content: flex-start; }
  .draft-basics { grid-template-columns: minmax(0, 1fr); gap: var(--workbench-space-2); }
  .endpoint-grid, .budget-grid, .mapping-row { grid-template-columns: minmax(0, 1fr); gap: var(--workbench-space-1); }
  .number-rule-fields, .text-rule-fields { grid-template-columns: minmax(0, 1fr); gap: var(--workbench-space-1); }
  .stateful-sort-fields, .aggregate-fields, .stateful-budget { grid-template-columns: minmax(0, 1fr); }
  .mapping-row { padding-top: var(--workbench-space-2); border-top: 1px solid var(--workbench-border); }
  .mapping-row > .el-button { justify-self: start; }
  .history-pagination { justify-content: flex-start; }
}
</style>
