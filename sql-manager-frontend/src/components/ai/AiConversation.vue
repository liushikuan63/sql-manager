<template>
  <div class="ai-stack" :aria-busy="busy">
    <div v-if="invalid" class="ai-stack">
      <p role="alert">{{ t('dfAi.changed') }}</p>
      <button type="button" @click="emit('done')">{{ t('dfAi.close') }}</button>
    </div>
    <div v-else-if="blocked && !answer" class="ai-stack">
      <p role="status">{{ t(blocked) }}</p>
      <div class="ai-actions">
        <button type="button" @click="emit('settings')">{{ t('dfAi.MODEL') }}</button>
        <button type="button" @click="emit('reload')">{{ t('dfAi.reload') }}</button>
      </div>
    </div>
    <template v-else>
      <fieldset v-if="!preview && !answer" :disabled="busy">
        <legend>{{ route.meta?.titleKey ? t(route.meta.titleKey) : session.page }}</legend>
        <label>{{ t('dfAi.task') }}
          <select v-model="task" data-testid="ai-task">
            <option v-for="item in tasks" :key="item" :value="item" :disabled="!supported(item)">{{ t(`dfAi.tasks.${item}`) }}</option>
          </select>
        </label>
        <p v-if="tasks.some(item => !supported(item))" role="status">{{ t('dfAi.errors.AI_UNSUPPORTED') }}</p>
        <div class="ai-field">
          <div class="ai-question-label">
            <label for="ai-question">{{ t('dfAi.question') }}</label>
            <small id="ai-question-length">{{ question.length }} / 2000</small>
          </div>
          <textarea id="ai-question" ref="input" v-model="question" maxlength="2000" rows="4" data-testid="ai-question" spellcheck="false"
            autocomplete="off" aria-describedby="ai-question-help ai-question-length" />
          <small id="ai-question-help">{{ t('dfAi.questionHint') }}</small>
        </div>
        <div v-if="!question.trim()" class="ai-group ai-example">
          <span>{{ suggestion }}</span>
          <button type="button" data-testid="ai-example" @click="example">{{ t('dfAi.example') }}</button>
        </div>
        <div class="ai-field">
          <label v-if="allowContext" class="ai-check">
            <input v-model="includeContext" type="checkbox" data-testid="ai-context" aria-describedby="ai-context-hint" />{{ t('dfAi.includeContext') }}
          </label>
          <small id="ai-context-hint">{{ t(allowContext ? 'dfAi.contextHint' : 'dfAi.noContext') }}</small>
        </div>
        <button type="button" class="ai-primary" data-testid="ai-preview" :disabled="!canPreview" @click="prepare">{{ t('dfAi.preview') }}</button>
      </fieldset>
      <template v-else-if="preview">
        <h3 ref="heading" tabindex="-1">{{ t(preview.restricted ? 'dfAi.protected' : 'dfAi.approval') }}</h3>
        <p>{{ provider.label }} / {{ preview.model }} · {{ t(preview.local ? 'dfAi.local' : 'dfAi.external') }}</p>
        <p class="ai-help">{{ t(preview.restricted ? 'dfAi.protectedHint' : 'dfAi.approvalHint') }}</p>
        <div class="ai-group"><pre dir="auto" data-testid="ai-content">{{ preview.content }}</pre></div>
        <small>{{ t('dfAi.expires', { time: new Date(deadline).toLocaleTimeString(session.locale) }) }}</small>
      </template>
      <template v-else>
        <h3 ref="heading" tabindex="-1">{{ t(protectedReply ? 'dfAi.protected' : 'dfAi.answer') }}</h3>
        <p class="ai-help">{{ t(protectedReply ? 'dfAi.protectedHint' : 'dfAi.untrusted') }}</p>
        <pre class="ai-answer" dir="auto" data-testid="ai-answer">{{ answer.answer }}</pre>
        <small>{{ answer.model }} · {{ t('dfAi.requestId') }}: {{ answer.requestId }}</small>
        <small v-if="!protectedReply">{{ tokenUsage }}</small>
      </template>
      <template v-if="evidence">
        <div class="ai-group">
          <strong>{{ t('dfAi.facts') }}</strong>
          <p v-if="!evidence.facts.length">{{ t('dfAi.noFacts') }}</p>
          <div v-for="(fact, i) in evidence.facts" :key="i">
            <div>{{ fact.label }}: {{ fact.value || t('dfAi.unknown') }}</div>
            <small>{{ t('dfAi.source') }}: {{ fact.source }}</small>
          </div>
        </div>
        <ul v-if="evidence.warnings.length" class="ai-warnings" role="status">
          <li v-for="(warning, i) in evidence.warnings" :key="i">{{ warning }}</li>
        </ul>
      </template>
      <template v-if="preview">
        <small v-if="!preview.restricted">{{ t('dfAi.noRecall') }}</small>
        <div class="ai-actions">
          <button type="button" :disabled="busy" data-testid="ai-edit" @click="edit">{{ t('dfAi.edit') }}</button>
          <button type="button" :disabled="busy" class="ai-primary" data-testid="ai-send" @click="send">
            {{ t(preview.restricted ? 'dfAi.localConfirm' : 'dfAi.send') }}
          </button>
        </div>
      </template>
      <template v-if="answer">
        <template v-if="proposal">
          <h3>{{ t(`dfAi.tasks.${proposal.type}`) }}</h3>
          <div class="ai-group"><pre dir="auto" data-testid="ai-draft">{{ draft }}</pre></div>
          <div v-for="field in ['changes', 'missing']" :key="field">
            <strong>{{ t(`dfAi.${field}`) }}</strong>
            <ul v-if="proposal[field].length">
              <li v-for="(item, i) in proposal[field]" :key="i">{{ item }}</li>
            </ul>
            <p v-else>{{ t('dfAi.noneListed') }}</p>
          </div>
          <label v-if="canApply && !decided" class="ai-check">
            <input v-model="confirmed" :disabled="busy" type="checkbox" data-testid="ai-reviewed" />{{ t('dfAi.reviewed') }}
          </label>
          <p v-if="!canApply">{{ t('dfAi.readOnly') }}</p>
          <div v-if="!decided" class="ai-actions">
            <button v-if="canApply" type="button" :disabled="!confirmed || busy" class="ai-primary" data-testid="ai-accept" @click="decide('ACCEPT')">
              {{ t('dfAi.accept') }}
            </button>
            <button type="button" :disabled="busy" data-testid="ai-reject" @click="decide('REJECT')">{{ t('dfAi.reject') }}</button>
          </div>
          <p v-else-if="decided === 'REJECT'" role="status">{{ t('dfAi.rejected') }}</p>
        </template>
        <small>{{ t('dfAi.sessionHint') }}</small>
        <button type="button" data-testid="ai-reload" :disabled="busy" @click="emit('reload')">{{ t('dfAi.startOver') }}</button>
      </template>
    </template>
    <p v-if="busy" role="status">{{ t('dfAi.working') }}</p>
    <p v-if="error" role="alert">{{ t(error) }}</p>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { assistAi, feedbackAi, previewAi } from '@/api/ai'
