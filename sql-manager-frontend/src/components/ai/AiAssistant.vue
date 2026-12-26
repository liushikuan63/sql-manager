<template>
  <Teleport to="body">
    <dialog v-if="session" ref="drawer" class="df-ai" aria-labelledby="df-ai-title" data-testid="ai-drawer"
      @cancel.prevent="close" @keydown.esc.prevent.stop="close" @keydown.stop="protectShortcut">
      <header>
        <h2 id="df-ai-title"><ChatDotSquare aria-hidden="true" />{{ t('dfAi.title') }}</h2>
        <button class="ai-close" type="button" data-testid="ai-close" autofocus :aria-label="t('dfAi.close')" @click="close">
          <Close aria-hidden="true" />
        </button>
        <div class="ai-sections" role="group" :aria-label="t('dfAi.section')">
          <button v-for="item in sections" :id="`ai-section-${item}`" :key="item" type="button" :aria-pressed="section === item"
            :data-testid="`ai-${item}`" @click="switchTo(item)">{{ t(`dfAi.${item}`) }}</button>
        </div>
      </header>
      <div ref="scroll" class="ai-scroll" tabindex="0" role="region" :aria-labelledby="`ai-section-${section}`">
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
import { ChatDotSquare, Close } from '@element-plus/icons-vue'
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
/* Native dialog owns the focus trap. Keep long answers and keyboard scrolling inside its body. */
.df-ai {
  --ai-inset: 20px;
  position: fixed;
  inset: 0 0 0 auto;
  margin: 0;
  padding: 0;
  width: min(534px, 100%);
  max-width: 100%;
  height: 100%;
  height: 100dvh;
  max-height: 100%;
  overflow: hidden;
  border: 0;
  border-inline-start: 1px solid var(--workbench-border);
  background: var(--workbench-panel);
  color: var(--workbench-text);
  box-shadow: var(--workbench-shadow);
  font: inherit;
  overflow-wrap: anywhere;
  font-variant-numeric: tabular-nums;
}
.df-ai[open] { display: flex; flex-direction: column; }
.df-ai::backdrop { background: color-mix(in srgb, var(--workbench-nav) 44%, transparent); }
.df-ai * { min-width: 0; }
.df-ai header {
  display: grid;
  flex: none;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: var(--workbench-space-1);
  padding: max(12px, env(safe-area-inset-top)) var(--ai-inset) 12px;
  border-bottom: 1px solid var(--workbench-border);
}
.df-ai h2 {
  display: flex;
  align-items: center;
  gap: var(--workbench-space-1);
  font-size: 19px;
  font-weight: 650;
}
.df-ai h2 svg { width: 23px; height: 23px; flex-shrink: 0; color: var(--workbench-accent); }
.df-ai h3 { font-size: var(--workbench-font-section); font-weight: 650; }
.df-ai .ai-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  scroll-padding-block: var(--workbench-space-2);
  padding: var(--workbench-space-2) var(--ai-inset) max(20px, env(safe-area-inset-bottom));
}
.df-ai ul { padding-inline-start: 20px; }
.df-ai pre {
  font: 13px/1.65 ui-monospace, Consolas, monospace;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  tab-size: 2;
}
.df-ai .ai-answer { font: inherit; line-height: 1.75; }
.df-ai .ai-stack, .df-ai fieldset { display: grid; gap: var(--workbench-space-2); }
.df-ai .ai-actions { display: flex; align-items: stretch; flex-wrap: wrap; gap: var(--workbench-space-1); }
.df-ai .ai-summary, .df-ai .ai-group {
  display: grid;
  gap: var(--workbench-space-1);
  padding: 12px;
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel-muted);
}
.df-ai .ai-summary {
  margin-bottom: var(--workbench-space-2);
  gap: 3px;
  font-size: 13px;
  border-inline-start: 3px solid var(--workbench-accent);
}
.df-ai .ai-help, .df-ai .ai-summary span, .df-ai small, .df-ai .ai-example {
  font-size: 13px;
  font-weight: 400;
  color: var(--workbench-text-regular);
}
.df-ai .ai-note, .df-ai [role=alert], .df-ai .ai-warnings {
  padding: 10px 14px;
  border-radius: 6px;
  background: var(--workbench-accent-soft);
}
.df-ai .ai-note { margin-bottom: 12px; }
.df-ai [role=alert] { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.df-ai .ai-warnings { padding-inline-start: 30px; color: var(--el-color-warning); background: var(--el-color-warning-light-9); }
.df-ai fieldset { padding: 0; border: 0; }
.df-ai legend { font-weight: 650; margin-bottom: 8px; }
.df-ai .ai-field, .df-ai label { display: grid; gap: 5px; }
.df-ai label { font-weight: 550; }
.df-ai .ai-question-label { display: flex; justify-content: space-between; align-items: baseline; gap: 8px; }
.df-ai .ai-example { grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
.df-ai label.ai-check { display: flex; align-items: center; gap: var(--workbench-space-1); min-height: 32px; }
.df-ai input[type=checkbox] { flex-shrink: 0; width: 17px; height: 17px; accent-color: var(--workbench-accent); }
.df-ai button, .df-ai input:not([type=checkbox]), .df-ai select, .df-ai textarea {
  width: 100%;
  max-width: 100%;
  min-height: 40px;
  padding: 7px 10px;
  border: 1px solid var(--workbench-control-border);
  border-radius: 7px;
  font: inherit;
  font-weight: 400;
  background: var(--workbench-panel);
  color: var(--workbench-text);
}
.df-ai select { text-overflow: ellipsis; }
.df-ai textarea { resize: vertical; min-height: 96px; }
.df-ai button { width: auto; cursor: pointer; white-space: normal; font-weight: 550; }
.df-ai .ai-actions button { flex: 1 1 132px; }
.df-ai .ai-settings-actions button { flex-basis: calc(50% - 4px); }
.df-ai button.ai-close {
  display: grid;
  place-items: center;
  width: 40px;
  padding: 0;
  border-color: transparent;
  color: var(--workbench-text-regular);
}
.df-ai .ai-close svg { width: 20px; height: 20px; }
.df-ai .ai-sections {
  display: flex;
  grid-column: 1 / -1;
  gap: 4px;
  padding: 4px;
  border-radius: var(--workbench-radius);
  background: var(--workbench-panel-muted);
}
.df-ai .ai-sections button {
  flex: 1 1 auto;
  min-height: 36px;
  padding: 5px 6px;
  font-size: 13px;
  color: var(--workbench-text-regular);
  border-color: transparent;
  background: transparent;
}
.df-ai button:hover:enabled { border-color: var(--workbench-accent); background: var(--workbench-accent-soft); }
.df-ai button[aria-pressed=true] {
  font-weight: 650;
  border-color: var(--workbench-border);
  color: var(--workbench-accent);
  background: var(--workbench-panel);
  box-shadow: 0 1px 3px rgb(0 0 0 / 8%);
}
.df-ai button.ai-primary:enabled { background: var(--workbench-accent); color: var(--workbench-on-accent); border-color: transparent; }
.df-ai button.ai-primary:hover:enabled { box-shadow: inset 0 0 0 2px var(--workbench-on-accent); border-color: var(--workbench-accent); }
.df-ai button.ai-revoke { color: var(--el-color-danger); }
.df-ai button.ai-revoke:hover:enabled { background: var(--el-color-danger-light-9); border-color: currentColor; }
.df-ai :focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
.df-ai .ai-scroll:focus-visible { outline-offset: -2px; }
.df-ai :is(button,input,select,textarea):disabled { cursor: not-allowed; opacity: .6; }
.df-ai .ai-limits { grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; align-items: end; }
.df-ai .ai-limits input[aria-invalid=true] { border-color: var(--el-color-danger); }
.df-ai .ai-limits input[aria-invalid=true] + small { color: var(--el-color-danger); }
@media (max-width: 480px) {
  .df-ai { --ai-inset: 14px; }
  .df-ai .ai-actions { gap: 6px; }
  .df-ai button { padding-inline: 8px; }
  .df-ai input:not([type=checkbox]), .df-ai textarea, .df-ai select { font-size: 16px; }
}
@media (max-width: 420px) {
  .df-ai .ai-limits { grid-template-columns: minmax(0, 1fr); }
  .df-ai .ai-limits .ai-field { grid-template-columns: 1fr minmax(100px, 42%); gap: 0 8px; }
  .df-ai .ai-limits input { grid-area: 1 / 2 / 3 / 3; align-self: center; }
}
@media (max-height: 480px) {
  .df-ai header { padding-block: 6px; gap: 4px; }
  .df-ai .ai-scroll { padding-block-start: 10px; }
  .df-ai .ai-stack, .df-ai fieldset { gap: 12px; }
}
@media (max-height: 480px) and (min-width: 500px) {
  .df-ai header { grid-template-columns: auto minmax(0, 1fr) auto; gap: 10px; }
  .df-ai .ai-close { grid-column: 3; }
  .df-ai .ai-sections { grid-area: 1 / 2; }
}
/* A soft keyboard or high zoom can leave less room than the two-row header. */
@media (max-height: 240px) {
  .df-ai[open] { display: block; overflow-y: auto; overscroll-behavior: contain; }
  .df-ai .ai-scroll { overflow: visible; }
}
@media (forced-colors: active) {
  .df-ai button[aria-pressed=true] { border-color: Highlight; }
}
</style>
