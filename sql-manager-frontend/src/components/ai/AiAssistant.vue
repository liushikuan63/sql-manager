<template>
  <Teleport to="body">
    <dialog v-if="session" ref="drawer" class="df-ai" aria-labelledby="df-ai-title" data-testid="ai-drawer"
      @cancel.prevent="close" @keydown.esc.prevent.stop="close" @keydown.stop="protectShortcut">
      <header>
        <div class="ai-actions">
          <h2 id="df-ai-title">{{ t('dfAi.title') }}</h2>
          <button type="button" data-testid="ai-close" autofocus :aria-label="t('dfAi.close')" @click="close">×</button>
        </div>
        <div class="ai-actions" role="group" :aria-label="t('dfAi.section')">
          <button v-for="item in sections" :key="item" type="button" :aria-pressed="section === item"
            :data-testid="`ai-${item}`" @click="switchTo(item)">{{ t(`dfAi.${item}`) }}</button>
        </div>
      </header>
      <div ref="scroll" class="ai-scroll">
        <p v-if="notice" role="status" class="ai-note">{{ t(notice) }}</p>
        <p v-if="busy" role="status">{{ t('dfAi.loading') }}</p>
        <div v-else-if="error" class="ai-stack">
          <p role="alert">{{ t(error) }}</p>
          <button type="button" @click="load()">{{ t('dfAi.reload') }}</button>
        </div>
        <template v-else-if="data">
          <div v-if="section !== 'POLICY'" class="ai-summary">
            <strong>{{ t('dfAi.owner') }} · {{ user.userInfo.username }}</strong>
            <span v-if="data.profile.model">{{ savedProvider(data)?.label || data.profile.providerId }} / {{ data.profile.model }}</span>
            <span v-if="data.usage">{{ t('dfAi.budget', {
              requests: data.usage.requests ?? '—', limit: data.profile.dailyLimit ?? data.limits.dailyLimit,
              tokens: data.usage.tokens ?? '—', unknown: data.usage.unknown ?? '—'
            }) }}</span>
          </div>
          <AiConversation v-if="section === 'CHAT'" :session="session" :caps="data" :tasks="tasks" :initial="requested"
            @settings="switchTo('MODEL')" @reload="load()" @usage="refreshUsage" @done="close" />
          <AiSettings v-else :session="session" :data="data" :policy="section === 'POLICY'" @refresh="load" />
        </template>
      </div>
    </dialog>
  </Teleport>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { getAiCapabilities, getAiPolicy } from '@/api/ai'
import { aiTasks, captureAiPage, connectAiAssistant } from './aiBridge'
import { savedProvider, useAiAction, validDirectory, validLimits, versioned, listOfText } from './aiState'
import AiConversation from './AiConversation.vue'
import AiSettings from './AiSettings.vue'

const route = useRoute()
const user = useUserStore()
const { t, locale } = useI18n()
const tasks = computed(() => aiTasks(route, user.userRole))
const sections = computed(() => user.isAdmin ? ['CHAT', 'MODEL', 'POLICY'] : ['CHAT', 'MODEL'])
const session = shallowRef(null)
const drawer = ref(null)
const scroll = ref(null)
const section = ref('CHAT')
const requested = ref('HELP')
const notice = ref('')
const data = shallowRef(null)
const { busy, error, run, cancel } = useAiAction({ valid: () => !!session.value?.valid() })
let opener, disconnect

function identity() {
  return JSON.stringify([user.isIdentityReady, user.sessionRevision, user.userInfo.id, user.userRole,
    route.name, route.fullPath, locale.value])
}
function currentUser() {
  return user.isIdentityReady && tasks.value.length && user.token === localStorage.getItem('token')
}
function open(task) {
  if (session.value || !currentUser()) return false
  if (!tasks.value.includes(task) && !sections.value.includes(task)) return false
  const boundary = identity()
  const scope = {
    page: route.name, locale: locale.value, snapshot: captureAiPage(route),
    valid: () => session.value === scope && identity() === boundary && !!currentUser()
  }
  opener = document.activeElement
  session.value = scope
  requested.value = tasks.value.includes(task) ? task : 'HELP'
  section.value = sections.value.includes(task) ? task : 'CHAT'
  nextTick(() => {
    if (scope.valid()) drawer.value?.showModal()
    else if (session.value === scope) close()
  })
  load()
  return true
}
function switchTo(item) {
  if (item === section.value || !sections.value.includes(item) || !session.value?.valid()) return
  section.value = item
  load()
}
// Quota belongs to the server (including concurrent requests, failures and UTC rollover).
// Do not reload the drawer: that would unmount an unreviewed proposal.
let pendingUsage
function cancelUsage() {
  pendingUsage?.abort()
  pendingUsage = undefined
}
async function refreshUsage() {
  const scope = session.value
  const displayed = data.value
  if (!scope?.valid() || section.value !== 'CHAT' || !displayed) return
  cancelUsage()
  const controller = new AbortController()
  pendingUsage = controller
  data.value = { ...displayed, usage: null }
  try {
    const updated = await getAiCapabilities(controller.signal)
    if (pendingUsage !== controller || !scope.valid() || updated?.profile?.version !== displayed.profile.version
      || updated?.policyVersion !== displayed.policyVersion || !updated?.usage) return
    const { requests, tokens, unknown } = updated.usage
    if ([requests, tokens, unknown].every(n => Number.isSafeInteger(n) && n >= 0)) {
      data.value = { ...displayed, usage: { requests, tokens, unknown } }
    }
  } catch { /* Keep the answer and omit unverified totals. */ }
  finally { if (pendingUsage === controller) cancelUsage() }
}
function load(message = '') {
  if (!session.value?.valid()) return
  cancelUsage()
  cancel()
  data.value = null
  notice.value = message
  if (scroll.value) scroll.value.scrollTop = 0
  const policy = section.value === 'POLICY'
  if (policy && !user.isAdmin) return close()
  run(policy ? getAiPolicy : getAiCapabilities, value => {
    if (!validDirectory(value?.providers) || !(policy
      ? versioned(value) && validLimits(value) && listOfText(value.providerIds)
      : versioned(value.profile) && validLimits(value.limits))) throw new Error()
    data.value = value
  })
}
function close() {
  if (!session.value) return
  session.value = null
  cancelUsage()
  cancel()
  drawer.value?.close()
  data.value = null
  notice.value = ''
  const target = opener
  opener = undefined
  nextTick(() => { if (!session.value && target?.isConnected) target.focus() })
}
function protectShortcut(event) {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') event.preventDefault()
}
watch(identity, close, { flush: 'sync' })
onMounted(() => { disconnect = connectAiAssistant(open) })
onBeforeUnmount(() => { disconnect?.(); close() })
</script>

