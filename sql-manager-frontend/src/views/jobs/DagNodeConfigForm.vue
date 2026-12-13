<template>
  <div class="dag-structured-form" data-testid="dag-structured-form">
    <div class="dsf-header">
      <span class="dsf-title">{{ t('jobs.dag.structuredEditor') }} · <code>{{ node.kind }}</code></span>
      <el-button size="small" text type="primary" data-testid="dag-toggle-json-mode" @click="jsonMode = !jsonMode">
        {{ jsonMode ? t('jobs.dag.switchToForm') : t('jobs.dag.switchToJson') }}
      </el-button>
    </div>

    <template v-if="!jsonMode && !forceJson && supportsStructured">
      <template v-if="node.kind === 'MAP'">
        <div v-for="(item, idx) in listOf('mappings')" :key="idx" class="dsf-row">
          <input :value="item.source || ''" :placeholder="t('jobs.dag.from')" :disabled="disabled" @input="updateListItem('mappings', idx, 'source', $event.target.value)">
          <span class="dsf-arrow">→</span>
          <input :value="item.target || ''" :placeholder="t('jobs.dag.to')" :disabled="disabled" @input="updateListItem('mappings', idx, 'target', $event.target.value)">
          <el-button size="small" :disabled="disabled" @click="removeListItem('mappings', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('mappings', { source: '', target: '' })">{{ t('jobs.addMapping') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'PROJECT'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-row">
          <input :value="typeof item === 'string' ? item : (item.name || item.source || '')" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updateStringListItem('fields', idx, $event.target.value)">
          <el-button size="small" :disabled="disabled" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', '')">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'FILTER'">
        <div class="dsf-row dsf-row-3">
          <input :value="predicateConfig.field || ''" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updatePredicate('field', $event.target.value)">
          <select :value="predicateConfig.op || 'EQ'" :disabled="disabled" @change="updatePredicate('op', $event.target.value)">
            <option v-for="op in filterOps" :key="op" :value="op">{{ op }}</option>
          </select>
          <input v-if="predicateConfig.op !== 'IS_NULL' && predicateConfig.op !== 'IS_NOT_NULL'" :value="predicateConfig.value ?? ''" :placeholder="t('jobs.chain.value')" :disabled="disabled" @input="updatePredicate('value', $event.target.value)">
        </div>
      </template>

      <template v-else-if="node.kind === 'TYPE_CAST'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-row">
          <input :value="item.name || ''" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
          <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateListItem('fields', idx, 'type', $event.target.value)">
            <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
          </select>
          <el-button size="small" :disabled="disabled" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', type: 'STRING' })">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'STRING' || node.kind === 'TEXT'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-row">
          <input :value="item.name || ''" :placeholder="t('jobs.chain.stringField')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
          <select :value="item.action || 'TRIM'" :disabled="disabled" @change="updateListItem('fields', idx, 'action', $event.target.value)">
            <option v-for="act in (node.kind === 'TEXT' ? textActions : stringActions)" :key="act" :value="act">{{ act }}</option>
          </select>
          <el-button size="small" :disabled="disabled" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', action: 'TRIM' })">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'NULL_POLICY'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-row dsf-row-3">
          <input :value="item.name || ''" :placeholder="t('jobs.chain.nullField')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
          <select :value="item.action || 'FAIL'" :disabled="disabled" @change="updateNullPolicyAction(idx, $event.target.value)">
            <option value="FAIL">FAIL</option>
            <option value="DEFAULT">DEFAULT</option>
          </select>
          <input v-if="item.action === 'DEFAULT'" :value="item.value ?? ''" :placeholder="t('jobs.chain.nullValue')" :disabled="disabled" @input="updateListItem('fields', idx, 'value', $event.target.value)">
          <el-button size="small" :disabled="disabled" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', action: 'FAIL' })">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'SORT'">
        <div v-for="(item, idx) in listOf('keys')" :key="idx" class="dsf-row dsf-row-3">
          <input :value="item.field || ''" :placeholder="t('jobs.chain.sortKeyField')" :disabled="disabled" @input="updateListItem('keys', idx, 'field', $event.target.value)">
          <select :value="item.direction || 'ASC'" :disabled="disabled" @change="updateListItem('keys', idx, 'direction', $event.target.value)">
            <option value="ASC">ASC</option>
            <option value="DESC">DESC</option>
          </select>
          <select :value="item.nulls || 'LAST'" :disabled="disabled" @change="updateListItem('keys', idx, 'nulls', $event.target.value)">
            <option value="LAST">NULLS LAST</option>
            <option value="FIRST">NULLS FIRST</option>
          </select>
          <el-button size="small" :disabled="disabled" @click="removeListItem('keys', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('keys', { field: '', direction: 'ASC', nulls: 'LAST' })">{{ t('jobs.chain.addSortKey') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'DEDUP'">
        <div v-for="(item, idx) in listOf('keys')" :key="idx" class="dsf-row">
          <input :value="typeof item === 'string' ? item : ''" :placeholder="t('jobs.chain.dedupKeyField')" :disabled="disabled" @input="updateStringListItem('keys', idx, $event.target.value)">
          <el-button size="small" :disabled="disabled" @click="removeListItem('keys', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('keys', '')">{{ t('jobs.chain.addDedupKey') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'ROUTE'">
        <div class="dsf-row">
          <label class="dsf-inline-label">
            {{ t('jobs.route.matchMode') }}
            <select :value="node.config?.matchMode || 'FIRST_MATCH'" :disabled="disabled" data-testid="route-match-mode" @change="updateField('matchMode', $event.target.value)">
              <option value="FIRST_MATCH">{{ t('jobs.route.firstMatch') }}</option>
              <option value="ALL_MATCH">{{ t('jobs.route.allMatch') }}</option>
            </select>
          </label>
        </div>
        <div v-for="(item, idx) in listOf('cases')" :key="item.port || idx" class="dsf-row dsf-row-4">
          <code class="dsf-port-tag">{{ item.port }}</code>
          <input :value="item.label || ''" :placeholder="t('jobs.route.branchLabel')" :disabled="disabled" @input="updateRouteCase(idx, 'label', $event.target.value)">
          <input :value="item.predicate?.field || ''" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updateRoutePredicate(idx, 'field', $event.target.value)">
          <select :value="item.predicate?.op || 'EQ'" :disabled="disabled" @change="updateRoutePredicate(idx, 'op', $event.target.value)">
            <option v-for="op in filterOps" :key="op" :value="op">{{ op }}</option>
          </select>
          <input v-if="item.predicate?.op !== 'IS_NULL' && item.predicate?.op !== 'IS_NOT_NULL'" :value="item.predicate?.value ?? ''" :placeholder="t('jobs.chain.value')" :disabled="disabled" @input="updateRoutePredicate(idx, 'value', $event.target.value)">
          <el-button size="small" :disabled="disabled || listOf('cases').length <= 1" @click="removeRouteCase(idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled || listOf('cases').length >= 8" data-testid="route-add-case" @click="addRouteCase">{{ t('jobs.route.addBranch') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'KAFKA_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.bootstrapServers') }}<input :value="node.config?.bootstrapServers || ''" :disabled="disabled" data-testid="kafka-bootstrap" @input="updateField('bootstrapServers', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.topic') }}<input :value="node.config?.topic || ''" :disabled="disabled" data-testid="kafka-topic" @input="updateField('topic', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.keyField') }}<input :value="node.config?.keyField || ''" :disabled="disabled" @input="updateField('keyField', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.acks') }}<select :value="node.config?.acks || 'all'" :disabled="disabled" @change="updateField('acks', $event.target.value)"><option value="all">all</option><option value="1">1</option><option value="0">0</option></select></label>
          <label>{{ t('jobs.budget.batchSize') }}<input type="number" min="1" max="500" :value="node.config?.batchSize ?? 100" :disabled="disabled" @input="updateField('batchSize', Number($event.target.value))"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="300" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'RABBITMQ_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.host') }}<input :value="node.config?.host || ''" :disabled="disabled" data-testid="rabbit-host" @input="updateField('host', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.port') }}<input type="number" min="1" max="65535" :value="node.config?.port ?? 5672" :disabled="disabled" @input="updateField('port', Number($event.target.value))"></label>
          <label>{{ t('jobs.outbound.virtualHost') }}<input :value="node.config?.virtualHost || '/'" :disabled="disabled" @input="updateField('virtualHost', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.exchange') }}<input :value="node.config?.exchange || ''" :disabled="disabled" data-testid="rabbit-exchange" @input="updateField('exchange', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.routingKey') }}<input :value="node.config?.routingKey || ''" :disabled="disabled" @input="updateField('routingKey', $event.target.value)"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="300" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'ROCKETMQ_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.namesrvAddr') }}<input :value="node.config?.namesrvAddr || ''" :disabled="disabled" data-testid="rocket-namesrv" @input="updateField('namesrvAddr', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.producerGroup') }}<input :value="node.config?.producerGroup || ''" :disabled="disabled" data-testid="rocket-group" @input="updateField('producerGroup', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.topic') }}<input :value="node.config?.topic || ''" :disabled="disabled" data-testid="rocket-topic" @input="updateField('topic', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.tag') }}<input :value="node.config?.tag || ''" :disabled="disabled" @input="updateField('tag', $event.target.value)"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="300" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'HTTP_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.url') }}<input :value="node.config?.url || ''" :disabled="disabled" data-testid="http-sink-url" @input="updateField('url', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.method') }}<select :value="node.config?.method || 'POST'" :disabled="disabled" @change="updateField('method', $event.target.value)"><option value="POST">POST</option><option value="PUT">PUT</option><option value="PATCH">PATCH</option></select></label>
          <label>{{ t('jobs.budget.batchSize') }}<input type="number" min="1" max="500" :value="node.config?.batchSize ?? 50" :disabled="disabled" @input="updateField('batchSize', Number($event.target.value))"></label>
          <label>{{ t('jobs.outbound.retryCount') }}<input type="number" min="0" max="5" :value="node.config?.retryCount ?? 2" :disabled="disabled" @input="updateField('retryCount', Number($event.target.value))"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="300" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'MASK'">
        <div v-for="(item, idx) in listOf('rules')" :key="idx" class="dsf-row">
          <input :value="item.field || ''" :disabled="disabled" :placeholder="t('jobs.p5.fieldName')" @input="updateListItem('rules', idx, 'field', $event.target.value)">
          <select :value="item.strategy || 'PHONE'" :disabled="disabled" @change="updateListItem('rules', idx, 'strategy', $event.target.value)">
            <option v-for="s in maskStrategies" :key="s" :value="s">{{ s }}</option>
          </select>
          <el-button size="small" :disabled="disabled" @click="removeListItem('rules', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('rules', { field: '', strategy: 'PHONE' })">+ {{ t('jobs.p5.addMaskField') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'EXPRESSION'">
        <div v-for="(item, idx) in listOf('rules')" :key="idx" class="dsf-row">
          <input :value="item.targetField || ''" :disabled="disabled" :placeholder="t('jobs.p5.targetField')" @input="updateListItem('rules', idx, 'targetField', $event.target.value)">
          <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateListItem('rules', idx, 'type', $event.target.value)">
            <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
          </select>
          <input :value="item.expression || ''" :disabled="disabled" :placeholder="t('jobs.p5.expressionPlaceholder')" @input="updateListItem('rules', idx, 'expression', $event.target.value)">
          <el-button size="small" :disabled="disabled" @click="removeListItem('rules', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('rules', { targetField: '', type: 'STRING', expression: '' })">+ {{ t('jobs.p5.addExpression') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'JSON_EXTRACT'">
        <div class="dsf-row">
          <input :value="node.config?.sourceField || ''" :disabled="disabled" :placeholder="t('jobs.p5.sourceJsonField')" @input="updateField('sourceField', $event.target.value)">
          <select :value="node.config?.onError || 'NULL'" :disabled="disabled" @change="updateField('onError', $event.target.value)">
            <option value="NULL">NULL</option>
            <option value="DEFAULT">DEFAULT</option>
            <option value="REJECT">REJECT</option>
          </select>
        </div>
        <div v-for="(item, idx) in listOf('extractions')" :key="idx" class="dsf-row">
          <input :value="item.path || ''" :disabled="disabled" placeholder="$.user.name" @input="updateListItem('extractions', idx, 'path', $event.target.value)">
          <input :value="item.targetField || ''" :disabled="disabled" :placeholder="t('jobs.p5.targetField')" @input="updateListItem('extractions', idx, 'targetField', $event.target.value)">
          <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateListItem('extractions', idx, 'type', $event.target.value)">
            <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
          </select>
          <el-button size="small" :disabled="disabled" @click="removeListItem('extractions', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('extractions', { path: '$.', targetField: '', type: 'STRING' })">+ {{ t('jobs.p5.addExtraction') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'UNNEST'">
        <div class="dsf-grid">
          <label>{{ t('jobs.p5.sourceField') }}<input :value="node.config?.sourceField || ''" :disabled="disabled" @input="updateField('sourceField', $event.target.value)"></label>
          <label>{{ t('jobs.p5.targetField') }}<input :value="node.config?.targetField || ''" :disabled="disabled" @input="updateField('targetField', $event.target.value)"></label>
          <label>{{ t('jobs.p5.delimiter') }}<input :value="node.config?.delimiter || ''" :disabled="disabled" placeholder=", (optional)" @input="updateField('delimiter', $event.target.value)"></label>
          <label>{{ t('jobs.p5.maxExpand') }}<input type="number" min="1" max="10000" :value="node.config?.maxExpandPerRow ?? 1000" :disabled="disabled" @input="updateField('maxExpandPerRow', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'ELASTICSEARCH_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.endpointUrl') }}<input :value="node.config?.endpointUrl || ''" :disabled="disabled" placeholder="https://es.example.com:9200" @input="updateField('endpointUrl', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.indexName') }}<input :value="node.config?.indexName || ''" :disabled="disabled" placeholder="dataforge_idx" @input="updateField('indexName', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.idField') }}<input :value="node.config?.idField || ''" :disabled="disabled" placeholder="id" @input="updateField('idField', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :disabled="disabled" @input="updateField('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.budget.batchSize') }}<input type="number" min="1" max="1000" :value="node.config?.batchSize ?? 100" :disabled="disabled" @input="updateField('batchSize', Number($event.target.value))"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="600" :value="node.config?.timeoutSeconds ?? 15" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'REDIS_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.host') }}<input :value="node.config?.host || ''" :disabled="disabled" placeholder="redis.example.com" @input="updateField('host', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.port') }}<input type="number" min="1" max="65535" :value="node.config?.port ?? 6379" :disabled="disabled" @input="updateField('port', Number($event.target.value))"></label>
          <label>{{ t('jobs.outbound.keyPrefix') }}<input :value="node.config?.keyPrefix || ''" :disabled="disabled" @input="updateField('keyPrefix', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.keyField') }}<input :value="node.config?.keyField || ''" :disabled="disabled" placeholder="id" @input="updateField('keyField', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.ttlSeconds') }}<input type="number" min="0" max="2592000" :value="node.config?.ttlSeconds ?? 0" :disabled="disabled" @input="updateField('ttlSeconds', Number($event.target.value))"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="600" :value="node.config?.timeoutSeconds ?? 15" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'OBJECT_STORAGE_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.storageUri') }}<input :value="node.config?.uri || ''" :disabled="disabled" placeholder="https://storage.example.com/exports/batch-{batch}.ndjson" @input="updateField('uri', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :disabled="disabled" @input="updateField('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.budget.batchSize') }}<input type="number" min="1" max="1000" :value="node.config?.batchSize ?? 500" :disabled="disabled" @input="updateField('batchSize', Number($event.target.value))"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="600" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>
    </template>

    <div v-show="jsonMode || forceJson || !supportsStructured" class="dsf-json-panel">
      <slot name="json-fallback" />
    </div>
  </div>
</template>

<script setup>
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { cloneJson, fieldTypes, maskStrategies } from './flowDefinition'

const props = defineProps({
  node: { type: Object, required: true },
  disabled: Boolean,
  forceJson: Boolean
})
const emit = defineEmits(['update:config'])
const { t } = useI18n()

const jsonMode = ref(false)
const structuredKinds = ['MAP', 'PROJECT', 'FILTER', 'TYPE_CAST', 'STRING', 'TEXT', 'NULL_POLICY', 'SORT', 'DEDUP', 'ROUTE', 'KAFKA_SINK', 'RABBITMQ_SINK', 'ROCKETMQ_SINK', 'HTTP_SINK', 'ELASTICSEARCH_SINK', 'REDIS_SINK', 'OBJECT_STORAGE_SINK', 'MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST']
const filterOps = ['EQ', 'NE', 'GT', 'GE', 'LT', 'LE', 'IN', 'IS_NULL', 'IS_NOT_NULL']
const stringActions = ['TRIM', 'UPPER', 'LOWER']
const textActions = ['TRIM', 'UPPER', 'LOWER', 'REPLACE', 'SUBSTRING']

const supportsStructured = computed(() => structuredKinds.includes(props.node?.kind))
const predicateConfig = computed(() => props.node?.config?.predicate || { field: '', op: 'EQ', value: '' })

function updatePredicate(field, value) {
  patchConfig(cfg => {
    const next = { field: '', op: 'EQ', ...(cfg.predicate || {}) }
    next[field] = value
    if (next.op === 'IS_NULL' || next.op === 'IS_NOT_NULL') {
      delete next.value
    }
    cfg.predicate = next
  })
}

function updateNullPolicyAction(index, action) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.fields) || !cfg.fields[index]) return
    cfg.fields[index].action = action
    if (action === 'FAIL') {
      delete cfg.fields[index].value
    } else if (cfg.fields[index].value === undefined) {
      cfg.fields[index].value = ''
    }
  })
}

function listOf(key) {
  return Array.isArray(props.node?.config?.[key]) ? props.node.config[key] : []
}

function patchConfig(mutator) {
  if (props.disabled) return
  const next = cloneJson(props.node.config || {})
  mutator(next)
  emit('update:config', next)
}

function updateField(key, value) {
  patchConfig(cfg => { cfg[key] = value })
}

function updateRouteCase(index, field, value) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases) || !cfg.cases[index]) return
    cfg.cases[index][field] = value
  })
}

