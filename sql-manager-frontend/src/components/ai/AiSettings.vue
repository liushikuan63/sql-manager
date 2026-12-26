<template>
  <div class="ai-stack" :aria-busy="busy">
    <h3>{{ t(policy ? 'dfAi.POLICY' : 'dfAi.MODEL') }}</h3>
    <p class="ai-help">{{ t(policy ? 'dfAi.policyHint' : 'dfAi.personalHint') }}</p>
    <p v-if="!policy && blocked" role="status">{{ t(blocked) }}</p>
    <fieldset :disabled="busy || !!pending || (!policy && !canConfigure)">
      <template v-if="policy">
        <label class="ai-check"><input v-model="form.enabled" type="checkbox" data-testid="ai-enabled" />{{ t('dfAi.enableSystem') }}</label>
        <label class="ai-check"><input v-model="form.localOnly" type="checkbox" data-testid="ai-local-only" />{{ t('dfAi.localOnly') }}</label>
        <label class="ai-check"><input v-model="form.allowContext" type="checkbox" data-testid="ai-policy-context" />{{ t('dfAi.allowContext') }}</label>
        <fieldset>
          <legend>{{ t('dfAi.allowProviders') }}</legend>
          <div v-for="p in data.providers" :key="p.id" class="ai-group">
            <label class="ai-check">
              <input v-model="form.providerIds" type="checkbox" :value="p.id" :disabled="form.localOnly && !p.local" />
              {{ p.label }} · {{ t(p.local ? 'dfAi.local' : 'dfAi.external') }}
            </label>
            <small>{{ p.kind }} · {{ p.models.join(', ') }} · {{ t(p.structured ? 'dfAi.structured' : 'dfAi.textOnly') }}</small>
          </div>
          <p v-if="!data.providers.length">{{ t('dfAi.noProviders') }}</p>
          <p v-else-if="form.enabled && !form.providerIds.length" role="status">{{ t('dfAi.selectProvider') }}</p>
        </fieldset>
      </template>
      <template v-else>
        <label>{{ t('dfAi.provider') }}
          <select v-model="form.providerId" data-testid="ai-provider" :title="provider?.label">
            <option value="" disabled>{{ t('dfAi.selectProvider') }}</option>
            <option v-for="p in data.providers" :key="p.id" :value="p.id">{{ p.label }} · {{ t(p.local ? 'dfAi.local' : 'dfAi.external') }}</option>
          </select>
        </label>
        <div class="ai-field">
          <label>{{ t('dfAi.model') }}
            <select v-model="form.model" data-testid="ai-model" :disabled="!provider" :title="form.model"
              :aria-describedby="provider ? 'ai-model-hint' : undefined">
              <option value="" disabled>{{ t('dfAi.chooseModel') }}</option>
              <option v-for="model in provider?.models" :key="model" :value="model">{{ model }}</option>
            </select>
          </label>
          <small v-if="provider" id="ai-model-hint">{{ provider.kind }} · {{ t(provider.structured ? 'dfAi.structured' : 'dfAi.textOnly') }}</small>
        </div>
        <div v-if="provider?.requiresKey" class="ai-field">
          <label>{{ t('dfAi.credential') }}
            <input v-model="key" type="password" autocomplete="new-password" spellcheck="false" autocapitalize="none"
              data-testid="ai-key" aria-describedby="ai-key-hint" :required="!retained" />
          </label>
          <small id="ai-key-hint">{{ t(retained ? 'dfAi.retained' : 'dfAi.newKey') }}</small>
        </div>
        <small v-else-if="provider">{{ t('dfAi.keyless') }}</small>
        <label class="ai-check"><input v-model="form.enabled" type="checkbox" data-testid="ai-enabled" />{{ t('dfAi.enableMine') }}</label>
      </template>
      <fieldset class="ai-limits">
        <legend>{{ t('dfAi.limits') }}</legend>
        <div v-for="(max, field) in limits" :key="field" class="ai-field">
          <label :for="`ai-${field}`">{{ t(`dfAi.${field}`) }}</label>
          <input :id="`ai-${field}`" v-model.number="form[field]" type="number" inputmode="numeric" min="1" :max="max" required :data-testid="`ai-${field}`"
            :aria-invalid="!valid(field)" :aria-describedby="`ai-bound-${field}`" />
          <small :id="`ai-bound-${field}`">1 – {{ max }}</small>
        </div>
      </fieldset>
    </fieldset>
    <div v-if="!pending" class="ai-actions ai-settings-actions">
      <button class="ai-primary" type="button" data-testid="ai-save" :disabled="busy || !canSave" @click="save">{{ t('dfAi.save') }}</button>
      <template v-if="!policy">
        <button type="button" data-testid="ai-test" :disabled="busy || !canTest" @click="confirm('test')">{{ t('dfAi.test') }}</button>
        <button v-if="canRevoke" class="ai-revoke" type="button" data-testid="ai-revoke" :disabled="busy" @click="confirm('revoke')">{{ t('dfAi.revoke') }}</button>
      </template>
      <button type="button" :disabled="busy" @click="emit('refresh')">{{ t('dfAi.reload') }}</button>
    </div>
    <div v-else class="ai-group">
      <p id="ai-confirm-text">{{ t(pending === 'test' ? 'dfAi.probeNotice' : 'dfAi.revokeNotice', { model: record.model || '—', provider: record.providerId || '—' }) }}</p>
      <div class="ai-actions">
        <button ref="back" type="button" :disabled="busy" @click="cancelConfirm">{{ t('dfAi.cancel') }}</button>
        <button type="button" :class="{ 'ai-revoke': pending === 'revoke' }" :disabled="busy" aria-describedby="ai-confirm-text" data-testid="ai-confirm" @click="execute">
          {{ t(pending === 'test' ? 'dfAi.confirmTest' : 'dfAi.confirmRevoke') }}
        </button>
      </div>
    </div>
    <small>{{ t('dfAi.noRecall') }}</small>
    <p v-if="busy" role="status">{{ t('dfAi.working') }}</p>
    <p v-if="error" role="alert">{{ t(error) }}</p>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { saveAiModel, revokeAiModel, testAiModel, saveAiPolicy } from '@/api/ai'
