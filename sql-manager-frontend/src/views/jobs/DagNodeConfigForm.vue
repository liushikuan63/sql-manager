<template>
  <div class="dag-structured-form" data-testid="dag-structured-form">
    <div class="dsf-header">
      <span class="dsf-title">
        {{ showingJson ? 'JSON' : t('jobs.dag.structuredEditor') }}
        <code>{{ node.kind }}</code>
      </span>
      <el-button v-if="supportsStructured" size="small" text type="primary" :disabled="forceJson" data-testid="dag-toggle-json-mode" @click="jsonMode = !jsonMode">
        {{ showingJson ? t('jobs.dag.switchToForm') : t('jobs.dag.switchToJson') }}
      </el-button>
    </div>

    <datalist v-if="secretRefs.length" :id="secretDatalistId">
      <option v-for="refItem in secretRefs" :key="refItem.uri" :value="refItem.uri">{{ refItem.label }}</option>
    </datalist>

    <template v-if="!showingJson">
      <datalist v-if="inputNames.length" :id="inputListId">
        <option v-for="name in inputNames" :key="name" :value="name" />
      </datalist>
      <template v-if="node.kind === 'HTTP_SOURCE'">
        <div class="dsf-grid">
          <label>{{ t('jobs.http.url') }}<input :value="node.config?.url || ''" :disabled="disabled" data-testid="dag-http-url" placeholder="https://api.example.com/v1/events" @input="updateField('url', $event.target.value)"></label>
          <label>{{ t('jobs.file.format') }}
            <select :value="node.config?.format || 'JSON_ARRAY'" :disabled="disabled || httpJsonRequired" data-testid="dag-http-format" @change="updateField('format', $event.target.value)">
              <option v-for="fmt in httpSourceFormats" :key="fmt" :value="fmt">{{ fmt }}</option>
            </select>
          </label>
          <label>{{ t('jobs.http.maxBytes') }}<input type="number" min="1" max="67108864" required data-testid="dag-http-max-bytes" :value="node.config?.maxBytes ?? ''" :disabled="disabled" @input="updateOptionalNumber('maxBytes', $event.target.value)"></label>
          <label>{{ t('jobs.http.maxPages') }}<input type="number" min="1" max="100" data-testid="dag-http-max-pages" :value="node.config?.maxPages ?? 1" :disabled="disabled" @input="updateOptionalNumber('maxPages', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="dag-http-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.dag.authType') }}
            <select :value="httpAuth" :disabled="disabled" data-testid="dag-http-auth-type" @change="changeHttpAuth($event.target.value)">
              <option value="">—</option>
              <option value="BEARER">BEARER</option>
              <option value="API_KEY">API_KEY</option>
              <option value="BASIC">BASIC</option>
              <option value="OAUTH2" :disabled="httpJsonDisabled">OAUTH2</option>
            </select>
          </label>
          <label v-if="httpAuth === 'API_KEY'">{{ t('jobs.dag.authHeader') }}
            <input :value="node.config?.authHeader || ''" :disabled="disabled" data-testid="dag-http-auth-header" placeholder="X-API-Key" @input="updateOptionalText('authHeader', $event.target.value)">
          </label>
          <label v-if="httpAuth === 'OAUTH2'">{{ t('jobs.dag.httpOAuthTokenUrl') }}
            <input :value="node.config?.oauthTokenUrl || ''" :disabled="disabled" data-testid="dag-http-oauth-token-url" placeholder="https://auth.example.com/oauth/token" @input="updateOptionalText('oauthTokenUrl', $event.target.value)">
          </label>
          <label>{{ t('jobs.dag.httpMethod') }}
            <select :value="httpMethod" :disabled="disabled || httpJsonDisabled" data-testid="dag-http-method" @change="changeHttpMethod($event.target.value)">
              <option value="GET">GET</option>
              <option value="POST">POST</option>
            </select>
          </label>
          <label v-if="httpMethod === 'POST'">{{ t('jobs.dag.httpRequestBody') }}
            <textarea :value="node.config?.requestBody || ''" :disabled="disabled" rows="3" maxlength="4096" spellcheck="false" data-testid="dag-http-request-body" placeholder="{}" @input="updateHttpBody($event.target.value)" />
          </label>
          <label>{{ t('jobs.dag.httpPagination') }}
            <select :value="httpPagination" :disabled="disabled || httpJsonDisabled" data-testid="dag-http-pagination-mode" @change="changeHttpPagination($event.target.value)">
              <option value="NONE">NONE</option>
              <option value="PAGE_NUMBER">PAGE_NUMBER</option>
              <option value="OFFSET">OFFSET</option>
              <option value="CURSOR">CURSOR</option>
            </select>
          </label>
          <template v-if="httpPagination === 'PAGE_NUMBER' || httpPagination === 'OFFSET'">
            <label>{{ t('jobs.dag.httpPageParam') }}
              <input :value="node.config?.pageParam || ''" :disabled="disabled" :placeholder="httpOffset ? 'offset' : 'page'" data-testid="dag-http-page-param" @input="updateOptionalText('pageParam', $event.target.value)">
            </label>
            <label>{{ t(httpOffset ? 'jobs.dag.httpStartOffset' : 'jobs.dag.httpStartPage') }}
              <input type="number" min="0" max="100000" :value="node.config?.startPage ?? ''" :placeholder="httpOffset ? '0' : '1'" :disabled="disabled" data-testid="dag-http-start-page" @input="updateOptionalNumber('startPage', $event.target.value)">
            </label>
            <label>{{ t('jobs.dag.httpPageSize') }}
              <input type="number" min="1" max="10000" :value="node.config?.pageSize ?? ''" :disabled="disabled" data-testid="dag-http-page-size" @input="updateOptionalNumber('pageSize', $event.target.value)">
            </label>
            <label>{{ t('jobs.dag.httpSizeParam') }}
              <input :value="node.config?.sizeParam || ''" :disabled="disabled || !node.config?.pageSize" :placeholder="httpOffset ? 'limit' : 'size'" data-testid="dag-http-size-param" @input="updateOptionalText('sizeParam', $event.target.value)">
            </label>
          </template>
          <template v-if="httpPagination === 'CURSOR'">
            <label>{{ t('jobs.dag.httpCursorParam') }}
              <input :value="node.config?.cursorParam || ''" :disabled="disabled" placeholder="cursor" data-testid="dag-http-cursor-param" @input="updateOptionalText('cursorParam', $event.target.value)">
            </label>
            <label>{{ t('jobs.dag.httpNextCursorPath') }}
              <input :value="node.config?.nextCursorPath || ''" :disabled="disabled" placeholder="meta.nextCursor" data-testid="dag-http-next-cursor-path" @input="updateOptionalText('nextCursorPath', $event.target.value)">
            </label>
          </template>
          <label>{{ t('jobs.dag.httpRecordsPath') }}
            <input :value="node.config?.recordsPath || ''" :disabled="disabled || httpJsonDisabled" data-testid="dag-http-records-path" placeholder="data.items" @input="updateOptionalText('recordsPath', $event.target.value)">
          </label>
        </div>
        <div class="dsf-subblock">
          <div class="dsf-subtitle">{{ t('jobs.file.fields') }}</div>
          <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-rule">
            <label>{{ t('jobs.chain.field') }}
              <input :value="item.name || ''" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
            </label>
            <label>{{ t('jobs.file.schema.type') }}
              <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateTypedField('fields', idx, $event.target.value)">
                <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
              </select>
            </label>
            <el-button size="small" :disabled="disabled || listOf('fields').length <= 1" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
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
        <datalist v-if="fieldInfo.targets?.length" :id="targetListId">
          <option v-for="name in fieldInfo.targets" :key="name" :value="name" />
        </datalist>
        <fieldset v-if="inputNames.length" class="dsf-pick" :disabled="disabled">
          <legend>{{ t('jobs.chain.inputFields') }} · <code>in</code></legend>
          <div class="dsf-choices">
            <label v-for="(name, index) in inputNames" :key="name">
              <input v-model="picked" type="checkbox" :value="name" :disabled="disabled || !available.has(name)"
                :data-testid="`dag-map-check-${index}`">
              <span>{{ name }}</span>
            </label>
          </div>
          <p class="dsf-hint">{{ t('dfDagNodes.pickHint') }}</p>
          <div class="dsf-row">
            <el-button size="small" type="primary" data-testid="dag-map-apply" :disabled="disabled || !selected.length || selected.length > remaining" @click="appendMappings(selected)">
              {{ t('dfDagNodes.apply', { count: selected.length }) }}
            </el-button>
            <el-button size="small" data-testid="dag-map-all" :disabled="disabled || !available.size || available.size > remaining" @click="appendMappings([...available])">
              {{ t('dfDagNodes.mapAll') }}
            </el-button>
          </div>
          <p v-if="available.size > remaining" role="status" class="dsf-hint">{{ t('dfDagNodes.limit', { count: remaining }) }}</p>
        </fieldset>
        <p v-else class="dsf-hint">{{ t('dfDagNodes.manual') }}</p>
        <div v-for="(item, idx) in mappings" :key="idx" class="dsf-subblock dsf-mapping">
          <div class="dsf-grid dsf-compact">
            <label>{{ t('jobs.chain.sourceField') }} {{ idx + 1 }}
              <input :value="item.source || ''" :list="inputListId" :disabled="disabled" autocomplete="off"
                :data-testid="`dag-map-source-${idx}`" @input="updateListItem('mappings', idx, 'source', $event.target.value)">
            </label>
            <label>{{ t('jobs.chain.targetField') }} {{ idx + 1 }}
              <input :value="item.target || ''" :list="targetListId" :disabled="disabled" autocomplete="off"
                :data-testid="`dag-map-target-${idx}`" @input="updateListItem('mappings', idx, 'target', $event.target.value)">
            </label>
          </div>
          <div class="dsf-row">
            <el-button size="small" :disabled="disabled || idx === 0" :aria-label="`${t('dfDagNodes.up')} ${idx + 1}`" :data-testid="`dag-map-up-${idx}`" @click="moveMapping(idx, -1)">{{ t('dfDagNodes.up') }}</el-button>
            <el-button size="small" :disabled="disabled || idx === mappings.length - 1" :aria-label="`${t('dfDagNodes.down')} ${idx + 1}`" :data-testid="`dag-map-down-${idx}`" @click="moveMapping(idx, 1)">{{ t('dfDagNodes.down') }}</el-button>
            <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('mappings', idx)">{{ t('common.delete') }}</el-button>
          </div>
        </div>
        <el-button size="small" data-testid="dag-map-add" :disabled="disabled || mappings.length >= 256" @click="addListItem('mappings', { source: '', target: '' })">{{ t('jobs.addMapping') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'TYPE_CAST'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.chain.castField') }}
            <input :list="inputListId" :aria-label="t('jobs.chain.castField')" :value="item.name || ''" :placeholder="t('jobs.chain.field')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.castType') }}
            <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateTypedField('fields', idx, $event.target.value)">
              <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
            </select>
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', type: 'STRING', nullable: true, maxLength: 255 })">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'STRING' || node.kind === 'TEXT'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.chain.stringField') }}
            <input :list="inputListId" :aria-label="t('jobs.chain.stringField')" :value="item.name || ''" :placeholder="t('jobs.chain.stringField')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.stringAction') }}
            <select :value="item.action || 'TRIM'" :disabled="disabled" @change="updateListItem('fields', idx, 'action', $event.target.value)">
              <option v-for="act in (node.kind === 'TEXT' ? textActions : stringActions)" :key="act" :value="act">{{ act }}</option>
            </select>
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', action: 'TRIM' })">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'NULL_POLICY'">
        <div v-for="(item, idx) in listOf('fields')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.chain.nullField') }}
            <input :list="inputListId" :aria-label="t('jobs.chain.nullField')" :value="item.name || ''" :placeholder="t('jobs.chain.nullField')" :disabled="disabled" @input="updateListItem('fields', idx, 'name', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.nullPolicy') }}
            <select :value="item.action || 'FAIL'" :disabled="disabled" @change="updateNullPolicyAction(idx, $event.target.value)">
              <option value="FAIL">FAIL</option>
              <option value="DEFAULT">DEFAULT</option>
            </select>
          </label>
          <label v-if="item.action === 'DEFAULT'">{{ t('jobs.chain.nullValue') }}
            <input :value="item.value ?? ''" :placeholder="t('jobs.chain.nullValue')" :disabled="disabled" @input="updateListItem('fields', idx, 'value', $event.target.value)">
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('fields', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('fields', { name: '', action: 'FAIL' })">{{ t('jobs.chain.addRule') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'SORT'">
        <div v-for="(item, idx) in listOf('keys')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.chain.sortKeyField') }}
            <input :list="inputListId" :aria-label="t('jobs.chain.sortKeyField')" :value="item.field || ''" :placeholder="t('jobs.chain.sortKeyField')" :disabled="disabled" @input="updateListItem('keys', idx, 'field', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.sortDirection') }}
            <select :value="item.direction || 'ASC'" :disabled="disabled" @change="updateListItem('keys', idx, 'direction', $event.target.value)">
              <option value="ASC">ASC</option>
              <option value="DESC">DESC</option>
            </select>
          </label>
          <label>{{ t('jobs.chain.sortNulls') }}
            <select :value="item.nulls || 'LAST'" :disabled="disabled" @change="updateListItem('keys', idx, 'nulls', $event.target.value)">
              <option value="LAST">NULLS LAST</option>
              <option value="FIRST">NULLS FIRST</option>
            </select>
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('keys', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('keys', { field: '', direction: 'ASC', nulls: 'LAST' })">{{ t('jobs.chain.addSortKey') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'DEDUP'">
        <div v-for="(item, idx) in listOf('keys')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.chain.dedupKeyField') }}
            <input :list="inputListId" :aria-label="t('jobs.chain.dedupKeyField')" :value="typeof item === 'string' ? item : ''" :placeholder="t('jobs.chain.dedupKeyField')" :disabled="disabled" @input="updateStringListItem('keys', idx, $event.target.value)">
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('keys', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('keys', '')">{{ t('jobs.chain.addDedupKey') }}</el-button>
      </template>

      <template v-else-if="['FILTER', 'ASSERT', 'ROUTE'].includes(node.kind)">
        <div v-if="isRoute" class="dsf-grid">
          <label>{{ t('jobs.route.matchMode') }}
            <select :value="node.config?.matchMode || 'FIRST_MATCH'" :disabled="disabled" data-testid="route-match-mode" @change="updateField('matchMode', $event.target.value)">
              <option value="FIRST_MATCH">{{ t('jobs.route.firstMatch') }}</option>
              <option value="ALL_MATCH">{{ t('jobs.route.allMatch') }}</option>
            </select>
          </label>
        </div>
        <p class="dsf-hint">{{ t('dfDagNodes.conditionHint') }}</p>
        <div v-for="(branch, idx) in conditions" :key="branch.port" class="dsf-subblock">
          <div v-if="isRoute" class="dsf-row">
            <code class="dsf-port-tag">{{ branch.port }}</code>
            <input :value="branch.label || ''" :aria-label="`${t('jobs.route.branchLabel')} ${branch.port}`" :placeholder="t('jobs.route.branchLabel')" :disabled="disabled" maxlength="64" @input="updateRouteCase(idx, 'label', $event.target.value)">
            <el-button size="small" :disabled="disabled || conditions.length <= 1" :aria-label="`${t('common.delete')} ${branch.port}`" @click="removeRouteCase(idx)">{{ t('common.delete') }}</el-button>
          </div>
          <template v-for="(leaf, n) in branch.leaves" :key="leaf.key">
            <span v-if="leaf.group" class="dsf-subtitle">{{ leaf.group }}</span>
            <div class="dsf-grid dsf-compact">
              <label><span>{{ t('jobs.chain.predicateField') }} · <code>in</code></span>
                <input :list="inputListId" :value="leaf.rule.field || ''" :disabled="disabled" autocomplete="off"
                  :data-testid="`dag-condition-field-${idx}-${n}`" @input="updateCondition(leaf, 'field', $event.target.value)">
              </label>
              <label>{{ t('jobs.chain.predicateOperator') }}
                <select :value="leaf.rule.op || 'EQ'" :disabled="disabled" :data-testid="`dag-condition-op-${idx}-${n}`" @change="updateCondition(leaf, 'op', $event.target.value)">
                  <option v-for="op in filterOperators" :key="op" :value="op">{{ t(`dfDagNodes.op.${op}`) }}</option>
                </select>
              </label>
              <template v-if="!nullCheck(leaf.rule.op)">
                <label>{{ t('dfDagNodes.literalType') }}
                  <select :value="leaf.type" :disabled="disabled" :data-testid="`dag-condition-type-${idx}-${n}`" @change="changeType(leaf, $event.target.value)">
                    <option v-for="type in ['string', 'number', 'boolean']" :key="type" :value="type">{{ t(`dfDagNodes.${type}`) }}</option>
                  </select>
                </label>
                <label>{{ t('jobs.chain.predicateValue') }}
                  <select v-if="leaf.type === 'boolean'" :value="String(leaf.rule.value)" :disabled="disabled" :data-testid="`dag-condition-value-${idx}-${n}`" @change="updateCondition(leaf, 'value', $event.target.value === 'true')">
                    <option value="true">{{ t('jobs.chain.booleanTrue') }}</option>
                    <option value="false">{{ t('jobs.chain.booleanFalse') }}</option>
                  </select>
                  <input v-else :value="leaf.text" :disabled="disabled" :inputmode="leaf.type === 'number' ? 'decimal' : 'text'"
                    :aria-invalid="leaf.invalid" :aria-describedby="leaf.invalid ? `dsf-number-${uid}-${idx}-${n}` : undefined" :data-testid="`dag-condition-value-${idx}-${n}`"
                    @input="changeLiteral(leaf, $event.target.value)" @blur="finishNumber(leaf)">
                </label>
              </template>
            </div>
            <p v-if="leaf.invalid" :id="`dsf-number-${uid}-${idx}-${n}`" role="alert" class="dsf-hint dsf-invalid">{{ t('dfDagNodes.invalidNumber', { value: String(leaf.rule.value ?? '') }) }}</p>
          </template>
        </div>
        <template v-if="isRoute">
          <el-button size="small" :disabled="disabled || conditions.length >= 8" data-testid="route-add-case" @click="addRouteCase">{{ t('jobs.route.addBranch') }}</el-button>
          <div v-if="node.config?.defaultPort === 'default'" class="dsf-row">
            <code class="dsf-port-tag">default</code><span class="dsf-hint">{{ t('dfDagNodes.defaultPort') }}</span>
          </div>
          <div v-else class="dsf-row">
            <span class="dsf-hint">{{ t('dfDagNodes.noDefault') }}</span>
            <el-button :disabled="disabled" size="small" data-testid="dag-add-default" @click="updateField('defaultPort', 'default')">{{ t('dfDagNodes.addDefault') }}</el-button>
          </div>
        </template>
      </template>

      <template v-else-if="node.kind === 'KAFKA_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.bootstrapServers') }}<input :value="node.config?.bootstrapServers || ''" :disabled="disabled" data-testid="kafka-bootstrap" @input="updateField('bootstrapServers', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.topic') }}<input :value="node.config?.topic || ''" :disabled="disabled" data-testid="kafka-topic" @input="updateField('topic', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.keyField') }}<input :list="inputListId" :value="node.config?.keyField || ''" :disabled="disabled" @input="updateField('keyField', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="kafka-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'RABBITMQ_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.rabbitGateway') }}<input :value="node.config?.host || ''" :disabled="disabled" data-testid="rabbit-host" @input="updateField('host', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.virtualHost') }}<input :value="node.config?.virtualHost || '/'" :disabled="disabled" @input="updateField('virtualHost', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.exchange') }}<input :value="node.config?.exchange || ''" :disabled="disabled" data-testid="rabbit-exchange" @input="updateField('exchange', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.routingKey') }}<input :value="node.config?.routingKey || ''" :disabled="disabled" @input="updateField('routingKey', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="rabbit-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'ROCKETMQ_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.namesrvAddr') }}<input :value="node.config?.namesrvAddr || ''" :disabled="disabled" data-testid="rocket-namesrv" @input="updateField('namesrvAddr', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.topic') }}<input :value="node.config?.topic || ''" :disabled="disabled" data-testid="rocket-topic" @input="updateField('topic', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.tag') }}<input :value="node.config?.tag || ''" :disabled="disabled" @input="updateField('tag', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="rocket-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'HTTP_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.url') }}<input :value="node.config?.url || ''" :disabled="disabled" data-testid="http-sink-url" @input="updateField('url', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.method') }}<select :value="node.config?.method || 'POST'" :disabled="disabled" @change="updateField('method', $event.target.value)"><option value="POST">POST</option><option value="PUT">PUT</option><option value="PATCH">PATCH</option></select></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="http-sink-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.batchMode') }}
            <select data-testid="http-sink-batch-mode" :value="httpSinkMode" :disabled="disabled" @change="updateField('batchMode', $event.target.value)">
              <option v-for="mode in httpSinkModes" :key="mode" :value="mode">{{ mode }}</option>
            </select>
          </label>
          <label>{{ t('jobs.outbound.retryCount') }}<input type="number" min="0" max="5" :value="node.config?.retryCount ?? 2" :disabled="disabled" @input="updateField('retryCount', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'MASK'">
        <div v-for="(item, idx) in listOf('rules')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.p5.fieldName') }}
            <input :list="inputListId" :aria-label="t('jobs.p5.fieldName')" :value="item.field || ''" :disabled="disabled" :placeholder="t('jobs.p5.fieldName')" @input="updateListItem('rules', idx, 'field', $event.target.value)">
          </label>
          <label>{{ t('dfNodeKinds.MASK') }}
            <select :value="item.strategy || 'PHONE'" :disabled="disabled" @change="updateListItem('rules', idx, 'strategy', $event.target.value)">
              <option v-for="s in maskStrategies" :key="s" :value="s">{{ s }}</option>
            </select>
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('rules', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('rules', { field: '', strategy: 'PHONE' })">+ {{ t('jobs.p5.addMaskField') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'EXPRESSION'">
        <div v-for="(item, idx) in listOf('rules')" :key="idx" class="dsf-rule">
          <label>{{ t('jobs.p5.targetField') }}
            <input :value="item.targetField || ''" :disabled="disabled" :placeholder="t('jobs.p5.targetField')" @input="updateListItem('rules', idx, 'targetField', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.castType') }}
            <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateListItem('rules', idx, 'type', $event.target.value)">
              <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
            </select>
          </label>
          <label>{{ t('dfNodeKinds.EXPRESSION') }}
            <input :value="item.expression || ''" :disabled="disabled" :placeholder="t('jobs.p5.expressionPlaceholder')" @input="updateListItem('rules', idx, 'expression', $event.target.value)">
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('rules', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('rules', { targetField: '', type: 'STRING', expression: '' })">+ {{ t('jobs.p5.addExpression') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'JSON_EXTRACT'">
        <div class="dsf-rule">
          <label>{{ t('jobs.p5.sourceField') }}
            <input :list="inputListId" :aria-label="t('jobs.p5.sourceField')" :value="node.config?.sourceField || ''" :disabled="disabled" :placeholder="t('jobs.p5.sourceJsonField')" @input="updateField('sourceField', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.nullAction') }}
            <select :value="node.config?.onError || 'NULL'" :disabled="disabled" @change="updateField('onError', $event.target.value)">
              <option value="NULL">NULL</option>
              <option value="DEFAULT">DEFAULT</option>
              <option value="REJECT">REJECT</option>
            </select>
          </label>
        </div>
        <div v-for="(item, idx) in listOf('extractions')" :key="idx" class="dsf-rule">
          <label>JSON · {{ t('jobs.lifecycle.path') }}
            <input :value="item.path || ''" :disabled="disabled" placeholder="$.user.name" @input="updateListItem('extractions', idx, 'path', $event.target.value)">
          </label>
          <label>{{ t('jobs.p5.targetField') }}
            <input :value="item.targetField || ''" :disabled="disabled" :placeholder="t('jobs.p5.targetField')" @input="updateListItem('extractions', idx, 'targetField', $event.target.value)">
          </label>
          <label>{{ t('jobs.chain.castType') }}
            <select :value="item.type || 'STRING'" :disabled="disabled" @change="updateListItem('extractions', idx, 'type', $event.target.value)">
              <option v-for="ft in fieldTypes" :key="ft" :value="ft">{{ ft }}</option>
            </select>
          </label>
          <el-button size="small" :disabled="disabled" :aria-label="`${t('common.delete')} ${idx + 1}`" @click="removeListItem('extractions', idx)">{{ t('common.delete') }}</el-button>
        </div>
        <el-button size="small" :disabled="disabled" @click="addListItem('extractions', { path: '$.', targetField: '', type: 'STRING' })">+ {{ t('jobs.p5.addExtraction') }}</el-button>
      </template>

      <template v-else-if="node.kind === 'UNNEST'">
        <div class="dsf-grid">
          <label>{{ t('jobs.p5.sourceField') }}<input :list="inputListId" :aria-label="t('jobs.p5.sourceField')" :value="node.config?.sourceField || ''" :disabled="disabled" @input="updateField('sourceField', $event.target.value)"></label>
          <label>{{ t('jobs.p5.targetField') }}<input :value="node.config?.targetField || ''" :disabled="disabled" @input="updateField('targetField', $event.target.value)"></label>
          <label>{{ t('jobs.p5.delimiter') }}<input :value="node.config?.delimiter || ''" :disabled="disabled" placeholder=", (optional)" @input="updateField('delimiter', $event.target.value)"></label>
          <label>{{ t('jobs.p5.maxExpand') }}<input type="number" min="1" max="10000" :value="node.config?.maxExpandPerRow ?? 1000" :disabled="disabled" @input="updateField('maxExpandPerRow', Number($event.target.value))"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'ELASTICSEARCH_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.endpointUrl') }}<input :value="node.config?.endpointUrl || ''" :disabled="disabled" placeholder="https://es.example.com:9200" @input="updateField('endpointUrl', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.indexName') }}<input :value="node.config?.indexName || ''" :disabled="disabled" placeholder="dataforge_idx" @input="updateField('indexName', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.idField') }}<input :list="inputListId" :value="node.config?.idField || ''" :disabled="disabled" placeholder="id" @input="updateField('idField', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="es-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'REDIS_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.host') }}<input :value="node.config?.host || ''" :disabled="disabled" placeholder="redis.example.com" @input="updateField('host', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.port') }}<input type="number" min="1" max="65535" :value="node.config?.port ?? 6379" :disabled="disabled" @input="updateField('port', Number($event.target.value))"></label>
          <label>{{ t('jobs.outbound.keyPrefix') }}<input :value="node.config?.keyPrefix || ''" :disabled="disabled" @input="updateField('keyPrefix', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.keyField') }}<input :list="inputListId" :value="node.config?.keyField || ''" :disabled="disabled" placeholder="id" @input="updateField('keyField', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.ttlSeconds') }}<input type="number" min="0" max="2592000" :value="node.config?.ttlSeconds ?? 0" :disabled="disabled" @input="updateField('ttlSeconds', Number($event.target.value))"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="redis-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
        </div>
      </template>

      <template v-else-if="node.kind === 'OBJECT_STORAGE_SINK'">
        <div class="dsf-grid">
          <label>{{ t('jobs.outbound.storageUri') }}<input :value="node.config?.uri || ''" :disabled="disabled" placeholder="https://storage.example.com/exports/batch-{batch}.ndjson" @input="updateField('uri', $event.target.value)"></label>
          <label>{{ t('jobs.outbound.secretRef') }}<input :value="node.config?.secretRef || ''" :list="secretRefs.length ? secretDatalistId : undefined" :disabled="disabled" data-testid="obj-secret-ref" placeholder="secret://name@1" @input="updateOptionalText('secretRef', $event.target.value)"></label>
        </div>
      </template>

      <div v-if="outboundSinkKinds.includes(node.kind)" class="dsf-grid">
        <label v-if="node.kind !== 'HTTP_SINK' || httpSinkMode !== 'SINGLE_RECORD' || node.config?.batchSize > outboundBudgetLimits.batchSize">{{ t('jobs.budget.batchSize') }}
          <input type="number" min="1" :max="outboundBudgetLimits.batchSize" :disabled="disabled"
                 :data-testid="node.kind === 'HTTP_SINK' ? 'http-sink-batch-size' : 'outbound-batch-size'"
                 :value="node.config?.batchSize ?? (node.kind === 'HTTP_SINK' ? 50 : 100)"
                 @input="updateOptionalNumber('batchSize', $event.target.value)">
        </label>
        <label>{{ t('jobs.budget.timeoutSeconds') }}
          <input type="number" min="1" :max="outboundBudgetLimits.timeoutSeconds" :disabled="disabled"
                 data-testid="outbound-timeout-seconds" :value="node.config?.timeoutSeconds ?? (node.kind === 'HTTP_SINK' ? 30 : 60)"
                 @input="updateOptionalNumber('timeoutSeconds', $event.target.value)">
        </label>
      </div>
    </template>

    <div v-show="showingJson" class="dsf-json-panel">
      <slot name="json-fallback" />
    </div>
  </div>
</template>

<script setup>
import { computed, getCurrentInstance, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { cloneJson, fieldTypeDefaults, fieldTypes, filterOperators, httpSinkModes, httpSourceFormats, maskStrategies, outboundBudgetLimits, outboundSinkKinds, parseFileDagJson } from './flowDefinition'

const props = defineProps({
  node: { type: Object, required: true },
  disabled: Boolean,
  forceJson: Boolean,
  fieldInfo: { type: Object, default: () => ({}) },
  secrets: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:config'])
const { t } = useI18n()
const uid = getCurrentInstance()?.uid ?? '0'
const secretDatalistId = `dsf-secrets-${uid}`
const inputListId = `dsf-in-${uid}`
const targetListId = `dsf-target-${uid}`
const inputNames = computed(() => props.fieldInfo?.inputs?.in || [])
const httpSinkMode = computed(() => props.node.config?.batchMode ?? (props.node.config?.batchSize === 1 ? 'SINGLE_RECORD' : 'JSON_ARRAY'))

const jsonMode = ref(false)
const structuredKinds = [
  'HTTP_SOURCE', 'FILE_SINK', 'MAP', 'FILTER', 'ASSERT', 'TYPE_CAST', 'STRING', 'TEXT',
  'NULL_POLICY', 'SORT', 'DEDUP', 'ROUTE', ...outboundSinkKinds,
  'MASK', 'EXPRESSION', 'JSON_EXTRACT', 'UNNEST'
]
const stringActions = ['TRIM', 'UPPER', 'LOWER']
const textActions = ['TRIM', 'UPPER', 'LOWER', 'REPLACE', 'SUBSTRING']

const supportsStructured = computed(() => structuredKinds.includes(props.node?.kind))
const showingJson = computed(() => jsonMode.value || props.forceJson || !supportsStructured.value)
const picked = ref([])
const mappings = computed(() => listOf('mappings'))
const blankMapping = row => row && !row.source && !row.target
const remaining = computed(() => Math.max(0, 256 - mappings.value.filter(row => !blankMapping(row)).length))
const available = computed(() => {
  const used = new Set(mappings.value.flatMap(row => [row?.source, row?.target]))
  return new Set(inputNames.value.filter(name => !used.has(name)))
})
const selected = computed(() => [...available.value].filter(name => picked.value.includes(name)))
watch(available, () => { picked.value = selected.value })

function appendMappings(names) {
  if (props.disabled || !names.length || names.length > remaining.value) return
  // Empty starter rows are placeholders, never discard a partially typed mapping.
  const rows = mappings.value.filter(row => !blankMapping(row))
  updateField('mappings', rows.concat(names.map(name => ({ source: name, target: name }))))
  picked.value = []
}

function moveMapping(index, delta) {
  patchConfig(cfg => {
    const [row] = cfg.mappings.splice(index, 1)
    cfg.mappings.splice(index + delta, 0, row)
  })
}

const secretRefs = computed(() => (props.secrets || [])
  .filter(item => item && (item.id || item.secretId))
  .map(item => {
    const id = item.id || item.secretId
    const ver = item.activeVersionNo || item.latestVersionNo || item.versionNo || 1
    const uri = `secret://${id}@${ver}`
    return { uri, label: item.name ? `${item.name} (${uri})` : uri }
  }))

const isRoute = computed(() => props.node.kind === 'ROUTE')
const nullCheck = op => op === 'IS_NULL' || op === 'IS_NOT_NULL'
// The editor owns these non-serializable drafts across form unmounts. Standalone
// forms retain the same behavior locally when no model is bound.
const numbers = defineModel('numberDrafts', { type: Map, default: () => new Map() })
watch([() => props.node.id, () => props.node.kind], () => {
  jsonMode.value = false
  picked.value = []
})

// Paths point into the cloned config. Editing a comparison never flattens a
// compound predicate, mutates adjacent cases, or renumbers connected ports.
function leaves(rule, port, path, group = '') {
  if (rule?.op === 'NOT') return leaves(rule.arg, port, [...path, 'arg'], `${group} NOT`)
  if (rule?.op === 'AND' || rule?.op === 'OR') {
    if (!Array.isArray(rule.args)) return []
    return rule.args.flatMap((child, i) => leaves(child, port, [...path, 'args', i], `${group} ${rule.op} ${i + 1}`))
  }
  // Array indexes are only for patching; a case keeps its identity by port.
  const relativePath = isRoute.value ? path.slice(2) : path
  const key = `${props.node.id}:${props.node.kind}:${port}:${relativePath.join('.')}`
  const draft = numbers.value.get(key)
  const current = draft && draft.value === rule?.value && !nullCheck(rule?.op)
  const type = current ? 'number' : typeof rule?.value
  return [{ key, path, relativePath, port, group, rule: rule || {}, type: ['number', 'boolean'].includes(type) ? type : 'string',
    text: current ? draft.text : rule?.value ?? '', invalid: !!current && draft.invalid }]
}
const conditions = computed(() => {
  const branches = isRoute.value ? listOf('cases') : [props.node.config]
  return branches.map((branch, index) => {
    const port = branch?.port || 'in'
    return { port, label: branch?.label, leaves: leaves(branch?.predicate, port, isRoute.value ? ['cases', index, 'predicate'] : ['predicate']) }
  })
})

function updateCondition(leaf, field, value) {
  patchConfig(cfg => {
    const parent = leaf.path.slice(0, -1).reduce((item, key) => item[key], cfg)
    const key = leaf.path.at(-1)
    const rule = { op: 'EQ', field: '', ...parent[key], [field]: value }
    if (nullCheck(rule.op)) delete rule.value
    else if (rule.value === undefined) rule.value = ''
    parent[key] = rule
    if (nullCheck(rule.op) || (field === 'value' && typeof value !== 'number')) clearNumber(leaf)
  })
}

function clearNumber(leaf) {
  if (props.disabled || !numbers.value.has(leaf.key)) return
  const next = new Map(numbers.value)
  next.delete(leaf.key)
  numbers.value = next
}

// Use the same lossless number check as the JSON editor. Keep incomplete
// keystrokes (e.g. '-' and '1.') out of the model and flag unsafe values.
function parseNumber(text) {
  try {
    const value = parseFileDagJson(text)
    if (typeof value === 'number') return value
  } catch { /* incomplete or inexact */ }
}
function changeType(leaf, type) {
  const text = String(leaf.text)
  if (type === 'number') return changeNumber(leaf, text)
  updateCondition(leaf, 'value', type === 'boolean' ? text === 'true' : text)
}
function changeLiteral(leaf, text) {
  if (leaf.type === 'number') changeNumber(leaf, text)
  else updateCondition(leaf, 'value', text)
}
function changeNumber(leaf, text) {
  if (props.disabled) return
  const value = parseNumber(text)
  if (value !== undefined) updateCondition(leaf, 'value', value)
  numbers.value = new Map(numbers.value).set(leaf.key, {
    nodeId: props.node.id, kind: props.node.kind, port: leaf.port, path: leaf.relativePath,
    text, value: value ?? leaf.rule.value, invalid: value === undefined
  })
}
function finishNumber(leaf) {
  if (!leaf.invalid) clearNumber(leaf)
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

const httpMethod = computed(() => String(props.node.config?.method || 'GET').toUpperCase())
const httpPagination = computed(() => String(props.node.config?.paginationMode || 'NONE').toUpperCase())
const httpOffset = computed(() => httpPagination.value === 'OFFSET')
const httpAuth = computed(() => {
  const cfg = props.node.config || {}
  const auth = String(cfg.authType || '').toUpperCase()
  if (auth) return auth === 'NONE' ? '' : auth
  if (cfg.authHeader) return 'API_KEY'
  return cfg.secretRef ? 'BEARER' : ''
})
const httpJsonRequired = computed(() => httpMethod.value === 'POST' || httpPagination.value !== 'NONE'
  || httpAuth.value === 'OAUTH2' || !!props.node.config?.recordsPath)
const httpJsonDisabled = computed(() => props.node.config?.format !== 'JSON_ARRAY' || !!props.node.config?.retry)

function changeHttpAuth(auth) {
  patchConfig(cfg => {
    if (auth) cfg.authType = auth
    else {
      delete cfg.authType
      delete cfg.secretRef
    }
    if (auth !== 'OAUTH2') delete cfg.oauthTokenUrl
    if (auth !== 'API_KEY') delete cfg.authHeader
  })
}

function changeHttpMethod(method) {
  patchConfig(cfg => {
    if (method === 'POST') cfg.method = method
    else {
      delete cfg.method
      delete cfg.requestBody
    }
  })
}

function changeHttpPagination(mode) {
  patchConfig(cfg => {
    if (mode === 'NONE') delete cfg.paginationMode
    else cfg.paginationMode = mode
    for (const key of ['pageParam', 'sizeParam', 'startPage', 'pageSize', 'cursorParam', 'nextCursorPath']) delete cfg[key]
  })
}

function updateOptionalNumber(key, value) {
  patchConfig(cfg => {
    if (value !== '') cfg[key] = Number(value)
    else {
      delete cfg[key]
      if (key === 'pageSize') delete cfg.sizeParam
    }
  })
}

function updateHttpBody(value) {
  patchConfig(cfg => {
    if (value) cfg.requestBody = value
    else delete cfg.requestBody
  })
}

function updateRouteCase(index, field, value) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases) || !cfg.cases[index]) return
    cfg.cases[index][field] = value
  })
}