import { stringifyEtlJson } from '@/utils/etlJson'
import { sameAiPage } from './aiBridge'
import { blockedReason, isText, listOfText, savedProvider, useAiAction } from './aiState'

const props = defineProps({
  session: { type: Object, required: true }, caps: { type: Object, required: true },
  tasks: { type: Array, required: true }, initial: { type: String, required: true }
})
const emit = defineEmits(['settings', 'reload', 'usage', 'done'])
const { t } = useI18n()
const route = useRoute()
const { session, caps } = props
const { busy, error, run, cancel } = useAiAction(session)
const snapshot = session.snapshot
const provider = savedProvider(caps)
const blocked = computed(() => blockedReason(props.caps))
const references = computed(() => {
  const refs = snapshot?.refs ?? {}
  if (task.value !== 'WORKFLOW') return refs
  // A graph draft may be requested from the run tab. It binds to the current
  // graph, not the inspected run. Keep comparing the *full* local snapshot.
  return Object.fromEntries(Object.entries(refs).filter(([k]) => k === 'flowId' || k === 'revision'))
})
const allowContext = computed(() => caps.limits.allowContext === true && Object.keys(references.value).length > 0)
const canApply = snapshot?.canApply === true && typeof snapshot?.handle?.provider.apply === 'function'
const invalid = ref(!sameAiPage(snapshot, route))
const task = ref(props.initial)
const question = ref('')
const includeContext = ref(false)
const input = ref(null)
const heading = ref(null)
const preview = shallowRef(null)
const answer = shallowRef(null)
const protectedReply = ref(false)
const evidence = computed(() => answer.value || preview.value)
const proposal = computed(() => answer.value?.proposal)
const draft = computed(() => proposal.value.type === 'SQL' ? proposal.value.sql : stringifyEtlJson(proposal.value.definition, null, 2))
const confirmed = ref(false)
const decided = ref('')
const deadline = ref(0)
let timer, approvedInput, applying = false
const suggestion = computed(() => task.value === 'HELP' ? t(`dfAi.pages.${session.page}`) : t(`dfAi.examples.${task.value}`))
const structured = taskName => taskName === 'SQL' || taskName === 'WORKFLOW'
const supported = item => !structured(item) || provider?.structured === true
const canPreview = computed(() => !blocked.value && !busy.value && !invalid.value && props.tasks.includes(task.value)
  && supported(task.value) && isText(question.value) && question.value.length <= 2000)
const tokenUsage = computed(() => {
  const usage = answer.value.usage
  const known = n => Number.isSafeInteger(n) && n >= 0
  return usage?.known === true && known(usage.inputTokens) && known(usage.outputTokens)
    ? t('dfAi.tokenUsage', usage) : t('dfAi.unknownUsage')
})