import { blockedReason, maxLimits, savedProvider, useAiAction, versioned, validLimits, isText } from './aiState'

const props = defineProps({ data: { type: Object, required: true }, session: { type: Object, required: true }, policy: Boolean })
const emit = defineEmits(['refresh'])
const { t } = useI18n()
const { busy, error, run } = useAiAction(props.session)
const { data, policy } = props
const record = policy ? data : data.profile
const limits = policy ? maxLimits : Object.fromEntries(Object.keys(maxLimits).map(k => [k, data.limits[k]]))
// A revoked endpoint or lost server key may leave only a version to revoke.
const canRevoke = !policy && record.version > 0
const canConfigure = data.enabled === true && data.available === true && data.providers.length > 0
const blocked = policy ? '' : blockedReason(data)
const key = ref('')
const pending = ref('')
const back = ref(null)
const form = reactive({
  version: record.version, enabled: record.enabled === true,
  ...(policy ? {
    localOnly: record.localOnly === true, allowContext: record.allowContext === true,
    providerIds: data.providers.filter(p => record.providerIds.includes(p.id) && (!record.localOnly || p.local)).map(p => p.id)
  } : {
    providerId: savedProvider(data)?.id ?? '', model: savedProvider(data) ? record.model : ''
  })
})
for (const k of Object.keys(limits)) form[k] = record[k] > 0 ? Math.min(record[k], limits[k]) : limits[k]
const provider = computed(() => data.providers.find(p => p.id === form.providerId))
const retained = computed(() => record.keyConfigured === true && record.providerId === form.providerId)
watch(() => form.providerId, () => {
  key.value = ''
  form.model = ''
}, { flush: 'sync' })
watch(() => form.localOnly, value => {
  if (value) form.providerIds = form.providerIds.filter(id => data.providers.find(p => p.id === id)?.local)
}, { flush: 'sync' })
onBeforeUnmount(() => { key.value = '' })
const valid = field => Number.isInteger(form[field]) && form[field] > 0 && form[field] <= limits[field]
const canSave = computed(() => {
  if (!validLimits(form, limits)) return false
  if (policy) return (!form.enabled || form.providerIds.length > 0) && form.providerIds.every(id =>
    data.providers.some(p => p.id === id && (!form.localOnly || p.local)))
  return canConfigure && provider.value?.models.includes(form.model)
    && (!provider.value.requiresKey || retained.value || !!key.value.trim())
})
const canTest = computed(() => !policy && !blocked && !key.value && Object.keys(form).every(k => form[k] === record[k]))
function save() {
  if (!canSave.value || pending.value || busy.value) return
  const payload = { ...form }
  if (policy) payload.providerIds = [...form.providerIds]
  else if (provider.value.requiresKey && key.value.trim()) payload.apiKey = key.value.trim()
  key.value = ''
  run(signal => (policy ? saveAiPolicy : saveAiModel)(payload, signal), result => {
    if (!versioned(result) || result.version <= record.version) throw new Error()
    emit('refresh', 'dfAi.saved')
  })
}
function confirm(action) {
  if (policy || busy.value || pending.value || (action === 'test' ? !canTest.value : !canRevoke)) return
  pending.value = action
  nextTick(() => back.value?.focus())
}
function cancelConfirm() {
  const action = pending.value
  pending.value = ''
  nextTick(() => document.querySelector(`.df-ai [data-testid="ai-${action}"]`)?.focus())
}
async function execute() {
  if (busy.value || policy || !pending.value) return
  const test = pending.value === 'test'
  if (test ? !canTest.value : !canRevoke) return
  key.value = ''
  await run(signal => (test ? testAiModel : revokeAiModel)(record.version, signal), result => {
    if (test ? result?.ok !== true || result.model !== record.model || !isText(result.requestId)
      : !versioned(result) || result.version <= record.version) throw new Error()
    emit('refresh', test ? 'dfAi.connected' : 'dfAi.revoked')
  })
  if (error.value && props.session.valid()) cancelConfirm()
}
</script>