function updateRoutePredicate(index, field, value) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases) || !cfg.cases[index]) return
    const next = { field: '', op: 'EQ', ...(cfg.cases[index].predicate || {}) }
    next[field] = value
    if (next.op === 'IS_NULL' || next.op === 'IS_NOT_NULL') delete next.value
    cfg.cases[index].predicate = next
  })
}

function addRouteCase() {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases)) cfg.cases = []
    if (cfg.cases.length >= 8) return
    const used = new Set(cfg.cases.map(c => c.port))
    let idx = 0
    while (used.has(`case_${idx}`) && idx < 8) idx++
    cfg.cases.push({ port: `case_${idx}`, label: `Branch ${idx + 1}`, predicate: { op: 'EQ', field: '', value: '' } })
  })
}

function removeRouteCase(index) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases) || cfg.cases.length <= 1) return
    cfg.cases.splice(index, 1)
  })
}

function addListItem(key, item) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg[key])) cfg[key] = []
    cfg[key].push(cloneJson(item))
  })
}

function removeListItem(key, index) {
  patchConfig(cfg => {
    if (Array.isArray(cfg[key])) cfg[key].splice(index, 1)
  })
}

function updateListItem(key, index, field, value) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg[key]) || !cfg[key][index]) return
    cfg[key][index][field] = value
  })
}

function updateStringListItem(key, index, value) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg[key])) return
    cfg[key][index] = value
  })
}
</script>

<style scoped>
.dag-structured-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px;
  border: 1px solid var(--el-border-color-lighter, #ebeef5);
  border-radius: 8px;
  background: #f8fafc;
}
.dsf-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.dsf-title {
  font-size: 12px;
  font-weight: 600;
  color: #334155;
}
.dsf-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.dsf-row input,
.dsf-row select {
  flex: 1;
  min-width: 110px;
  padding: 6px 8px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font-size: 13px;
  background: #ffffff;
}
.dsf-arrow {
  color: #64748b;
  font-weight: 700;
}
</style>