function addRouteCase() {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases)) cfg.cases = []
    if (cfg.cases.length >= 8) return
    const used = new Set(cfg.cases.map(c => c.port))
    let idx = 0
    while (used.has(`case_${idx}`) && idx < 8) idx++
    cfg.cases.push({ port: `case_${idx}`, label: t('dfDagNodes.branch', { n: idx + 1 }), predicate: { op: 'EQ', field: '', value: '' } })
  })
}

function removeRouteCase(index) {
  patchConfig(cfg => {
    if (!Array.isArray(cfg.cases) || cfg.cases.length <= 1) return
    const [removed] = cfg.cases.splice(index, 1)
    numbers.value = new Map([...numbers.value].filter(([, draft]) => draft.nodeId !== props.node.id || draft.port !== removed.port))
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
  gap: 12px;
  min-width: 0;
  overflow-wrap: anywhere;
  padding: var(--workbench-space-2);
  border: 1px solid var(--workbench-border, var(--el-border-color-lighter, #ebeef5));
  border-radius: 8px;
  background: var(--workbench-panel, #fff);
  color: var(--workbench-text, #1e293b);
}
.dsf-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--workbench-border);
}
.dsf-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: var(--workbench-font-body);
  font-weight: 650;
}
.dsf-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 190px), 1fr));
  align-items: end;
  gap: 12px;
}
.dsf-grid label, .dsf-rule label {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 13px;
  line-height: 1.45;
  color: var(--workbench-text-regular, #334155);
  min-width: 0;
}
.dsf-subblock, .dsf-rule {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
  padding: 12px;
  border-radius: 6px;
  background: var(--workbench-panel-muted, #f1f5f9);
}
.dsf-rule {
  display: flex;
  flex-wrap: wrap;
  align-items: end;
}
.dsf-rule label { flex: 1 1 150px; }
.dsf-subblock .dsf-rule { padding: 0; }
.dsf-mapping {
  display: flex;
  flex-wrap: wrap;
  align-items: end;
  gap: 12px;
}
.dsf-mapping .dsf-grid { flex: 1 1 360px; min-width: 0; }
.dsf-subtitle {
  font-size: 13px;
  font-weight: 600;
  color: var(--workbench-text-regular, #334155);
}
.dsf-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}
.dsf-compact {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 155px), 1fr));
}
.dsf-pick {
  min-inline-size: 0;
  margin: 0;
  padding: 8px;
  border: 1px solid var(--workbench-border, #e2e8f0);
  border-radius: 6px;
  font-size: 13px;
}
.dsf-choices {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 155px), 1fr));
  gap: 4px 8px;
  max-height: 180px;
  padding: 4px;
  scroll-padding: 6px;
  overflow: auto;
}
.dsf-choices label { display: flex; align-items: center; gap: 6px; min-width: 0; min-height: 32px; }
.dsf-choices label:focus-within { background: var(--workbench-accent-soft); }
.dsf-choices input { flex: none; accent-color: var(--workbench-accent, #4338ca); }
.dsf-hint {
  margin: 6px 0;
  line-height: 1.5;
  font-size: 12px;
  color: var(--workbench-text-regular, #334155);
}
.dsf-invalid { color: var(--el-color-danger-dark-2, #b91c1c); }
.dag-structured-form :deep(.el-button) {
  max-width: 100%;
  min-height: 34px;
  height: auto;
  margin-inline-start: 0;
  white-space: normal;
  line-height: 1.4;
  overflow-wrap: anywhere;
}
.dag-structured-form > :deep(.el-button), .dsf-subblock > :deep(.el-button) { justify-self: start; align-self: start; }
.dag-structured-form :is(input, select, button):focus-visible,
.dsf-json-panel :deep(textarea:focus-visible) {
  outline: 2px solid var(--workbench-focus, #4338ca);
  outline-offset: 2px;
}
.dsf-title code, .dsf-port-tag {
  box-sizing: border-box;
  max-width: 100%;
  padding: 2px 6px;
  border-radius: 4px;
  font-size: 12px;
  font-weight: 600;
  background: var(--workbench-accent-soft, #eef2ff);
  color: var(--workbench-accent, #4338ca);
  border: 1px solid var(--workbench-border, #cbd5e1);
  white-space: normal;
}
:is(.dsf-grid, .dsf-rule, .dsf-row) :is(input, select) {
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  min-height: 36px;
  padding: 6px 10px;
  border: 1px solid var(--workbench-control-border, #cbd5e1);
  border-radius: 6px;
  font-family: inherit;
  font-size: var(--workbench-font-body);
  color: var(--workbench-text, #0f172a);
  background: var(--workbench-panel, #ffffff);
}
.dsf-row input { flex: 1 1 160px; }
.dag-structured-form :is(input, select):disabled {
  cursor: not-allowed;
  color: var(--workbench-text-muted);
  border-color: var(--workbench-border);
  background: var(--workbench-panel-muted);
}
.dag-structured-form input[aria-invalid="true"], .dsf-json-panel :deep(textarea[aria-invalid="true"]) {
  border-color: var(--el-color-danger);
  background: var(--el-color-danger-light-9);
}
@media (max-width: 600px) {
  .dag-structured-form, .dsf-rule, .dsf-subblock { padding: 10px; }
  .dsf-rule { display: grid; }
  .dsf-compact { grid-template-columns: minmax(0, 1fr); }
  .dsf-rule > :deep(.el-button) { justify-self: end; }
  .dsf-mapping .dsf-row { width: 100%; }
  .dag-structured-form :deep(.el-button) { min-height: 38px; }
}
</style>