<style>
/* The native modal owns focus containment, inertness and stacking even above the canvas. */
.df-ai {
  position: fixed; inset: 0 0 0 auto; box-sizing: border-box; margin: 0; padding: 0;
  width: min(534px, 100%); max-width: 100%; height: 100%; max-height: 100%;
  background: var(--workbench-panel); color: var(--workbench-text); border: 0;
  border-inline-start: 1px solid var(--workbench-border); box-shadow: -8px 0 42px rgb(0 0 0 / 12%);
  font: inherit; font-size: 14px; line-height: 1.55; overflow-wrap: anywhere;
}
.df-ai[open] { display: flex; flex-direction: column; }
.df-ai::backdrop { background: rgb(12 22 40 / 42%); }
.df-ai * { box-sizing: border-box; min-width: 0; }
.df-ai header { padding: 16px 22px; border-bottom: 1px solid var(--workbench-border); display: grid; gap: 12px; }
.df-ai .ai-scroll { overflow-y: auto; overscroll-behavior: contain; flex: 1; padding: 20px 22px max(20px, env(safe-area-inset-bottom)); }
.df-ai h2, .df-ai h3, .df-ai p, .df-ai pre, .df-ai ul { margin: 0; }
.df-ai h2 { font-size: 19px; margin-inline-end: auto; }
.df-ai h3 { font-size: 16px; }
.df-ai ul { padding-inline-start: 20px; }
.df-ai pre { font-size: 13px; white-space: pre-wrap; overflow-wrap: anywhere; tab-size: 2; }
.df-ai .ai-stack, .df-ai label, .df-ai fieldset { display: grid; gap: 14px; }
.df-ai .ai-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.df-ai .ai-summary, .df-ai .ai-group { display: grid; gap: 7px; padding: 12px; border-radius: 8px; background: var(--workbench-panel-muted); }
.df-ai .ai-summary { margin-bottom: 18px; font-size: 13px; gap: 2px; }
.df-ai .ai-help, .df-ai .ai-summary span, .df-ai small { font-size: 13px; color: var(--workbench-text-regular); }
.df-ai .ai-note, .df-ai [role=alert] { padding: 10px 14px; border-inline-start: 3px solid var(--workbench-accent); background: var(--workbench-accent-soft); }
.df-ai .ai-note { margin-bottom: 12px; }
.df-ai [role=alert] { border-color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.df-ai fieldset { margin: 0; padding: 0; border: 0; }
.df-ai legend { font-weight: 600; padding: 0; margin-bottom: 6px; }
.df-ai label { gap: 5px; font-weight: 500; }
.df-ai label.ai-check { display: flex; align-items: center; gap: 8px; min-height: 32px; }
.df-ai input[type=checkbox] { flex-shrink: 0; width: 17px; height: 17px; margin: 0; accent-color: var(--workbench-accent); }
.df-ai button, .df-ai input:not([type=checkbox]), .df-ai select, .df-ai textarea {
  font: inherit; background: var(--workbench-panel); color: inherit; border: 1px solid var(--workbench-border);
  border-radius: 6px; padding: 7px 10px; min-height: 38px; width: 100%; max-width: 100%;
}
.df-ai textarea { resize: vertical; min-height: 96px; }
.df-ai button { width: auto; cursor: pointer; white-space: normal; }
.df-ai [data-testid=ai-close] { font-size: 23px; line-height: 1; min-width: 38px; }
.df-ai button:hover:enabled, .df-ai button[aria-pressed=true] { border-color: var(--workbench-accent); background: var(--workbench-accent-soft); }
.df-ai button.ai-primary:enabled { background: var(--workbench-accent); color: var(--workbench-on-accent); border-color: transparent; }
.df-ai :focus-visible { outline: 2px solid var(--workbench-accent); outline-offset: 2px; }
.df-ai :is(button,input,select,textarea):disabled { cursor: not-allowed; opacity: .6; }
.df-ai .ai-limits { grid-template-columns: repeat(auto-fit, minmax(min(126px, 100%), 1fr)); gap: 10px; align-items: end; }
@media (max-width: 480px) {
  .df-ai header, .df-ai .ai-scroll { padding-inline: 14px; }
  .df-ai header { padding-block: 10px; gap: 8px; }
  .df-ai .ai-actions { gap: 6px; }
  .df-ai button { padding-inline: 8px; }
  .df-ai :is(input,textarea,select) { font-size: 16px; }
}
</style>
