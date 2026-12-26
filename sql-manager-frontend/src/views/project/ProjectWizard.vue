<!--
  ProjectWizard.vue - 创建项目向导（4步流程）
  步骤：选数据源 → 勾选源库表 → 预览/调整目标DDL → 确认提交
-->
<template>
  <section class="project-wizard" aria-labelledby="project-wizard-title">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <h1 id="project-wizard-title">{{ t('wizard.title') }}</h1>
          <el-steps :active="currentStep" finish-status="success" align-center>
            <el-step :title="t('wizard.stepDatasource')" />
            <el-step :title="t('wizard.stepTables')" />
            <el-step :title="t('wizard.stepPreview')" />
            <el-step :title="t('wizard.stepConfirm')" />
          </el-steps>
        </div>
      </template>

      <div class="template-actions">
        <el-button :disabled="submitting || templateLoading || sourcesLoading || !!sourcesError" :loading="templateLoading" @click="templateInput?.click()">{{ t('wizard.m3.importTemplate') }}</el-button>
        <el-button :disabled="submitting || templateLoading || !selectedTables.length" @click="exportTemplate">{{ t('wizard.m3.exportTemplate') }}</el-button>
        <input ref="templateInput" type="file" accept="application/json,.json" hidden :aria-label="t('wizard.m3.importTemplate')" @change="onTemplateFile" />
        <span class="strategy-hint">{{ t('wizard.m3.templateHint') }}</span>
      </div>
      <el-alert v-if="sourcesError" :title="sourcesError" type="error" :closable="false" />
      <el-alert v-if="templateError" :title="templateError" type="error" show-icon :closable="true" @close="templateError = ''" />

      <!-- 步骤1: 选择数据源 -->
      <div v-show="currentStep === 0" class="step-content">
        <el-form ref="step0FormRef" :model="form" :rules="step0Rules" :disabled="submitting || templateLoading" label-width="120px">
          <el-form-item :label="t('project.name')" prop="name">
            <el-input v-model="form.name" :placeholder="t('project.namePlaceholder')" class="wizard-field" />
          </el-form-item>
          <el-form-item :label="t('project.sourceDatasource')" prop="srcSourceId">
            <el-select v-model="form.srcSourceId" :placeholder="t('project.sourceRequired')" class="wizard-field" filterable :loading="sourcesLoading" @change="onSrcSourceChange">
              <el-option v-for="ds in sourceList" :key="ds.id" :label="sourceLabel(ds)" :value="ds.id" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('project.sourceSchema')" prop="srcSchema">
            <el-select v-model="form.srcSchema" :placeholder="t('project.sourceSchemaPlaceholder')" class="wizard-field" filterable
              multiple collapse-tags collapse-tags-tooltip
              :disabled="!form.srcSourceId" :loading="srcSchemaLoading" @change="onSrcSchemaChange">
              <el-option v-for="s in srcSchemaList" :key="s" :label="s" :value="s" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('project.targetDatasource')" prop="destSourceId">
            <el-select v-model="form.destSourceId" :placeholder="t('project.targetRequired')" class="wizard-field" filterable
              :disabled="!form.srcSourceId" :loading="sourcesLoading" @change="onDestSourceChange">
              <el-option v-for="ds in sourceList" :key="ds.id" :label="sourceLabel(ds)" :value="ds.id" :disabled="ds.id === form.srcSourceId" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('project.targetSchema')" prop="destSchema">
            <el-select v-model="form.destSchema" :placeholder="t('wizard.targetSchemaPlaceholder')" class="wizard-field" filterable
              :disabled="!form.destSourceId" :loading="destSchemaLoading">
              <el-option v-for="s in destSchemaList" :key="s" :label="s" :value="s" />
            </el-select>
            <div class="strategy-hint">{{ t('wizard.targetSchemaHint') }}</div>
          </el-form-item>
          <el-form-item v-for="schema in mappingSourceSchemas" :key="schema" :label="schema || t('wizard.m3.defaultSchema')">
            <el-select :model-value="schemaMappings.get(schema) || form.destSchema" :aria-label="t('wizard.m3.mappingLabel', { schema })"
              class="wizard-field" :disabled="!form.destSourceId" @update:model-value="value => schemaMappings.set(schema, value)">
              <el-option v-for="target in destSchemaList" :key="target" :label="target" :value="target" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('project.migrateMode')">
            <el-radio-group v-model="form.migrateMode">
              <el-radio v-for="opt in migrateModeOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
            </el-radio-group>
            <div class="strategy-hint">{{ migrateModeHint }}</div>
          </el-form-item>
          <el-form-item :label="t('project.tableStrategy')">
            <el-radio-group v-model="form.createTableStrategy" :disabled="form.migrateMode === 2">
              <el-radio v-for="opt in createTableStrategyOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
            </el-radio-group>
            <div class="strategy-hint">{{ createTableStrategyHint }}</div>
          </el-form-item>
          <el-form-item v-if="usesConflictStrategy" :label="t('project.conflictStrategy')">
            <el-radio-group v-model="form.conflictStrategy">
              <el-radio v-for="opt in conflictStrategyOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</el-radio>
            </el-radio-group>
            <div class="strategy-hint">{{ t('project.conflictStrategyHint') }}</div>
          </el-form-item>
          <el-form-item v-if="form.migrateMode !== 1" :label="t('wizard.batchSize')">
            <el-input-number v-model="form.batchSize" :min="1" :max="MAX_BATCH_SIZE" :precision="0" :value-on-clear="DEFAULT_BATCH_SIZE" />
          </el-form-item>
          <el-form-item :label="t('common.remark')">
            <el-input v-model="form.description" type="textarea" :rows="3" class="wizard-field" :placeholder="t('project.descriptionPlaceholder')" />
          </el-form-item>
        </el-form>
      </div>

      <!-- 步骤2: 选择表 -->
      <div v-show="currentStep === 1" class="step-content">
        <el-alert :title="t('wizard.tableSelectionInfo')" type="info" :closable="false" style="margin-bottom: 16px" />
        <div style="margin-bottom: 12px; display: flex; flex-wrap: wrap; align-items: center; gap: 12px">
          <span style="font-size: 14px; color: var(--el-text-color-regular)">{{ t('project.sourceSchema') }}:</span>
          <template v-if="form.srcSchema.length">
            <el-tag v-for="s in form.srcSchema" :key="s" size="small" type="info" style="margin-right: 4px">{{ s }}</el-tag>
          </template>
          <el-tag v-else size="small" type="info">{{ t('common.all') }}</el-tag>
          <el-input v-model="tableSearch" :placeholder="t('wizard.tableSearch')" clearable style="width: 240px" size="small" />
          <template v-if="selectedTables.length > 0">
            <el-badge :value="selectedTables.length" type="primary">
              <el-button size="small" @click="clearTableSelection">{{ t('wizard.clearSelected') }}</el-button>
            </el-badge>
          </template>
          <el-button v-if="isRenderLimited" size="small" type="warning" plain @click="selectAllTables">
            {{ t('wizard.selectAllAll', { count: filteredTableList.length }) }}
          </el-button>
          <el-button size="small" type="primary" plain :disabled="selectedTables.length === 0 || submitting" @click="openBatchTimeDialog">
            {{ t('wizard.configureTime') }}
          </el-button>
          <el-button size="small" type="primary" plain :disabled="selectedTables.length === 0 || !filterSupported || submitting" @click="openBatchFilterDialog">
            {{ t('wizard.configureFilter') }}
          </el-button>
          <span style="font-size: 14px; color: var(--el-text-color-secondary)">
            {{ t('wizard.timeConfiguredCount', { count: timeConfiguredCount }) }} · {{ t('wizard.filterConfiguredCount', { count: filterConfiguredCount }) }}
          </span>
          <el-tag v-if="!filterSupported" size="small" type="warning">{{ t('wizard.filterUnsupportedDb') }}</el-tag>
          <span style="margin-left: auto; font-size: 14px; color: var(--el-text-color-secondary)">
            {{ tableListStatus }}
          </span>
        </div>
        <el-table v-table-scroll="t('wizard.stepTables')" ref="tableSelRef" :data="displayTableList" v-loading="tableLoading" @selection-change="onTableSelect" style="width: 100%" max-height="480" :row-key="tableRowKey">
          <el-table-column type="selection" width="55" reserve-selection :selectable="() => !submitting" />
          <el-table-column prop="tableName" :label="t('wizard.tableName')" min-width="150" />
          <el-table-column prop="schema" label="Schema" width="120" />
          <el-table-column prop="remarks" :label="t('wizard.remarks')" min-width="200" show-overflow-tooltip />
          <el-table-column v-if="form.migrateMode !== 1" :label="t('wizard.batchIntervalMs')" width="190">
            <template #header>
              <el-tooltip placement="top" :content="t('wizard.batchIntervalHint')">
                <span>{{ t('wizard.batchIntervalMs') }}</span>
              </el-tooltip>
            </template>
            <template #default="{ row }">
              <el-input-number :model-value="getBatchInterval(row)" :min="0" :max="MAX_BATCH_INTERVAL_MS" style="width: 100%"
                :precision="0" :value-on-clear="0" size="small" controls-position="right" :disabled="submitting"
                :aria-label="tableQualifiedLabel(row) + ' ' + t('wizard.batchIntervalMs')"
                @update:model-value="setBatchInterval(row, $event)" />
            </template>
          </el-table-column>
          <el-table-column :label="t('wizard.timeMigration')" width="200">
            <template #default="{ row }">
              <template v-if="getTimeConfig(row)">
                <el-tooltip placement="top" :content="timeConfigTooltip(row)" :trigger-keys="[]">
                  <button type="button" class="time-summary" :disabled="submitting"
                    :aria-label="tableQualifiedLabel(row) + ' ' + t('wizard.setTime') + ' ' + timeConfigTooltip(row)"
                    @click="openTimeDialog(row)">{{ timeConfigSummary(row) }}</button>
                </el-tooltip>
                <el-button link type="danger" size="small" @click="clearTimeConfig(row)">{{ t('wizard.clearTime') }}</el-button>
              </template>
              <template v-else>
                <el-tag size="small" type="info">{{ t('wizard.unboundedTime') }}</el-tag>
                <el-button link type="primary" size="small" @click="openTimeDialog(row)">{{ t('wizard.setTime') }}</el-button>
              </template>
            </template>
          </el-table-column>
          <el-table-column :label="t('wizard.filterCondition')" width="200">
            <template #default="{ row }">
              <el-tooltip v-if="getFilterConfig(row)" placement="top" :content="getFilterConfig(row)">
                <el-tag size="small" type="success">{{ t('wizard.filterConfigured') }}</el-tag>
              </el-tooltip>
              <el-tag v-else size="small" type="info">{{ t('wizard.noFilter') }}</el-tag>
              <el-button link type="primary" size="small" :disabled="!filterSupported || !isSelectedTable(row) || submitting" @click="openFilterDialog(row)">
                {{ getFilterConfig(row) ? t('common.edit') : t('wizard.setFilter') }}
              </el-button>
              <el-button v-if="getFilterConfig(row)" link type="danger" size="small" :disabled="submitting" @click="clearFilterConfig(row)">
                {{ t('wizard.clearFilter') }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="!tableLoading && filteredTableList.length === 0" :description="t('wizard.noTables')" />
      </div>

      <!-- 步骤3: 预览DDL -->
      <div v-show="currentStep === 2" class="step-content">
        <el-alert :title="t('wizard.previewInfo')" type="info" :closable="false" style="margin-bottom: 16px" />
        <el-table v-table-scroll="t('wizard.m3.schemaMappingTitle')" :data="mappingRows" size="small" class="schema-mapping-table">
          <el-table-column prop="source" :label="t('project.sourceSchema')" />
          <el-table-column :label="t('project.targetSchema')">
            <template #default="{ row }">
              <el-select :model-value="row.target" :aria-label="t('wizard.m3.mappingLabel', { schema: row.source })" :disabled="submitting"
                @update:model-value="value => schemaMappings.set(row.source, value)">
                <el-option v-for="target in destSchemaList" :key="target" :label="target" :value="target" />
              </el-select>
            </template>
          </el-table-column>
        </el-table>
        <el-select v-model="previewTable" :placeholder="t('wizard.previewTable')" class="preview-select" @change="loadDDLPreview">
          <el-option v-for="table in selectedTables" :key="tableRowKey(table)"
            :label="tableQualifiedLabel(table)" :value="tableRowKey(table)" />
        </el-select>
        <el-alert v-if="previewError" :title="t('wizard.previewFailed')" :description="previewError" type="error" show-icon
          style="margin-top: 12px" closable @close="previewError = ''">
          <el-button link type="danger" @click="loadDDLPreview">{{ t('wizard.retryPreview') }}</el-button>
        </el-alert>
        <el-input v-else v-model="ddlPreview" v-loading="previewLoading" type="textarea" :rows="20" readonly
          class="ddl-preview" />
        <el-empty v-if="!previewTable" :description="t('wizard.previewEmpty')" />
      </div>

      <!-- 步骤4: 确认提交 -->
      <div v-show="currentStep === 3" class="step-content">
        <el-descriptions :column="1" border>
          <el-descriptions-item :label="t('project.name')">{{ form.name }}</el-descriptions-item>
          <el-descriptions-item :label="t('project.sourceDatasource')">{{ srcSourceName }}</el-descriptions-item>
          <el-descriptions-item :label="t('project.sourceSchema')">{{ form.srcSchema.length ? form.srcSchema.join(', ') : '-' }}</el-descriptions-item>
          <el-descriptions-item :label="t('project.targetDatasource')">{{ destSourceName }}</el-descriptions-item>
          <el-descriptions-item :label="t('project.targetSchema')">{{ mappingRows.map(row => `${row.source} → ${row.target}`).join(', ') }}</el-descriptions-item>
          <el-descriptions-item :label="t('wizard.tableCount')">{{ t('wizard.tableCountValue', { count: selectedTables.length }) }}</el-descriptions-item>
          <el-descriptions-item :label="t('project.migrateMode')">{{ migrateModeLabel(form.migrateMode) }}</el-descriptions-item>
          <el-descriptions-item :label="t('project.tableStrategy')">{{ form.migrateMode === 2 ? t('wizard.strategyNotApplicable') : createTableStrategyLabel(form.createTableStrategy) }}</el-descriptions-item>
          <el-descriptions-item v-if="usesConflictStrategy" :label="t('project.conflictStrategy')">{{ conflictStrategyLabel }}</el-descriptions-item>
          <el-descriptions-item v-if="form.migrateMode !== 1" :label="t('wizard.batchSize')">{{ form.batchSize }}</el-descriptions-item>
          <el-descriptions-item :label="t('common.remark')">{{ form.description || '-' }}</el-descriptions-item>
        </el-descriptions>
        <el-alert
          v-if="submitError"
          type="error"
          show-icon
          :closable="true"
          :title="t('wizard.submissionIncomplete')"
          :description="submitError"
          style="margin-top: 16px"
          @close="submitError = ''"
        />
        <div style="margin-top: 16px">
          <h4>{{ t('wizard.stepTables') }}:</h4>
          <el-alert v-if="selectedTables.length" :title="timeWindowSummary" type="info" :closable="false"
            style="margin-bottom: 8px" />
          <el-alert v-if="selectedTables.length" :title="filterSummary" type="info" :closable="false"
            style="margin-bottom: 8px" />
          <el-table v-table-scroll="t('wizard.selectedTables', { count: selectedTables.length })" :data="selectedTables" stripe size="small" style="margin-top: 8px" max-height="320">
            <el-table-column prop="tableName" :label="t('wizard.tableName')" />
            <el-table-column prop="schema" label="Schema" />
            <el-table-column :label="t('project.targetSchema')">
              <template #default="{ row }">{{ targetSchemaFor(row) }}</template>
            </el-table-column>
            <el-table-column v-if="form.migrateMode !== 1" :label="t('wizard.batchIntervalMs')" width="190">
              <template #default="{ row }">{{ getBatchInterval(row) }}</template>
            </el-table-column>
            <el-table-column :label="t('wizard.timeMigration')" width="260">
              <template #default="{ row }">
                <el-tag v-if="getTimeConfig(row)" size="small" type="warning">{{ timeConfigSummary(row) }}</el-tag>
                <el-tag v-else size="small" type="info">{{ t('wizard.unboundedTime') }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column :label="t('wizard.filterCondition')" prop="tableName">
              <template #default="{ row }">
                {{ getFilterConfig(row) || t('wizard.noFilter') }}
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <section v-if="currentStep >= 2" class="preflight-panel" :aria-label="t('wizard.m3.preflight')">
        <el-button data-testid="migration-preflight" type="primary" plain :disabled="submitting || templateLoading" :loading="preflightLoading" @click="runPreflight">
          {{ t('wizard.m3.preflight') }}
        </el-button>
        <el-alert v-if="preflightError" :title="preflightError" type="error" show-icon :closable="false" />
        <el-alert v-if="!preflightReport && !preflightLoading" :title="t('wizard.m3.preflightRequired')" type="info" :closable="false" />
        <template v-if="preflightReport">
          <el-alert :title="preflightReport.valid ? t('wizard.m3.preflightReady') : t('wizard.m3.preflightBlocked')"
            :type="preflightReport.valid ? 'success' : 'error'" show-icon :closable="false" />
          <div class="strategy-hint">{{ t('wizard.m3.checkedAt', { time: preflightReport.checkedAt }) }}</div>
          <el-table v-table-scroll="t('wizard.m3.checkDetail')" :data="preflightReport.checks" size="small">
            <el-table-column :label="t('common.status')" width="130">
              <template #default="{ row }"><el-tag :type="checkTagType(row.status)">{{ t(`wizard.m3.status.${row.status}`) }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="detail" :label="t('wizard.m3.checkDetail')" />
          </el-table>
          <el-collapse>
            <el-collapse-item v-for="(table, index) in preflightReport.tables" :key="index" :name="index" :title="`${table.source} → ${table.target}`">
              <el-table v-table-scroll="t('wizard.m3.tableCheckDetail', { source: table.source, target: table.target })" :data="table.checks" size="small">
                <el-table-column :label="t('common.status')" width="130">
                  <template #default="{ row }"><el-tag :type="checkTagType(row.status)">{{ t(`wizard.m3.status.${row.status}`) }}</el-tag></template>
                </el-table-column>
                <el-table-column prop="detail" :label="t('wizard.m3.checkDetail')" />
              </el-table>
              <p v-if="table.sourcePredicate">{{ t('wizard.m3.effectiveScope') }} {{ table.sourcePredicate }}</p>
            </el-collapse-item>
          </el-collapse>
          <p v-if="preflightReport.executionOrder?.length">{{ t('wizard.m3.executionOrder') }} {{ preflightReport.executionOrder.join(' → ') }}</p>
          <p class="strategy-hint">{{ t('wizard.m3.unknownHint') }}</p>
        </template>
      </section>

      <!-- v3.23：时间窗口配置对话框（单表/批量共用） -->
      <el-dialog
        class="workbench-form-dialog"
        v-model="timeDialog.visible"
        :title="timeDialog.mode === 'batch'
          ? t('wizard.timeDialogBatchTitle', { count: selectedTables.length })
          : t('wizard.timeDialogSingleTitle', { table: timeDialog.table })"
        width="520px"
        append-to-body
      >
        <el-form label-position="top" @submit.prevent>
          <el-form-item :label="t('wizard.timeField')">
            <el-select
              v-model="timeDialog.timeField"
              :placeholder="t('wizard.timeFieldPlaceholder')"
              style="width: 100%"
              filterable
              allow-create
              default-first-option
              clearable
              :loading="timeDialog.fieldLoading"
            >
              <el-option v-for="f in timeDialog.fieldOptions" :key="f" :label="f" :value="f" />
            </el-select>
            <div class="strategy-hint">{{ t('wizard.timeFieldHint') }}</div>
            <p class="strategy-hint wizard-warning" v-if="timeDialog.fieldFailed" role="status">{{ t('common.loadingFailed') }}</p>
          </el-form-item>
          <el-form-item :label="t('wizard.startTime')">
            <el-date-picker v-model="timeDialog.timeStart" type="datetime" :placeholder="t('wizard.startInclusive')"
              style="width: 100%" popper-class="wizard-datetime-popper" :popper-options="calendarPopperOptions" value-format="YYYY-MM-DD HH:mm:ss" />
          </el-form-item>
          <el-form-item :label="t('wizard.endTime')">
            <el-date-picker v-model="timeDialog.timeEnd" type="datetime" :placeholder="t('wizard.endInclusive')"
              style="width: 100%" popper-class="wizard-datetime-popper" :popper-options="calendarPopperOptions" value-format="YYYY-MM-DD HH:mm:ss" />
          </el-form-item>
        </el-form>
        <div class="strategy-hint">
          {{ t('wizard.timeRangeHint') }}
          <template v-if="timeDialog.mode === 'batch'">{{ t('wizard.timeRangeBatchOverwrite') }}</template>
        </div>
        <div class="strategy-hint wizard-warning">
          {{ t('wizard.timePerformanceHint') }}
        </div>
        <template #footer>
          <el-button @click="timeDialog.visible = false">{{ t('common.cancel') }}</el-button>
          <el-button type="primary" :disabled="submitting" @click="applyTimeDialog">{{ t('common.confirm') }}</el-button>
        </template>
      </el-dialog>

      <el-dialog class="workbench-form-dialog" v-model="filterDialog.visible" :title="filterDialog.mode === 'batch'
        ? t('wizard.filterDialogBatchTitle', { count: filterDialog.targetKeys.length })
        : t('wizard.filterDialogSingleTitle', { table: filterDialog.table })"
        width="560px" append-to-body>
        <el-form label-position="top" @submit.prevent>
          <el-form-item :label="t('wizard.filterCondition')" for="wizard-filter-condition">
            <el-input id="wizard-filter-condition" v-model="filterDialog.value" type="textarea" :rows="4"
              aria-describedby="wizard-filter-hint" :placeholder="t('wizard.filterPlaceholder')"
              maxlength="1024" show-word-limit :disabled="submitting" />
          </el-form-item>
        </el-form>
        <div id="wizard-filter-hint" class="strategy-hint">{{ t('wizard.filterHint') }}</div>
        <div v-if="filterDialog.mode === 'batch'" class="strategy-hint wizard-warning">
          {{ t('wizard.filterBatchOverwriteHint') }}
        </div>
        <template #footer>
          <el-button :disabled="submitting" @click="filterDialog.visible = false">{{ t('common.cancel') }}</el-button>
          <el-button type="primary" :disabled="submitting" @click="applyFilterDialog">{{ t('common.confirm') }}</el-button>
        </template>
      </el-dialog>

      <!-- v3.24：批量设置时间窗口（逐表列出默认真实时间列，可逐表修改） -->
      <el-dialog
        class="workbench-form-dialog"
        v-model="batchDialog.visible"
        :title="t('wizard.timeDialogBatchTitle', { count: batchDialog.rows.length })"
        width="880px"
        append-to-body
      >
        <p class="strategy-hint">{{ t('wizard.batchTimeIntro') }}</p>
        <p class="strategy-hint wizard-warning">{{ t('wizard.batchTimePerformance') }}</p>
        <ul class="batch-windows">
          <li v-for="row in batchDialog.rows" :key="row.key" class="batch-window">
            <strong class="window-table">{{ tableQualifiedLabel(row) }}</strong>
            <div class="window-field">
              <span>{{ t('wizard.timeFieldEditable') }}</span>
              <el-select v-model="row.timeField" filterable allow-create default-first-option clearable
                :aria-label="tableQualifiedLabel(row) + ' ' + t('wizard.timeField')"
                :loading="row.loading" :disabled="row.loading" :placeholder="t('wizard.selectOrInput')">
                <el-option v-for="f in row.fieldOptions" :key="f" :label="f" :value="f" />
              </el-select>
              <span v-if="row.failed" class="wizard-warning" role="status">{{ t('common.loadingFailed') }}</span>
            </div>
            <div>
              <span>{{ t('wizard.startTime') }}</span>
              <el-date-picker v-model="row.timeStart" type="datetime" value-format="YYYY-MM-DD HH:mm:ss"
                :aria-label="tableQualifiedLabel(row) + ' ' + t('wizard.startTime')" popper-class="wizard-datetime-popper" :popper-options="calendarPopperOptions"
                :placeholder="t('wizard.startInclusive')" style="width: 100%" />
            </div>
            <div>
              <span>{{ t('wizard.endTime') }}</span>
              <el-date-picker v-model="row.timeEnd" type="datetime" value-format="YYYY-MM-DD HH:mm:ss"
                :aria-label="tableQualifiedLabel(row) + ' ' + t('wizard.endTime')" popper-class="wizard-datetime-popper" :popper-options="calendarPopperOptions"
                :placeholder="t('wizard.endInclusive')" style="width: 100%" />
            </div>
          </li>
        </ul>
        <template #footer>
          <el-button @click="batchDialog.visible = false">{{ t('common.cancel') }}</el-button>
          <el-button type="primary" :disabled="batchTimeLoading || submitting" @click="applyBatchTimeDialog">{{ t('common.confirm') }}</el-button>
        </template>
      </el-dialog>

      <!-- 底部按钮（固定在可视区域） -->
      <div class="wizard-footer">
        <el-button v-if="currentStep > 0" :disabled="submitting" @click="currentStep--">{{ t('wizard.previous') }}</el-button>
        <el-button v-if="currentStep < 3" type="primary" :disabled="submitting || templateLoading || tableLoading || srcSchemaLoading || destSchemaLoading" @click="nextStep">{{ t('wizard.next') }}</el-button>
        <el-button v-if="currentStep === 3" data-testid="migration-create" type="primary" :loading="submitting" :disabled="!preflightReport?.valid || preflightLoading || templateLoading" @click="submitProject">{{ t('wizard.submit') }}</el-button>
        <el-button :disabled="submitting" @click="$router.back()">{{ t('common.cancel') }}</el-button>
      </div>
    </el-card>
  </section>
</template>

<script setup>
/**
 * 创建项目向导 - 4步流程
 * 1. 选择数据源和基本信息
 * 2. 勾选要迁移的表
 * 3. 预览目标 DDL
 * 4. 确认并提交（创建项目 + 批量创建任务）
 */
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { loadSourceOptions } from '@/utils/sourceOptions'
import { getConfigList } from '@/api/config'
import { getSourceTables, getSourceSchemas, getSourceTimeFields } from '@/api/datasource'
import { previewDDL, preflightMigration, createCheckedProject } from '@/api/project'
import { getMigrateModeOptions, getCreateTableStrategyOptions, getConflictStrategyOptions, migrateModeLabel as getMigrateModeLabel, createTableStrategyLabel as getCreateTableStrategyLabel, dbTypeLabel } from '@/constants'
import { getErrorMessage } from '@/utils/error'

// An input near mid-screen can have less than a full calendar above and below it.
const calendarPopperOptions = {
  modifiers: [{ name: 'preventOverflow', options: { altAxis: true, tether: false, padding: 8 } }]
}

/** 与服务端预检一致的默认写入批次和上限。 */
const DEFAULT_BATCH_SIZE = 10000
const MAX_BATCH_SIZE = 1000000
const MAX_BATCH_INTERVAL_MS = 2147483647

/** 表格渲染上限：源库表过多时截断展示，避免一次性挂载大量 DOM 卡顿（可搜索缩小范围） */
const TABLE_RENDER_LIMIT = 500

const router = useRouter()
const { t } = useI18n()
const migrateModeOptions = computed(() => getMigrateModeOptions(t))
const createTableStrategyOptions = computed(() => getCreateTableStrategyOptions(t))
const migrateModeLabel = (mode) => getMigrateModeLabel(mode, t)
const createTableStrategyLabel = (strategy) => getCreateTableStrategyLabel(strategy, t)
const currentStep = ref(0)
const tableLoading = ref(false)
const submitting = ref(false)
const sourceList = ref([])
const sourcesLoading = ref(true)
const sourcesFailed = ref(false)
const sourcesError = computed(() => sourcesFailed.value ? t('wizard.sourcesUnavailable') : '')
const tableList = ref([])
const selectedTables = ref([])
const previewTable = ref('')
const ddlPreview = ref('')
const previewLoading = ref(false)
const previewError = ref('')
const submitError = ref('')
const preflightReport = ref(null)
const preflightLoading = ref(false)
const preflightError = ref('')
const templateInput = ref(null)
const templateLoading = ref(false)
const templateError = ref('')
const schemaMappings = reactive(new Map())
let preflightRequest = 0
let creationRequest = null
const step0FormRef = ref(null)
const srcSchemaList = ref([])
const destSchemaList = ref([])
const srcSchemaLoading = ref(false)
const destSchemaLoading = ref(false)
const tableSearch = ref('')
const tableSelRef = ref(null)
let syncingVisibleTableSelection = false
let disposed = false
let wizardRevision = 0
let sourceSchemaRequest = 0
let destinationSchemaRequest = 0
let tableRequest = 0
let previewRequest = 0
let timeFieldRequest = 0
let batchTimeRequest = 0

const form = reactive({
  name: '',
  srcSourceId: null,
  destSourceId: null,
  srcSchema: [],      // 多选 Schema，存储为数组
  destSchema: '',     // 新增源 schema 的默认目标，显式映射优先
  migrateMode: 3,     // 迁移模式: 1=仅结构 2=仅数据 3=结构+数据
  batchSize: DEFAULT_BATCH_SIZE,
  createTableStrategy: 1,  // 建表策略: 1=自动建表 2=覆盖建表 3=跳过建表 4=仅当不存在时建表（仅 migrateMode=1/3 时生效）
  conflictStrategy: 1, // 旧冲突策略（仅建表策略=自动建表且目标表已存在时作为兼容回退，默认跳过）
  description: ''
})

const usesConflictStrategy = computed(() => form.migrateMode !== 2 && form.createTableStrategy === 1)
const conflictStrategyOptions = computed(() => getConflictStrategyOptions(t))
const conflictStrategyLabel = computed(() => conflictStrategyOptions.value.find(opt => opt.value === form.conflictStrategy)?.label)

// 系统配置只初始化尚未编辑的字段。离开首步（含导入模板）后，即使返回也保留当时的值。
let batchLocked = false
let conflictLocked = false
watch([() => form.batchSize, currentStep], () => { batchLocked = true }, { flush: 'sync', once: true })
watch([() => form.conflictStrategy, currentStep], () => { conflictLocked = true }, { flush: 'sync', once: true })

function readIntegerSetting(settings, key) {
  const value = settings.find(item => item?.configKey === key)?.configValue
  if (typeof value === 'string' && /^[0-9]+$/.test(value.trim())) return Number(value)
  return typeof value === 'number' ? value : null
}

async function loadMigrationDefaults() {
  let settings
  try {
    settings = await getConfigList({ silent: true })
  } catch {
    // 读取失败时沿用向导内置的安全缺省值，数据源列表可独立加载。
    return
  }
  if (!Array.isArray(settings) || disposed || templateLoading.value || selectedTables.value.length) return
  const batch = readIntegerSetting(settings, 'default_batch_size')
  const conflict = readIntegerSetting(settings, 'default_conflict_strategy')
  if (!batchLocked && Number.isInteger(batch) && batch >= 1 && batch <= MAX_BATCH_SIZE) form.batchSize = batch
  // 策略 2 会删除并重建目标表，只能由项目显式选择或从模板恢复。
  if (!conflictLocked && (conflict === 1 || conflict === 3)) form.conflictStrategy = conflict
}

// ========== v3.23：每表独立时间窗口配置 ==========
/**
 * 每张表可独立配置按时间范围迁移（timeField ∈ [timeStart, timeEnd] 闭区间；清空字段表示不限时间，未设置过滤条件时才是整表迁移）。
 * 配置以 tableRowKey（数据源/schema/tableName）为键存储，提交任务时逐表带入；
 * 支持「批量设置时间窗口」把同一配置一次性应用到全部选中表（同构表场景）。
 */
const tableTimeConfigs = reactive(new Map())
const tableFilterConfigs = reactive(new Map())
const tableBatchIntervals = reactive(new Map())
const mappingSourceSchemas = computed(() => [...new Set([
  ...form.srcSchema, ...selectedTables.value.map(row => row.schema || '')
])])
const mappingRows = computed(() => mappingSourceSchemas.value.map(source => ({
  source, target: schemaMappings.get(source) || form.destSchema
})))

function targetSchemaFor(row) {
  return schemaMappings.get(row.schema || '') || form.destSchema
}

function checkTagType(status) {
  return { PASSED: 'success', WARNING: 'warning', FAILED: 'danger', UNKNOWN: 'info' }[status] || 'info'
}

const filterDialog = reactive({
  visible: false,
  mode: 'single',
  targetKey: '',
  targetKeys: [],
  schema: '',
  table: '',
  value: ''
})

const filterSupported = computed(() => {
  const source = sourceList.value.find(item => item.id === form.srcSourceId)
  return !!source?.dbType && !['ORACLE', 'DAMENG'].includes(source.dbType.toUpperCase())
})

/** 时间窗口配置对话框状态（单表/批量共用） */
const timeDialog = reactive({
  visible: false,
  mode: 'single',      // single=单表 | batch=批量应用到选中表
  targetKey: '',       // single 时的行键
  schema: '',
  table: '',
  timeField: '',
  timeStart: '',
  timeEnd: '',
  fieldOptions: [],    // 时间字段下拉候选（读取自源表时间/日期类型列）
  fieldLoading: false,
  fieldFailed: false
})

/** v3.24：批量设置时间窗口——逐表列出默认真实时间列（可逐表修改），行结构见 openBatchTimeDialog */
const batchDialog = reactive({
  visible: false,
  rows: []   // [{ key, schema, tableName, timeField, timeStart, timeEnd, fieldOptions, loading }]
})

const batchTimeLoading = computed(() => batchDialog.rows.some(row => row.loading))

/** 已配置时间窗口的表数量（工具栏提示） */
const timeConfiguredCount = computed(() => selectedTables.value.filter(t => getTimeConfig(t)).length)
const filterConfiguredCount = computed(() => selectedTables.value.filter(t => getFilterConfig(t)).length)
const filterSummary = computed(() => t(form.migrateMode === 1
  ? 'wizard.filterSummaryStructureOnly'
  : 'wizard.filterSummary', { count: filterConfiguredCount.value }))

/**
 * v3.31.3：确认页时间窗口摘要——统计已配置时间窗口 / 整表迁移数量，
 * 并提示闭区间边界与大表索引性能注意事项，帮助用户提交前自查。
 */
const timeWindowSummary = computed(() => {
  const total = selectedTables.value.length
  const withTime = selectedTables.value.filter(t => getTimeConfig(t)).length
  const full = total - withTime
  return t(withTime ? 'wizard.timeWindowDetails' : 'wizard.timeWindowDetailsNoRange', {
    configured: withTime,
    noTimeWindow: full
  })
})

const tableListStatus = computed(() => {
  const truncated = isRenderLimited.value
    ? t('wizard.tableListTruncated', { limit: TABLE_RENDER_LIMIT, count: filteredTableList.value.length })
    : ''
  return t('wizard.tableListStatus', { count: filteredTableList.value.length, truncated })
})

/** 读取某表的时间窗口配置（未配置返回 null） */
function getTimeConfig(row) {
  return tableTimeConfigs.get(tableRowKey(row)) || null
}

function getFilterConfig(row) {
  return tableFilterConfigs.get(tableRowKey(row)) || ''
}

function getBatchInterval(row) {
  return tableBatchIntervals.get(tableRowKey(row)) ?? 0
}

function setBatchInterval(row, value) {
  const key = tableRowKey(row)
  if (value === 0) tableBatchIntervals.delete(key)
  else if (Number.isSafeInteger(value) && value > 0 && value <= MAX_BATCH_INTERVAL_MS) tableBatchIntervals.set(key, value)
}

function isSelectedTable(row) {
  const key = tableRowKey(row)
  return selectedTables.value.some(table => tableRowKey(table) === key)
}

function openFilterDialog(row) {
  if (!filterSupported.value || submitting.value) return
  if (!isSelectedTable(row)) {
    ElMessage.warning(t('wizard.filterSelectTable'))
    return
  }
  filterDialog.mode = 'single'
  filterDialog.targetKey = tableRowKey(row)
  filterDialog.targetKeys = [filterDialog.targetKey]
  filterDialog.table = tableQualifiedLabel(row)
  filterDialog.value = getFilterConfig(row)
  filterDialog.visible = true
}

function openBatchFilterDialog() {
  if (!filterSupported.value || submitting.value || selectedTables.value.length === 0) return
  filterDialog.mode = 'batch'
  filterDialog.targetKeys = selectedTables.value.map(tableRowKey)
  filterDialog.targetKey = ''
  filterDialog.table = ''
  filterDialog.value = ''
  filterDialog.visible = true
}

function applyFilterDialog() {
  if (!filterDialog.visible || submitting.value || !filterSupported.value) return
  const value = filterDialog.value.trim()
  const keys = filterDialog.mode === 'batch' ? filterDialog.targetKeys : [filterDialog.targetKey]
  const selectedKeys = new Set(selectedTables.value.map(tableRowKey))
  if (!keys.length || keys.some(key => !selectedKeys.has(key))
      || (filterDialog.mode === 'batch' && keys.length !== selectedKeys.size)) {
    ElMessage.warning(t('wizard.selectionChanged'))
    return
  }
  if (value.length > 1024) {
    ElMessage.warning(t('wizard.filterTooLong'))
    return
  }
  keys.forEach(key => {
    if (value) tableFilterConfigs.set(key, value)
    else tableFilterConfigs.delete(key)
  })
  filterDialog.visible = false
}

function clearFilterConfig(row) {
  if (submitting.value) return
  tableFilterConfigs.delete(tableRowKey(row))
}

/** 表格/确认页的配置摘要（紧凑展示） */
function timeConfigSummary(row) {
  const c = getTimeConfig(row)
  if (!c) return t('wizard.unboundedTime')
  const range = c.timeStart || c.timeEnd ? `${c.timeStart || '…'} ~ ${c.timeEnd || '…'}` : t('wizard.unboundedTime')
  return `${c.timeField} ${range}`
}

/** 配置完整提示（tooltip） */
function timeConfigTooltip(row) {
  const c = getTimeConfig(row)
  if (!c) return ''
  return t('wizard.timeRangeTooltip', {
    field: c.timeField,
    start: c.timeStart || '-∞',
    end: c.timeEnd || '+∞'
  })
}

/** 加载源表的时间字段候选（后端按 JDBC 类型 + 源类型名识别时间/日期列，失败降级为空可手输） */
async function loadTimeFieldOptions(schema, table) {
  const request = ++timeFieldRequest
  const sourceId = form.srcSourceId
  const targetKey = timeDialog.targetKey
  const isCurrent = () => !disposed && request === timeFieldRequest
    && sourceId === form.srcSourceId && targetKey === timeDialog.targetKey && timeDialog.visible
  timeDialog.fieldOptions = []
  timeDialog.fieldLoading = true
  timeDialog.fieldFailed = false
  try {
    const res = await getSourceTimeFields(sourceId, schema, table)
    if (!isCurrent()) return
    timeDialog.fieldOptions = res || []
  } catch {
    if (isCurrent()) timeDialog.fieldFailed = true
  } finally {
    if (isCurrent()) timeDialog.fieldLoading = false
  }
}

/** 单表打开配置对话框（带入既有配置） */
function openTimeDialog(row) {
  const existing = getTimeConfig(row) || { timeField: '', timeStart: '', timeEnd: '' }
  timeDialog.mode = 'single'
  timeDialog.targetKey = tableRowKey(row)
  timeDialog.schema = row.schema || ''
  timeDialog.table = tableQualifiedLabel(row)
  timeDialog.timeField = existing.timeField
  timeDialog.timeStart = existing.timeStart
  timeDialog.timeEnd = existing.timeEnd
  timeDialog.visible = true
  loadTimeFieldOptions(timeDialog.schema, row.tableName)
}

/** v3.24：批量打开配置对话框——逐表探测源库真实时间列作为默认字段（可逐表修改），杜绝把不存在的列套到所有表 */
async function openBatchTimeDialog() {
  if (selectedTables.value.length === 0) {
    ElMessage.warning(t('wizard.batchTimeNoSelection'))
    return
  }
  const request = ++batchTimeRequest
  const sourceId = form.srcSourceId
  const selected = selectedTables.value
  batchDialog.rows = selected.map(t => {
    const existing = getTimeConfig(t)
    return {
      key: tableRowKey(t),
      schema: t.schema || '',
      tableName: t.tableName,
      timeField: existing?.timeField || '',   // 已有配置沿用，否则待探测默认
      timeStart: existing?.timeStart || '',
      timeEnd: existing?.timeEnd || '',
      fieldOptions: [],
      loading: true,
      failed: false
    }
  })
  batchDialog.visible = true
  const rows = batchDialog.rows
  const isCurrent = () => !disposed && request === batchTimeRequest
    && sourceId === form.srcSourceId && batchDialog.rows === rows && batchDialog.visible
  // 并行预取每张表的时间列候选，默认取首列（真实时间列）
  await Promise.all(rows.map(async row => {
    try {
      const opts = (await getSourceTimeFields(sourceId, row.schema, row.tableName)) || []
      if (!isCurrent()) return
      row.fieldOptions = opts
      if (!row.timeField && opts.length) {
        row.timeField = opts[0]
      }
    } catch {
      if (isCurrent()) row.failed = true
    } finally {
      if (isCurrent()) row.loading = false
    }
  }))
}

/** v3.24：确认应用批量配置——逐表写入 tableTimeConfigs（该项全空=清除时间限制） */
function applyBatchTimeDialog() {
  if (!batchDialog.visible || submitting.value || batchTimeLoading.value) return
  const selectedKeys = new Set(selectedTables.value.map(tableRowKey))
  if (!selectedKeys.size || batchDialog.rows.length !== selectedKeys.size
      || batchDialog.rows.some(row => !selectedKeys.has(row.key))) {
    ElMessage.warning(t('wizard.selectionChanged'))
    return
  }
  // 校验期间只整理草稿，避免后续行报错或用户取消时，前面的行已修改并使预检失效。
  const changes = new Map()
  for (const row of batchDialog.rows) {
    const field = (row.timeField || '').trim()
    if (field && !/^[A-Za-z0-9_$]+$/.test(field)) {
      ElMessage.warning(t('wizard.timeFieldInvalid', { table: tableQualifiedLabel(row) }))
      return
    }
    if (!field && (row.timeStart || row.timeEnd)) {
      ElMessage.warning(t('wizard.timeFieldMissing', { table: tableQualifiedLabel(row) }))
      return
    }
    // v3.31.3：校验时间范围合法性（开始 > 结束 时后端条件恒假，任务会被误判为空表跳过）
    if (field && row.timeStart && row.timeEnd && row.timeStart > row.timeEnd) {
      ElMessage.warning(t('wizard.timeRangeInvalid', { table: tableQualifiedLabel(row) }))
      return
    }
    const config = field
      ? { timeField: field, timeStart: row.timeStart || '', timeEnd: row.timeEnd || '' }
      : null
    changes.set(row.key, config)
  }
  for (const [key, config] of changes) {
    if (config) tableTimeConfigs.set(key, config)
    else tableTimeConfigs.delete(key)
  }
  batchDialog.visible = false
  ElMessage.success(t('wizard.appliedToTables', { count: batchDialog.rows.length }))
}

/** 确认应用：单表写入该表配置；批量覆盖全部选中表配置（三项全空=清除时间限制） */
function applyTimeDialog() {
  if (!timeDialog.visible || submitting.value) return
  if (timeDialog.mode === 'single'
      && !tableList.value.some(row => tableRowKey(row) === timeDialog.targetKey)) {
    ElMessage.warning(t('wizard.selectionChanged'))
    return
  }
  const field = (timeDialog.timeField || '').trim()
  const start = timeDialog.timeStart || ''
  const end = timeDialog.timeEnd || ''
  if (field && !/^[A-Za-z0-9_$]+$/.test(field)) {
    ElMessage.warning(t('wizard.timeFieldInvalidGeneral'))
    return
  }
  if (!field && (start || end)) {
    ElMessage.warning(t('wizard.timeFieldMissingGeneral'))
    return
  }
  // v3.31.3：校验时间范围合法性（开始 > 结束 时后端条件恒假，任务会被误判为空表跳过）
  if (field && start && end && start > end) {
    ElMessage.warning(t('wizard.timeRangeInvalidGeneral'))
    return
  }
  const config = field ? { timeField: field, timeStart: start, timeEnd: end } : null
  if (timeDialog.mode === 'single') {
    if (config) {
      tableTimeConfigs.set(timeDialog.targetKey, config)
    } else {
      tableTimeConfigs.delete(timeDialog.targetKey)
    }
  } else {
    selectedTables.value.forEach(t => {
      const key = tableRowKey(t)
      if (config) {
        tableTimeConfigs.set(key, { ...config })
      } else {
        tableTimeConfigs.delete(key)
      }
    })
  }
  timeDialog.visible = false
  ElMessage.success(timeDialog.mode === 'batch'
    ? t('wizard.appliedToTables', { count: selectedTables.value.length })
    : t('wizard.timeSetSingle', { table: timeDialog.table }))
}

/** 清除某表的时间窗口配置（回整表迁移） */
function clearTimeConfig(row) {
  tableTimeConfigs.delete(tableRowKey(row))
}

/** 根据搜索关键字过滤表列表 */
const filteredTableList = computed(() => {
  if (!tableSearch.value) return tableList.value
  const kw = tableSearch.value.toLowerCase()
  return tableList.value.filter(t => t.tableName.toLowerCase().includes(kw))
})

/** 实际渲染的表清单：超过渲染上限时截断，避免一次性挂载大量 DOM 造成卡顿 */
const displayTableList = computed(() => filteredTableList.value.slice(0, TABLE_RENDER_LIMIT))

/** 是否因超出渲染上限而截断展示 */
const isRenderLimited = computed(() => filteredTableList.value.length > TABLE_RENDER_LIMIT)

/** 来源身份必须包含数据源，避免切库后的同名表继承旧表选择或时间窗口。 */
function tableRowKey(row) {
  return JSON.stringify([form.srcSourceId, row.schema || '', row.tableName])
}

function tableQualifiedLabel(row) {
  return row.schema ? `${row.schema}.${row.tableName}` : row.tableName
}

/** 一键清空全部已选（含因搜索被隐藏但被 reserve-selection 保留的勾选） */
async function clearTableSelection() {
  selectedTables.value = []
  await nextTick()
  tableSelRef.value?.clearSelection()
}

/** v3.24：全选全部 N 张表——表清单超出渲染上限（TABLE_RENDER_LIMIT）时表头全选仅选中展示的前 N 张，
 *  直接按过滤后的全表集纳入选中。可见行还需同步给 el-table，否则下一次勾选
 *  selection-change 会覆盖掉未挂载行的业务选择集，造成静默漏迁。 */
function selectAllTables() {
  if (submitting.value) return
  if (!isRenderLimited.value) {
    tableSelRef.value?.toggleAllSelection()
    return
  }
  const revision = wizardRevision
  ElMessageBox.confirm(
    `${t('wizard.selectAllConfirm', { count: filteredTableList.value.length })}${t('wizard.selectAllDetail', { limit: TABLE_RENDER_LIMIT })}`,
    t('wizard.selectAllTitle'),
    { confirmButtonText: t('wizard.selectAllAction'), cancelButtonText: t('common.cancel'), type: 'warning' }
  ).then(async () => {
    if (disposed || submitting.value || revision !== wizardRevision) return
    selectedTables.value = [...filteredTableList.value]
    await syncVisibleTableSelection()
    ElMessage.success(t('wizard.selectedAll', { count: selectedTables.value.length }))
  }).catch(() => {})
}

/** 将业务选择集投射到当前可见表格，搜索/截断切换后仍能正确显示选中状态。 */
async function syncVisibleTableSelection() {
  await nextTick()
  if (!tableSelRef.value) return
  const selectedKeys = new Set(selectedTables.value.map(tableRowKey))
  syncingVisibleTableSelection = true
  try {
    displayTableList.value.forEach(row => {
      tableSelRef.value.toggleRowSelection(row, selectedKeys.has(tableRowKey(row)))
    })
  } finally {
    syncingVisibleTableSelection = false
  }
}

// reserve-selection 只会记住组件实际处理过的行；用户改变搜索范围时，补齐当前
// 可见行的选择状态，避免“全选全部”后的已选行看起来未勾选。
watch(displayTableList, () => {
  syncVisibleTableSelection()
})

function invalidatePreview() {
  previewRequest++
  ddlPreview.value = ''
  previewError.value = ''
  previewLoading.value = false
  if (previewTable.value && !selectedTables.value.some(row => tableRowKey(row) === previewTable.value)) {
    previewTable.value = ''
  }
}

// 请求失效由选择变化同步触发，而非依赖下一次请求；A→B→A 也不能接收旧 A 的响应。
watch(() => [form.srcSourceId, JSON.stringify(form.srcSchema)], ([sourceId], [previousSourceId]) => {
  sourceSchemaRequest++
  srcSchemaLoading.value = false
  if (sourceId !== previousSourceId) {
    srcSchemaList.value = []
    schemaMappings.clear()
  }
  tableRequest++
  tableLoading.value = false
  tableList.value = []
  selectedTables.value = []
  tableTimeConfigs.clear()
  tableFilterConfigs.clear()
  tableBatchIntervals.clear()
  filterDialog.visible = false
  filterDialog.targetKeys = []
  tableSearch.value = ''
  timeFieldRequest++
  batchTimeRequest++
  timeDialog.visible = false
  timeDialog.targetKey = ''
  timeDialog.fieldOptions = []
  timeDialog.fieldLoading = false
  batchDialog.visible = false
  batchDialog.rows = []
  // 先清掉旧勾选。延迟到 nextTick 会让 selection-change([]) 覆盖本轮导入刚恢复的表。
  tableSelRef.value?.clearSelection()
}, { flush: 'sync' })

watch(() => [form.destSourceId, form.destSchema], ([sourceId], [previousSourceId]) => {
  destinationSchemaRequest++
  destSchemaLoading.value = false
  if (sourceId !== previousSourceId) {
    destSchemaList.value = []
    schemaMappings.clear()
  }
}, { flush: 'sync' })

watch(() => JSON.stringify([
  form.srcSourceId, form.srcSchema, form.destSourceId, form.destSchema,
  form.migrateMode, form.createTableStrategy, [...schemaMappings], selectedTables.value.map(tableRowKey)
]), () => {
  // 配置变化后允许重新选择同一张表；单选组件不会为未变化的值再次触发 change。
  // 仅此处清空选择，previewTable 自身的 watcher 不能清掉用户刚选中的表。
  previewTable.value = ''
  invalidatePreview()
}, { flush: 'sync' })
watch(previewTable, invalidatePreview, { flush: 'sync' })

// 配置每次变化都撤销旧预检，包括 A→B→A，提交重试保持原幂等申请和快照。
watch([form, selectedTables, tableTimeConfigs, tableFilterConfigs, tableBatchIntervals, schemaMappings], () => {
  wizardRevision++
  preflightRequest++
  preflightReport.value = null
  preflightError.value = ''
  preflightLoading.value = false
  creationRequest = null
}, { deep: true, flush: 'sync' })

onBeforeUnmount(() => {
  disposed = true
  wizardRevision++
  sourceSchemaRequest++
  destinationSchemaRequest++
  tableRequest++
  previewRequest++
  timeFieldRequest++
  batchTimeRequest++
  preflightRequest++
})

/** 步骤1 表单校验规则 */
const step0Rules = computed(() => ({
  name: [{ required: true, message: t('project.nameRequired'), trigger: 'blur' }],
  srcSourceId: [{ required: true, message: t('project.sourceRequired'), trigger: 'change' }],
  destSourceId: [{ required: true, message: t('project.targetRequired'), trigger: 'change' }]
}))

const srcSourceName = computed(() => {
  const ds = sourceList.value.find(s => s.id === form.srcSourceId)
  return ds ? sourceLabel(ds) : '-'
})

const destSourceName = computed(() => {
  const ds = sourceList.value.find(s => s.id === form.destSourceId)
  return ds ? sourceLabel(ds) : '-'
})

function sourceLabel(source) {
  return `${source.name} (${dbTypeLabel(source.dbType, t)})`
}

/** 迁移模式选项说明 */
const migrateModeHint = computed(() => {
  const map = {
    1: 'wizard.migrateModeHint.structure',
    2: 'wizard.migrateModeHint.data',
    3: 'wizard.migrateModeHint.all'
  }
  return map[form.migrateMode] ? t(map[form.migrateMode]) : ''
})

/** 建表策略选项说明；仅数据迁移任务不涉及建表，策略自动被忽略 */
const createTableStrategyHint = computed(() => {
  if (form.migrateMode === 2) {
    return t('wizard.tableStrategyHint.data')
  }
  const map = {
    1: 'wizard.tableStrategyHint.auto',
    2: 'wizard.tableStrategyHint.overwrite',
    3: 'wizard.tableStrategyHint.skip',
    4: 'wizard.tableStrategyHint.ifNotExists'
  }
  return map[form.createTableStrategy] ? t(map[form.createTableStrategy]) : ''
})

onMounted(async () => {
  loadMigrationDefaults()
  try {
    const options = await loadSourceOptions({ current: () => !disposed })
    if (!disposed) sourceList.value = options
  } catch {
    if (!disposed) sourcesFailed.value = true
  } finally {
    if (!disposed) sourcesLoading.value = false
  }
})

/** 根据数据源 ID 获取其 dbName，用于默认选中 Schema */
function getDbNameById(sourceId) {
  const ds = sourceList.value.find(s => s.id === sourceId)
  return ds ? ds.dbName : ''
}

/** 源数据源变更时，加载 Schema 列表，默认选中 dbName */
async function onSrcSourceChange() {
  tableRequest++
  tableLoading.value = false
  tableList.value = []
  selectedTables.value = []
  srcSchemaList.value = []
  form.srcSchema = []
  const sourceId = form.srcSourceId
  const request = ++sourceSchemaRequest
  const isCurrent = () => !disposed && request === sourceSchemaRequest && sourceId === form.srcSourceId
  if (form.srcSourceId) {
    srcSchemaLoading.value = true
    try {
      const res = await getSourceSchemas(sourceId)
      if (!isCurrent()) return
      srcSchemaList.value = res || []
      // 默认选中数据库名对应的 Schema
      const dbName = getDbNameById(sourceId)
      if (dbName && srcSchemaList.value.includes(dbName)) {
        form.srcSchema = [dbName]
      }
    } catch (err) {
      // 错误提示已由 request.js 统一弹出
      if (isCurrent()) console.error('获取源 Schema 列表失败：', err)
    } finally {
      if (isCurrent()) srcSchemaLoading.value = false
    }
  }
}

/** 源 Schema 变更时，重新加载表清单 */
async function onSrcSchemaChange() {
  const sourceId = form.srcSourceId
  const schemaIdentity = JSON.stringify(form.srcSchema)
  tableList.value = []
  selectedTables.value = []
  await nextTick()
  tableSelRef.value?.clearSelection()
  if (!disposed && sourceId === form.srcSourceId && schemaIdentity === JSON.stringify(form.srcSchema) && sourceId) {
    await loadTables()
  }
}

/** 目标数据源变更时，加载 Schema 列表，默认选中 dbName */
async function onDestSourceChange() {
  destSchemaList.value = []
  form.destSchema = ''
  const sourceId = form.destSourceId
  const request = ++destinationSchemaRequest
  const isCurrent = () => !disposed && request === destinationSchemaRequest && sourceId === form.destSourceId
  if (form.destSourceId) {
    destSchemaLoading.value = true
    try {
      const res = await getSourceSchemas(sourceId)
      if (!isCurrent()) return
      destSchemaList.value = res || []
      // 默认选中数据库名对应的 Schema
      const dbName = getDbNameById(sourceId)
      if (dbName && destSchemaList.value.includes(dbName)) {
        form.destSchema = dbName
      }
    } catch (err) {
      // 错误提示已由 request.js 统一弹出
      if (isCurrent()) console.error('获取目标 Schema 列表失败：', err)
    } finally {
      if (isCurrent()) destSchemaLoading.value = false
    }
  }
}

/** 根据当前源数据源和 Schema 加载表清单（支持多 Schema） */
async function loadTables() {
  const request = ++tableRequest
  const sourceId = form.srcSourceId
  const schemaParam = form.srcSchema.length > 0 ? form.srcSchema.join(',') : undefined
  const isCurrent = () => !disposed && request === tableRequest && sourceId === form.srcSourceId
  tableLoading.value = true
  try {
    const res = await getSourceTables(sourceId, schemaParam)
    if (!isCurrent()) return
    tableList.value = res || []
  } catch (err) {
    // 错误提示已由 request.js 统一弹出
    if (isCurrent()) console.error('获取表清单失败：', err)
  } finally {
    if (isCurrent()) tableLoading.value = false
  }
}

function onTableSelect(selection) {
  if (syncingVisibleTableSelection) return

  const selectedByKey = new Map(selectedTables.value.map(row => [tableRowKey(row), row]))
  const visibleKeys = new Set(displayTableList.value.map(tableRowKey))
  // 当前回调只代表已渲染行；先替换它们的状态，保留被搜索或渲染上限隐藏的已选表。
  visibleKeys.forEach(key => selectedByKey.delete(key))
  selection.forEach(row => selectedByKey.set(tableRowKey(row), row))
  selectedTables.value = tableList.value.filter(row => selectedByKey.has(tableRowKey(row)))
}

/** 步骤前进校验 */
async function nextStep() {
  if (submitting.value || templateLoading.value) return
  if (srcSchemaLoading.value || destSchemaLoading.value || tableLoading.value || previewLoading.value) {
    ElMessage.warning(t('wizard.selectionLoading'))
    return
  }
  if (currentStep.value === 0) {
    const revision = wizardRevision
    const valid = await step0FormRef.value.validate().catch(() => false)
    if (!valid) return
    if (currentStep.value !== 0) return
    if (revision !== wizardRevision) {
      ElMessage.warning(t('wizard.selectionChanged'))
      return
    }
    if (form.srcSourceId === form.destSourceId) {
      ElMessage.warning(t('project.sourceTargetSame'))
      return
    }
    // 先切到步骤2：立即展示表格加载中（v-loading），再异步拉取表清单，
    // 避免表多/库慢时长时间卡在步骤1没有任何反馈
    currentStep.value++
    if (tableList.value.length === 0 && form.srcSourceId) {
      await loadTables()
    }
    return
  }
  if (currentStep.value === 1 && !validateSelectedTables()) return
  if (currentStep.value === 2 && !preflightReport.value?.valid) {
    if (!await runPreflight()) return
  }
  currentStep.value++
}

/** 加载 DDL 预览 */
async function loadDDLPreview() {
  const request = ++previewRequest
  if (!previewTable.value) {
    invalidatePreview()
    return
  }
  const isCurrent = () => !disposed && request === previewRequest
  previewLoading.value = true
  previewError.value = ''
  ddlPreview.value = ''
  try {
    const destDs = sourceList.value.find(s => s.id === form.destSourceId)
    const selectedTable = selectedTables.value.find(t => tableRowKey(t) === previewTable.value)
    if (!selectedTable) throw new Error(t('wizard.previewTableMissing'))
    const schema = selectedTable?.schema || (form.srcSchema.length > 0 ? form.srcSchema[0] : '')
    const res = await previewDDL({
      sourceId: form.srcSourceId,
      destSourceId: form.destSourceId,
      tableName: selectedTable.tableName,
      destDbType: destDs?.dbType || 'MYSQL',
      sourceSchema: schema,
      schema,
      destSchema: targetSchemaFor(selectedTable),
      destTable: selectedTable.tableName
    }, { silent: true })
    if (isCurrent()) ddlPreview.value = res
  } catch (err) {
    if (isCurrent()) {
      previewError.value = err?.message || t('wizard.previewSourceUnavailable')
      ddlPreview.value = ''
    }
  } finally {
    if (isCurrent()) previewLoading.value = false
  }
}

function validateSelectedTables() {
  if (selectedTables.value.length === 0) {
    ElMessage.warning(t('wizard.noTableSelected'))
    return false
  }
  const available = new Set(tableList.value.map(tableRowKey))
  if (selectedTables.value.some(row => !available.has(tableRowKey(row))) || typeof form.destSchema !== 'string') {
    ElMessage.warning(t('wizard.selectionChanged'))
    return false
  }
  // 与服务端目标占用检查保持同一保守身份规则，避免跨源 Schema 的同名表合流。
  const targets = new Set()
  for (const row of selectedTables.value) {
    const targetSchema = targetSchemaFor(row)
    if (!targetSchema || !destSchemaList.value.includes(targetSchema)) {
      ElMessage.warning(t('wizard.m3.mappingRequired'))
      return false
    }
    const target = JSON.stringify([targetSchema.trim().toLowerCase(), row.tableName.trim().toLowerCase()])
    if (targets.has(target)) {
      const table = `${targetSchema}.${row.tableName}`
      ElMessage.warning(t('wizard.targetTableConflict', { table }))
      return false
    }
    targets.add(target)
  }
  return true
}

function buildConfiguration() {
  const tasks = selectedTables.value.map(table => {
    const time = getTimeConfig(table)
    return {
      srcSchema: table.schema || null,
      srcTable: table.tableName,
      destSchema: targetSchemaFor(table),
      destTable: table.tableName,
      migrateMode: form.migrateMode,
      batchSize: form.batchSize,
      batchIntervalMs: getBatchInterval(table),
      timeField: time?.timeField || null,
      timeStart: time?.timeStart || null,
      timeEnd: time?.timeEnd || null,
      whereCondition: getFilterConfig(table) || null
    }
  })
  return {
    version: 1,
    project: {
      name: form.name.trim(), srcSourceId: form.srcSourceId, destSourceId: form.destSourceId,
      srcSchema: [...new Set(tasks.map(task => task.srcSchema).filter(Boolean))].join(','),
      destSchema: [...new Set(tasks.map(task => task.destSchema))].join(','),
      createTableStrategy: form.createTableStrategy, conflictStrategy: form.conflictStrategy,
      description: form.description.trim() || null
    },
    tasks
  }
}

function buildTemplate() {
  if (!validateSelectedTables() || !form.name.trim()) throw new Error(t('wizard.m3.invalidTemplate'))
  return {
    format: 'sql-manager-migration-template', version: 1,
    configuration: buildConfiguration(),
    schemaMappings: mappingRows.value.map(row => ({ source: row.source, target: row.target }))
  }
}

function exportTemplate() {
  try {
    const value = buildTemplate()
    const url = URL.createObjectURL(new Blob([JSON.stringify(value, null, 2)], { type: 'application/json' }))
    const link = document.createElement('a')
    link.href = url
    link.download = 'migration-template-v1.json'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 0)
  } catch (err) {
    templateError.value = getErrorMessage(err, t('wizard.m3.invalidTemplate'))
  }
}

/** 只接受可复现的配置字段，凭据、预检结果及未知字段一律拒绝。 */
function parseTemplate(text) {
  const invalid = () => { throw new Error(t('wizard.m3.invalidTemplate')) }
  if (typeof text !== 'string' || text.length > 2 * 1024 * 1024) invalid()
  let value
  try { value = JSON.parse(text) } catch { invalid() }
  const shape = (object, fields) => {
    if (!object || typeof object !== 'object' || Array.isArray(object)
        || Object.keys(object).some(key => !fields.includes(key))) invalid()
  }
  const string = (item, limit, required = false, multiline = false) => {
    if (item == null && !required) return
    if (typeof item !== 'string' || item.length > limit || (required && !item.trim())) invalid()
    const hasControlCharacter = [...item].some(character => {
      const code = character.charCodeAt(0)
      return code < 32 && !(multiline && [9, 10, 13].includes(code))
    })
    if (hasControlCharacter) invalid()
  }
  const integer = (item, min, max) => {
    if (!Number.isSafeInteger(item) || item < min || item > max) invalid()
  }
  shape(value, ['format', 'version', 'configuration', 'schemaMappings'])
  if (value.format !== 'sql-manager-migration-template' || value.version !== 1) invalid()
  const config = value.configuration
  shape(config, ['version', 'project', 'tasks'])
  if (config.version !== 1 || !Array.isArray(config.tasks) || !config.tasks.length || config.tasks.length > 1000) invalid()
  const project = config.project
  shape(project, ['name', 'srcSourceId', 'destSourceId', 'srcSchema', 'destSchema', 'createTableStrategy', 'conflictStrategy', 'description'])
  string(project.name, 128, true)
  string(project.description, 2000, false, true)
  string(project.srcSchema, 2000)
  string(project.destSchema, 2000)
  integer(project.srcSourceId, 1, Number.MAX_SAFE_INTEGER)
  integer(project.destSourceId, 1, Number.MAX_SAFE_INTEGER)
  if (project.srcSourceId === project.destSourceId) invalid()
  integer(project.createTableStrategy, 1, 4)
  integer(project.conflictStrategy, 1, 3)
  const mappings = new Map()
  if (!Array.isArray(value.schemaMappings) || !value.schemaMappings.length || value.schemaMappings.length > 1000) invalid()
  value.schemaMappings.forEach(mapping => {
    shape(mapping, ['source', 'target'])
    string(mapping.source, 128, true)
    string(mapping.target, 128, true)
    if (mappings.has(mapping.source)) invalid()
    mappings.set(mapping.source, mapping.target)
  })
  const sources = new Set()
  const targets = new Set()
  config.tasks.forEach(task => {
    shape(task, ['srcSchema', 'srcTable', 'destSchema', 'destTable', 'migrateMode', 'batchSize', 'batchIntervalMs', 'whereCondition', 'timeField', 'timeStart', 'timeEnd'])
    for (const field of ['srcSchema', 'srcTable', 'destSchema', 'destTable']) string(task[field], 128, true)
    for (const field of ['timeField', 'timeStart', 'timeEnd']) string(task[field], field === 'timeField' ? 128 : 19)
    string(task.whereCondition, 1024, false, true)
    integer(task.migrateMode, 1, 3)
    integer(task.batchSize, 1, MAX_BATCH_SIZE)
    if (task.batchIntervalMs !== undefined) integer(task.batchIntervalMs, 0, MAX_BATCH_INTERVAL_MS)
    // 当前向导的模式和批次为全局配置，模板不得隐式丢弃逐表差异。
    if (task.migrateMode !== config.tasks[0].migrateMode || task.batchSize !== config.tasks[0].batchSize
        || task.destTable !== task.srcTable || mappings.get(task.srcSchema) !== task.destSchema
        || ((task.timeStart || task.timeEnd) && !task.timeField)) invalid()
    const sourceKey = JSON.stringify([task.srcSchema, task.srcTable])
    const targetKey = JSON.stringify([task.destSchema.trim().toLowerCase(), task.destTable.trim().toLowerCase()])
    if (sources.has(sourceKey) || targets.has(targetKey)) invalid()
    sources.add(sourceKey)
    targets.add(targetKey)
  })
  return value
}

async function importTemplate(text) {
  if (submitting.value || templateLoading.value || disposed) return false
  templateError.value = ''
  let value
  try { value = parseTemplate(text) } catch (err) {
    templateError.value = getErrorMessage(err, t('wizard.m3.invalidTemplate'))
    return false
  }
  const { project, tasks } = value.configuration
  if (![project.srcSourceId, project.destSourceId].every(id => sourceList.value.some(source => source.id === id))) {
    templateError.value = t('wizard.m3.templateSourceMissing')
    return false
  }
  const revision = wizardRevision
  templateLoading.value = true
  try {
    const schemas = [...new Set(tasks.map(task => task.srcSchema))]
    const [sourceSchemas, targetSchemas, tables] = await Promise.all([
      getSourceSchemas(project.srcSourceId), getSourceSchemas(project.destSourceId),
      getSourceTables(project.srcSourceId, schemas.join(','))
    ])
    if (disposed || revision !== wizardRevision) return false
    const selected = tasks.map(task => (tables || []).find(row => row.schema === task.srcSchema && row.tableName === task.srcTable))
    if (schemas.some(schema => !sourceSchemas?.includes(schema)) || selected.some(row => !row)
        || value.schemaMappings.some(mapping => !sourceSchemas?.includes(mapping.source) || !targetSchemas?.includes(mapping.target))) {
      throw new Error(t('wizard.m3.templateMetadataChanged'))
    }
    Object.assign(form, {
      name: project.name, srcSourceId: project.srcSourceId, destSourceId: project.destSourceId,
      srcSchema: schemas, destSchema: tasks[0].destSchema,
      createTableStrategy: project.createTableStrategy, conflictStrategy: project.conflictStrategy,
      batchSize: tasks[0].batchSize,
      description: project.description || '', migrateMode: tasks[0].migrateMode
    })
    srcSchemaList.value = sourceSchemas
    destSchemaList.value = targetSchemas
    tableList.value = tables
    selectedTables.value = selected
    schemaMappings.clear()
    value.schemaMappings.forEach(mapping => schemaMappings.set(mapping.source, mapping.target))
    tableTimeConfigs.clear()
    tableFilterConfigs.clear()
    tableBatchIntervals.clear()
    tasks.forEach((task, index) => {
      const key = tableRowKey(selected[index])
      if (task.batchIntervalMs > 0) tableBatchIntervals.set(key, task.batchIntervalMs)
      if (task.timeField) tableTimeConfigs.set(key, { timeField: task.timeField, timeStart: task.timeStart || '', timeEnd: task.timeEnd || '' })
      if (task.whereCondition) tableFilterConfigs.set(key, task.whereCondition)
    })
    // 导入只恢复配置，预检必须在当前数据源和元数据上重新执行。
    preflightReport.value = null
    creationRequest = null
    currentStep.value = 2
    await syncVisibleTableSelection()
    ElMessage.success(t('wizard.m3.templateImported'))
    return true
  } catch (err) {
    if (!disposed) templateError.value = getErrorMessage(err, t('wizard.m3.templateImportFailed'))
    return false
  } finally {
    if (!disposed) templateLoading.value = false
  }
}

async function onTemplateFile(event) {
  const file = event.target.files?.[0]
  try {
    if (!file) return
    if (file.size > 2 * 1024 * 1024) throw new Error(t('wizard.m3.invalidTemplate'))
    await importTemplate(await file.text())
  } catch (err) {
    templateError.value = getErrorMessage(err, t('wizard.m3.templateImportFailed'))
  } finally {
    event.target.value = ''
  }
}

async function runPreflight() {
  if (submitting.value || templateLoading.value || preflightLoading.value || disposed || !validateSelectedTables()) return false
  if (!form.name.trim() || !form.srcSourceId || !form.destSourceId || form.srcSourceId === form.destSourceId) {
    ElMessage.warning(t('wizard.selectionChanged'))
    return false
  }
  const request = ++preflightRequest
  const revision = wizardRevision
  const configuration = buildConfiguration()
  preflightReport.value = null
  preflightError.value = ''
  creationRequest = null
  preflightLoading.value = true
  try {
    const report = await preflightMigration(configuration, { silent: true })
    if (disposed || request !== preflightRequest || revision !== wizardRevision) return false
    if (report?.version !== 1 || !Array.isArray(report.configuration?.tasks) || !/^[a-f0-9]{64}$/.test(report.planHash || '')
        || report.configuration.tasks.length !== configuration.tasks.length
        || configuration.tasks.some((task, i) => task.batchIntervalMs !== (report.configuration.tasks[i]?.batchIntervalMs ?? 0))
        || !Array.isArray(report.tables) || !Array.isArray(report.checks) || typeof report.valid !== 'boolean') {
      throw new Error(t('wizard.m3.invalidReport'))
    }
    preflightReport.value = report
    return report.valid
  } catch (err) {
    if (!disposed && request === preflightRequest && revision === wizardRevision) {
      preflightError.value = getErrorMessage(err, t('wizard.m3.preflightFailed'))
    }
    return false
  } finally {
    if (!disposed && request === preflightRequest) preflightLoading.value = false
  }
}

/** 原子创建会在服务端重验同一份预检计划，失败重试复用已冻结的幂等申请。 */
async function submitProject() {
  if (submitting.value || templateLoading.value || disposed) return
  if (srcSchemaLoading.value || destSchemaLoading.value || tableLoading.value || previewLoading.value) {
    ElMessage.warning(t('wizard.selectionLoading'))
    return
  }
  if (!form.srcSourceId || !form.destSourceId || !form.name.trim()) {
    ElMessage.warning(t('wizard.selectionChanged'))
    return
  }
  if (form.srcSourceId === form.destSourceId) {
    ElMessage.warning(t('project.sourceTargetSame'))
    return
  }
  if (!validateSelectedTables()) return
  if (!preflightReport.value?.valid) {
    ElMessage.warning(t('wizard.m3.preflightRequired'))
    return
  }
  const revision = wizardRevision
  if (!creationRequest) {
    creationRequest = {
      configuration: JSON.parse(JSON.stringify(preflightReport.value.configuration)),
      expectedHash: preflightReport.value.planHash,
      idempotencyKey: crypto.randomUUID()
    }
  }
  const payload = creationRequest
  submitting.value = true
  submitError.value = ''
  try {
    const created = await createCheckedProject(payload, { silent: true })
    if (!created?.id) throw new Error(t('wizard.m3.invalidCreationResponse'))
    if (!disposed) {
      if (revision === wizardRevision) {
        ElMessage.success(t('wizard.created', { count: payload.configuration.tasks.length }))
        router.push('/project')
      } else {
        submitError.value = t('wizard.m3.createdPreviousConfiguration', { id: created.id })
      }
    }
  } catch (err) {
    if (!disposed) {
      submitError.value = t('wizard.m3.createFailed', { reason: getErrorMessage(err, t('wizard.taskCreateFailed')) })
      // 409/422 明确要求重新预检，网络结果未知时保留申请供幂等重试。
      if (['m3.preflightChanged', 'm3.preflightFailed'].includes(err?.messageKey)) {
        preflightReport.value = null
        creationRequest = null
      }
    }
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.project-wizard { padding: 0; padding-bottom: 24px; }
.card-header { display: flex; align-items: center; gap: var(--workbench-space-2); }
.card-header h1 { font-size: var(--workbench-font-title); font-weight: 650; line-height: 1.35; overflow-wrap: anywhere; }
.card-header .el-steps { flex: 1; min-width: 0; }
.card-header :deep(.el-step__title) { padding: 6px 3px 0; font-size: 14px; line-height: 1.4; }
.card-header :deep(.el-step__head.is-process) { color: var(--workbench-accent); border-color: currentColor; }
.card-header :deep(.el-step__title.is-process) { color: var(--workbench-accent); }
.template-actions .el-button + .el-button { margin-left: 0; }
.step-content { padding: 20px 0; min-height: 300px; }
.wizard-field,
.preview-select { width: 400px; }
.ddl-preview { font-family: 'Courier New', monospace; font-size: 14px; margin-top: 12px; }
.strategy-hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.6; margin-top: 4px; max-width: 560px; }
.wizard-warning { color: var(--el-color-warning); }
.time-summary {
  max-width: 100%;
  padding: 3px 6px;
  border: 1px solid var(--el-color-warning-light-7);
  border-radius: var(--el-border-radius-base);
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning);
  font-size: var(--workbench-font-meta);
  overflow-wrap: anywhere;
  cursor: pointer;
}
.batch-windows {
  container-type: inline-size;
  list-style: none;
  margin-top: var(--workbench-space-2);
  border-top: 1px solid var(--workbench-border);
}
.batch-window {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.3fr) repeat(2, minmax(198px, 1fr));
  align-items: end;
  gap: 12px;
  padding-block: 12px;
  border-bottom: 1px solid var(--workbench-border);
}
.batch-window > div { min-width: 0; }
.batch-window > div > span { display: block; margin-block: 4px; font-size: var(--workbench-font-meta); }
.window-table { align-self: center; overflow-wrap: anywhere; }
@container (max-width: 780px) {
  .batch-window { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--workbench-space-1); }
  .window-table, .window-field { grid-column: 1 / -1; }
}
@container (max-width: 438px) {
  .batch-window { grid-template-columns: minmax(0, 1fr); }
}
/* Element Plus 将日期面板挂到 body，按可见视口约束日历及底部操作。 */
:global(.wizard-datetime-popper .el-date-picker) {
  max-width: calc(100vw - 24px);
  max-height: calc(100dvh - 24px);
  overflow: auto;
}
:global(.wizard-datetime-popper .el-date-picker .el-picker-panel__content) { width: auto; }
.template-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
.schema-mapping-table { margin-bottom: 16px; }
.preflight-panel { display: grid; gap: 12px; padding-bottom: 20px; }
.wizard-footer {
  position: sticky;
  bottom: 0;
  z-index: 20;
  margin-top: 16px;
  background: var(--el-bg-color);
  padding: 14px 16px calc(14px + env(safe-area-inset-bottom));
  text-align: center;
  border-top: 1px solid var(--el-border-color-lighter);
  border-radius: 0 0 8px 8px;
  box-shadow: 0 -2px 8px rgba(0, 0, 0, 0.06);
}

@media (max-width: 980px) {
  .card-header {
    align-items: flex-start;
    flex-direction: column;
    gap: 12px;
  }

  .card-header .el-steps { width: 100%; }
}
@media (max-width: 767px) {
  .card-header :deep(.el-step__title) { font-size: 12px; overflow-wrap: anywhere; }

  .step-content :deep(.el-form-item) {
    flex-direction: column;
    align-items: stretch;
  }

  .step-content :deep(.el-form-item__label) {
    width: 100% !important;
    justify-content: flex-start;
    padding-right: 0;
    margin-bottom: 8px;
  }

  .step-content :deep(.el-form-item__content) {
    margin-left: 0 !important;
    min-width: 0;
    width: 100%;
  }

  .wizard-field,
  .preview-select {
    width: 100%;
    max-width: 400px;
  }

  .step-content > div[style*="display: flex"] {
    flex-wrap: wrap;
  }

  .step-content > div[style*="display: flex"] > span:last-child {
    width: 100%;
    margin-left: 0 !important;
  }

  .wizard-footer {
    padding-left: 12px;
    padding-right: 12px;
    display: flex;
    justify-content: center;
    flex-wrap: wrap;
    gap: 8px;
  }
}
</style>
