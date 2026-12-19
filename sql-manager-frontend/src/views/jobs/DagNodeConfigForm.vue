<template>
  <div class="dag-structured-form" data-testid="dag-structured-form">
    <div class="dsf-header">
      <span class="dsf-title">{{ t('jobs.dag.structuredEditor') }} · <code>{{ node.kind }}</code></span>
      <el-button size="small" text type="primary" data-testid="dag-toggle-json-mode" @click="jsonMode = !jsonMode">
        {{ jsonMode ? t('jobs.dag.switchToForm') : t('jobs.dag.switchToJson') }}
      </el-button>
    </div>

    <datalist v-if="secretRefs.length" :id="secretDatalistId">
      <option v-for="refItem in secretRefs" :key="refItem.uri" :value="refItem.uri">{{ refItem.label }}</option>
    </datalist>

    <template v-if="!jsonMode && !forceJson && supportsStructured">
      <template v-if="node.kind === 'HTTP_SOURCE'">
        <div class="dsf-grid">
          <label>{{ t('jobs.http.url') }}<input :value="node.config?.url || ''" :disabled="disabled" data-testid="dag-http-url" placeholder="https://api.example.com/v1/events" @input="updateField('url', $event.target.value)"></label>
          <label>{{ t('jobs.file.format') }}
            <select :value="node.config?.format || 'JSON_ARRAY'" :disabled="disabled" data-testid="dag-http-format" @change="updateField('format', $event.target.value)">
              <option v-for="fmt in httpSourceFormats" :key="fmt" :value="fmt">{{ fmt }}</option>
            </select>
          </label>
          <label>{{ t('jobs.http.maxBytes') }}<input type="number" min="1" max="67108864" :value="node.config?.maxBytes ?? 67108864" :disabled="disabled" @input="updateNumericField('maxBytes', $event.target.value)"></label>
          <label>{{ t('jobs.http.maxPages') }}<input type="number" min="1" max="100" :value="node.config?.maxPages ?? 1" :disabled="disabled" @input="updateNumericField('maxPages', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="dag-http-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.dag.authType') }}
            <select :value="node.config?.authType || ''" :disabled="disabled" data-testid="dag-http-auth-type" @change="updateOptionalText('authType', $event.target.value)">
              <option value="">—</option>
              <option value="BEARER">BEARER</option>
              <option value="API_KEY">API_KEY</option>
              <option value="API_KEY_QUERY">API_KEY_QUERY</option>
              <option value="BASIC">BASIC</option>
              <option value="OAUTH2">OAUTH2</option>
            </select>
          </label>
          <label v-if="node.config?.authType === 'API_KEY' || node.config?.authType === 'API_KEY_QUERY'">{{ t('jobs.dag.authHeader') }}<input :value="node.config?.authHeader || 'X-API-Key'" :disabled="disabled" placeholder="X-API-Key" @input="updateOptionalText('authHeader', $event.target.value)"></label>
          <label v-if="node.config?.authType === 'OAUTH2'">OAuth2 Token URL<input :value="node.config?.oauthTokenUrl || ''" :disabled="disabled" data-testid="dag-http-oauth-token-url" placeholder="https://auth.example.com/oauth/token" @input="updateOptionalText('oauthTokenUrl', $event.target.value)"></label>
          <label>HTTP Method
            <select :value="node.config?.method || 'GET'" :disabled="disabled" data-testid="dag-http-method" @change="updateOptionalText('method', $event.target.value)">
              <option value="GET">GET</option>
              <option value="POST">POST</option>
            </select>
          </label>
          <label v-if="node.config?.method === 'POST'">Request Body<input :value="node.config?.requestBody || ''" :disabled="disabled" data-testid="dag-http-request-body" placeholder="{}" @input="updateOptionalText('requestBody', $event.target.value)"></label>
          <label>Pagination
            <select :value="node.config?.paginationMode || 'NONE'" :disabled="disabled" data-testid="dag-http-pagination-mode" @change="updateOptionalText('paginationMode', $event.target.value)">
              <option value="NONE">NONE</option>
              <option value="PAGE_NUMBER">PAGE_NUMBER</option>
              <option value="OFFSET">OFFSET</option>
              <option value="CURSOR">CURSOR</option>
            </select>
          </label>
          <label v-if="node.config?.paginationMode === 'PAGE_NUMBER' || node.config?.paginationMode === 'OFFSET'">Page/Offset Param<input :value="node.config?.pageParam || ''" :disabled="disabled" placeholder="page" @input="updateOptionalText('pageParam', $event.target.value)"></label>
          <label v-if="node.config?.paginationMode === 'PAGE_NUMBER' || node.config?.paginationMode === 'OFFSET'">Size Param<input :value="node.config?.sizeParam || ''" :disabled="disabled" placeholder="pageSize" @input="updateOptionalText('sizeParam', $event.target.value)"></label>
          <label v-if="node.config?.paginationMode === 'CURSOR'">Cursor Param<input :value="node.config?.cursorParam || ''" :disabled="disabled" placeholder="cursor" @input="updateOptionalText('cursorParam', $event.target.value)"></label>
          <label v-if="node.config?.paginationMode === 'CURSOR'">Next Cursor Path<input :value="node.config?.nextCursorPath || ''" :disabled="disabled" placeholder="meta.nextCursor" @input="updateOptionalText('nextCursorPath', $event.target.value)"></label>
          <label>Records JSON Path<input :value="node.config?.recordsPath || ''" :disabled="disabled" data-testid="dag-http-records-path" placeholder="data.items" @input="updateOptionalText('recordsPath', $event.target.value)"></label>
        </div>
        <div class="dsf-subblock">
          <div class="dsf-subtitle">{{ t('jobs.file.fields') }}</div>
          <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-row dsf-row-3">
            <input :value="item.name || ''" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
            <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateTypedField('fields', idx, $event.target.value)">
              <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
            </select>
            <el-button size="small" :disabled="disabled || listOf('fields').length <= 1" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
          </div>
          <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', type: 'STRING', nullable: true, maxLength: 255 })">{{ t('jobs.chain.addRule') }}</el-button>
        </div>
      </template>

      <template v-else-if="node.kind === 'FILE_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.file.format') }}
            <select :value="node.config?.format || 'XLSX'" :disabled="disabled" data-testid="dag-file-sink-format" @change="updateField('format', $event.target.value)">
              <option v-for="fmt in httpSourceFormats" :key="fmt" :value="fmt">{{ fmt }}</option>
            </select>
          </label>
          <label>{{ t('jobs.budget.maxRows') }}<input type="number" min="1" max="100000" :value="node.config?.maxRows ?? 100000" :disabled="disabled" @input="updateNumericField('maxRows', $event.target.value)"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="600" :value="node.config?.timeoutSeconds ?? 60" :disabled="disabled" @input="updateNumericField('timeoutSeconds', $event.target.value)"></label>
          <label>{{ t('jobs.budget.maxValueBytes') }}<input type="number" min="1024" max="1048576" :value="node.config?.maxValueBytes ?? 65536" :disabled="disabled" @input="updateNumericField('maxValueBytes', $event.target.value)"></label>
          <label>{{ t('jobs.http.maxBytes') }}<input type="number" min="8388608" max="67108864" :value="node.config?.maxBytes ?? 67108864" :disabled="disabled" @input="updateNumericField('maxBytes', $event.target.value)"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'MAP'">
        <div v-for="(item, idx) in listOf('mappings')" :key="idx" class="dsf-row">
          <input :value="item.source || ''" :placeholder="t('jobs.dag.from')" :disabled="disabled" @input="updateListItem('mappings', idx, 'source', $event.target.value)">
          <span class="dsf-arrow">→</span>
          <input :value="item.target || ''" :placeholder="t('jobs.dag.to')" :disabled="disabled" @input="updateListItem('mappings', idx, 'target', $event.target.value)">
          <el-button size="small" :disabled="disabled" @click="removeListItem('mappings', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('mappings', { source: '', target: '' })">{{ t('jobs.addMapping') }}</el-button>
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
          <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateTypedField('fields', idx, $event.target.value)">
            <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
          </select>
          <el-button size="small" :disabled="disabled" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', type: 'STRING', nullable: true, maxLength: 255 })">{{ t('jobs.chain.addRule') }}</el-button>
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
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="kafka-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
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
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="rabbit-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="300" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'ROCKETMQ_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.namesrvAddr') }}<input :value="node.config?.namesrvAddr || ''" :disabled="disabled" data-testid="rocket-namesrv" @input="updateField('namesrvAddr', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.producerGroup') }}<input :value="node.config?.producerGroup || ''" :disabled="disabled" data-testid="rocket-group" @input="updateField('producerGroup', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.topic') }}<input :value="node.config?.topic || ''" :disabled="disabled" data-testid="rocket-topic" @input="updateField('topic', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.tag') }}<input :value="node.config?.tag || ''" :disabled="disabled" @input="updateField('tag', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="rocket-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="300" :value="node.config?.timeoutSeconds ?? 30" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'HTTP_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.url') }}<input :value="node.config?.url || ''" :disabled="disabled" data-testid="http-sink-url" @input="updateField('url', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.method') }}<select :value="node.config?.method || 'POST'" :disabled="disabled" @change="updateField('method', $event.target.value)"><option value="POST">POST</option><option value="PUT">PUT</option><option value="PATCH">PATCH</option></select></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="http-sink-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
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
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="es-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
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
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="redis-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.budget.timeoutSeconds') }}<input type="number" min="1" max="600" :value="node.config?.timeoutSeconds ?? 15" :disabled="disabled" @input="updateField('timeoutSeconds', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'OBJECT_STORAGE_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.storageUri') }}<input :value="node.config?.uri || ''" :disabled="disabled" placeholder="https://storage.example.com/exports/batch-{batch}.ndjson" @input="updateField('uri', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="obj-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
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
import { computed, getCurrentInstance, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { cloneJson, fieldTypeDefaults, fieldTypes, httpSourceFormats, maskStrategies } from './flowDefinition'

const props = defineProps({
  node: { type: Object, required: true },
  disabled: Boolean,
  forceJson: Boolean,
  secrets: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:config'])
const { t } = useI18n()
const secretDatalistId = `dsf-secrets-${getCurrentInstance()?.uid ?? '0'}`

const jsonMode = ref(false)
const structuredKinds = [
  'HTTP_SOURCE', 'FILE_SINK', 'MAP', 'FILTER', 'TYPE_CAST', 'STRING', 'TEXT',
  'NULL_POLICY', 'SORT', 'DEDUP', 'ROUTE', 'KAFKA_SINK', 'RABBITMQ_SINK',
  'ROCKETMQ_SINK', 'HTTP_SINK', 'ELASTICSEARCH_SINK', 'REDIS_SINK',
  'OBJECT_STORAGE_SINK', 'MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'
]
const filterOps = ['EQ', 'NE', 'GT', 'GE', 'LT', 'LE', 'IS_NULL', 'IS_NOT_NULL']
const stringActions = ['TRIM', 'UPPER', 'LOWER']
const textActions = ['TRIM', 'UPPER', 'LOWER', 'REPLACE', 'SUBSTRING']

const supportsStructured = computed(() => structuredKinds.includes(props.node?.kind))
const predicateConfig = computed(() => props.node?.config?.predicate || { field: '', op: 'EQ', value: '' })
const secretRefs = computed(() => (props.secrets || [])
  .filter(item => item && (item.id || item.secretId))
  .map(item => {
    const id = item.id || item.secretId
    const ver = item.activeVersionNo || item.latestVersionNo || item.versionNo || 1
    const uri = `secret://${id}@${ver}`
    return { uri, label: item.name ? `${item.name} (${uri})` : uri }
  }))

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

function updateTypedField(listKey, index, nextType) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg[listKey]) || !cfg[listKey][index]) return
    const current = cfg[listKey][index]
    const defaults = fieldTypeDefaults[nextType] || {}
    cfg[listKey][index] = {
      name: current.name || '',
      type: nextType,
      nullable: current.nullable ?? true,
      ...cloneJson(defaults)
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

function updateNumericField(key, rawValue) {
  const trimmed = String(rawValue ?? '').trim()
  if (!trimmed) return
  const parsed = Number(trimmed)
  if (Number.isFinite(parsed)) updateField(key, parsed)
}

function updateOptionalText(key, value) {
  patchConfig(cfg => {
    const trimmed = String(value || '').trim()
    if (!trimmed) delete cfg[key]
    else cfg[key] = trimmed
  })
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
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--workbench-border, var(--el-border-color-lighter, #ebeef5));
  border-radius: 8px;
  background: var(--workbench-panel-muted, #f8fafc);
  color: var(--workbench-text, #1e293b);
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
  color: var(--workbench-text-regular, #334155);
}
.dsf-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 190px), 1fr));
  gap: 10px 12px;
}
.dsf-grid label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--workbench-text-regular, #334155);
  min-width: 0;
}
.dsf-subblock {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--workbench-border, #e2e8f0);
}
.dsf-subtitle {
  font-size: 12px;
  font-weight: 600;
  color: var(--workbench-text-muted, #64748b);
}
.dsf-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.dsf-row-3 {
  display: grid;
  grid-template-columns: minmax(90px, 1.1fr) minmax(88px, 0.9fr) minmax(90px, 1fr) auto;
  align-items: center;
  gap: 6px;
}
.dsf-row-4 {
  display: grid;
  grid-template-columns: auto minmax(80px, 0.9fr) minmax(80px, 1fr) minmax(78px, 0.75fr) minmax(80px, 1fr) auto;
  align-items: center;
  gap: 6px;
}
.dsf-inline-label {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--workbench-text-regular, #334155);
}
.dsf-port-tag {
  padding: 2px 6px;
  border-radius: 4px;
  font-size: 11px;
  font-weight: 600;
  background: var(--workbench-accent-soft, #eef2ff);
  color: var(--workbench-accent, #4338ca);
  border: 1px solid var(--workbench-border, #cbd5e1);
  white-space: nowrap;
}
.dsf-grid input,
.dsf-grid select,
.dsf-row input,
.dsf-row select {
  box-sizing: border-box;
  width: 100%;
  min-width: 80px;
  padding: 6px 8px;
  border: 1px solid var(--workbench-control-border, #cbd5e1);
  border-radius: 6px;
  font-size: 13px;
  color: var(--workbench-text, #0f172a);
  background: var(--workbench-panel, #ffffff);
}
.dsf-row input,
.dsf-row select {
  flex: 1;
}
.dsf-arrow {
  color: var(--workbench-text-muted, #64748b);
  font-weight: 700;
}
@media (max-width: 720px) {
  .dsf-row-3,
  .dsf-row-4 {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