function clear() {
  clearTimeout(timer)
  cancel()
  approvedInput = undefined
  preview.value = answer.value = null
  confirmed.value = protectedReply.value = false
  decided.value = ''
  deadline.value = 0
}
function invalidate() {
  invalid.value = true
  clear()
  question.value = error.value = ''
}
function fresh() {
  if (invalid.value || !session.valid() || !sameAiPage(snapshot, route)) {
    invalidate()
    return false
  }
  return true
}
watch(task, () => { includeContext.value = false })
watch(() => sameAiPage(snapshot, route), same => {
  if (!same && !applying) invalidate()
}, { flush: 'sync' })
onBeforeUnmount(() => clearTimeout(timer))
function expire() {
  clear()
  question.value = ''
  error.value = 'dfAi.errors.AI_EXPIRED'
}
function arm(expiresAt) {
  clearTimeout(timer)
  deadline.value = Math.min(expiresAt, Date.now() + 300000)
  timer = setTimeout(expire, Math.max(0, deadline.value - Date.now()))
  nextTick(() => heading.value?.focus())
}
function example() {
  if (busy.value || question.value.trim()) return
  question.value = suggestion.value
  input.value?.focus()
}
function edit() {
  if (busy.value || !fresh()) return
  clear()
  nextTick(() => input.value?.focus())
}
function validEvidence(result) {
  return Array.isArray(result?.facts) && result.facts.every(f => isText(f?.label) && typeof f.value === 'string' && isText(f.source))
    && listOfText(result.warnings)
}
function prepare() {
  if (!canPreview.value || evidence.value || !fresh()) return
  const payload = {
    page: session.page, locale: session.locale, task: task.value, question: question.value.trim(),
    ...references.value, includeContext: allowContext.value && includeContext.value
  }
  run(signal => previewAi(payload, signal), value => {
    if (!fresh()) return
    if (!isText(value?.approvalId) || !isText(value.content) || value.model !== caps.profile.model
      || value.providerId !== provider.id || value.local !== provider.local || !validEvidence(value)
      || (value.restricted !== undefined && typeof value.restricted !== 'boolean') || !isText(value.expiresAt)) throw new Error()
    const expiry = Date.parse(value.expiresAt)
    if (!Number.isFinite(expiry) || expiry <= Date.now()) return expire()
    approvedInput = payload
    preview.value = value
    arm(expiry)
  })
}
function validProposal(p, type) {
  if (!structured(type) || protectedReply.value) return p == null
  if (p?.type !== type || !listOfText(p.changes) || !listOfText(p.missing)) return false
  // Sanity-check the server's SELECT-only shape, not a substitute for its SQL parser.
  if (type === 'SQL') return isText(p.sql) && !p.definition && /^\s*select\b\s*\S/i.test(p.sql)
    && !/;|--|\/\*|\*\/|#/.test(p.sql)
  const graph = p.definition
  return !p.sql && Array.isArray(graph?.nodes) && graph.nodes.length > 0 && Array.isArray(graph.edges)
}
async function send() {
  if (blocked.value || busy.value || !preview.value || !approvedInput || !fresh()) return
  if (Date.now() >= deadline.value) return expire()
  // One consent, one attempt. The server checks expiry again before dispatch.
  clearTimeout(timer)
  const payload = approvedInput
  approvedInput = undefined
  const { approvalId, restricted } = preview.value
  protectedReply.value = restricted === true
  await run(signal => assistAi(payload, approvalId, signal), value => {
    if (!fresh()) return
    if (!isText(value?.requestId) || !isText(value.answer) || value.model !== caps.profile.model
      || !validEvidence(value) || !validProposal(value.proposal, payload.task)) {
      error.value = 'dfAi.errors.AI_INVALID_OUTPUT'
      return
    }
    preview.value = null
    question.value = ''
    answer.value = value
    arm(Date.now() + 300000)
  })
  if (!restricted && session.valid()) emit('usage')
  if (error.value) preview.value = null
}
function decide(decision) {
  const accept = decision === 'ACCEPT'
  if (busy.value || decided.value || !proposal.value || !fresh() || (accept && (!canApply || !confirmed.value))) return
  if (Date.now() >= deadline.value) return expire()
  const { requestId, proposal: proposed } = answer.value
  decided.value = 'pending'
  run(signal => feedbackAi(requestId, decision, signal), async (value, live) => {
    if (!fresh()) return
    if (Date.now() >= deadline.value) return expire()
    if (value?.requestId !== requestId || value.decision !== decision) throw new Error()
    if (!accept) {
      decided.value = decision
      return
    }
    // A successful local fill changes its own editor stamp. The page also checks
    // stamp immediately before its mutation. Feedback alone never edits anything.
    applying = true
    try {
      const applied = await snapshot.handle.provider.apply(proposed, snapshot.stamp)
      if (!live()) return
      if (applied === true) emit('done')
      else error.value = 'dfAi.notApplied'
    } finally {
      applying = false
      if (live() && !sameAiPage(snapshot, route)) invalidate()
    }
  })
}
</script>
