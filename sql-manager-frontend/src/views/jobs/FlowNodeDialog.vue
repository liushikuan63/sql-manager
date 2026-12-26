<template>
  <!-- Keep the form mounted: uploads, partial inputs and validation belong to the draft. -->
  <div v-show="modelValue" ref="layer" class="node-config-layer" :data-open="modelValue || undefined" @keydown="onKeydown">
    <section class="node-config-dialog" role="dialog" aria-modal="true" :aria-labelledby="titleId" :aria-describedby="hintId" data-testid="node-dialog">
      <header class="node-config-header">
        <h2 :id="titleId" ref="heading" tabindex="-1" :title="title">{{ title }}</h2>
        <button ref="closeButton" type="button" class="close-button" data-testid="node-dialog-close" :aria-label="t('common.close')" @click="close">×</button>
      </header>
      <div ref="content" class="node-config-content"><slot /></div>
      <footer class="node-config-footer">
        <span :id="hintId">{{ t('dfNodeDialog.hint') }}</span>
        <button ref="doneButton" type="button" class="done-button" data-testid="node-dialog-done" @click="close">{{ t('dfNodeDialog.back') }}</button>
      </footer>
    </section>
  </div>
</template>

<script setup>
import { getCurrentInstance, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'

const props = defineProps({ modelValue: Boolean, title: { type: String, required: true } })
const emit = defineEmits(['update:modelValue'])
const { t } = useI18n()
const titleId = `node-config-${getCurrentInstance().uid}`
const hintId = `${titleId}-hint`
const layer = ref(null)
const content = ref(null)
const heading = ref(null)
const closeButton = ref(null)
const doneButton = ref(null)
let origin
const locked = []

function close() { emit('update:modelValue', false) }
function lockBackground() {
  origin = document.activeElement
  // Element Plus menus and confirmations are teleported to body. Leave them interactive.
  for (let current = layer.value; current?.parentElement && current.parentElement !== document.body; current = current.parentElement) {
    for (const sibling of current.parentElement.children) {
      if (sibling !== current && !sibling.hasAttribute('inert')) {
        sibling.setAttribute('inert', '')
        locked.push(sibling)
      }
    }
  }
  layer.value.scrollTop = 0
  content.value.scrollTop = 0
  document.addEventListener('keydown', onDocumentKey)
  // Wait for v-show. A webview may deliver the opening Enter's keypress
  // to the new focus target, so start on a non-activatable title, not Close.
  nextTick(() => {
    if (props.modelValue && layer.value && !layer.value.contains(document.activeElement)) {
      heading.value.focus({ preventScroll: true })
    }
  })
}
function onDocumentKey(event) {
  // A blurred control can leave the document itself focused. Never intercept
  // key presses aimed at a teleported selector or confirmation dialog.
  if (event.target === document.body || event.target === document.documentElement) onKeydown(event)
}
function release() {
  document.removeEventListener('keydown', onDocumentKey)
  for (const sibling of locked.splice(0)) sibling.removeAttribute('inert')
  if (origin?.isConnected) origin.focus({ preventScroll: true })
  origin = null
}
function update(open) {
  if (open) lockBackground()
  else release()
}
onMounted(() => { if (props.modelValue) lockBackground() })
watch(() => props.modelValue, update, { flush: 'post' })
onBeforeUnmount(release)
watch(() => props.title, async () => {
  if (!props.modelValue) return
  await nextTick()
  if (content.value && !layer.value.contains(document.activeElement)) {
    content.value.scrollTop = 0
    heading.value.focus({ preventScroll: true })
  }
})

function onKeydown(event) {
  if (event.defaultPrevented || event.isComposing) return
  if ((event.ctrlKey || event.metaKey) && ['k', 's'].includes(event.key.toLowerCase())) {
    event.stopPropagation()
    event.preventDefault()
  } else if (event.key === 'Escape') {
    if (event.target.closest?.('[aria-expanded="true"][role="combobox"]')) return
    event.stopPropagation()
    event.preventDefault()
    close()
  } else if (event.key === 'Tab') {
    // Both ends are always enabled, including when the node is read-only.
    const wrap = event.shiftKey
      ? event.target === closeButton.value || event.target === heading.value
      : event.target === doneButton.value
    if (!wrap && layer.value.contains(event.target)) return
    event.preventDefault()
    const to = event.shiftKey ? doneButton.value : closeButton.value
    // With the on-screen keyboard open, the whole layer may scroll.
    to.focus()
  }
}
</script>

<style scoped>
:global(.app-main:has(.node-config-layer[data-open])) { overflow: hidden; scrollbar-gutter: stable; }
.node-config-layer {
  position: fixed; inset: 0; z-index: 1900; display: grid; place-items: center;
  grid-template-columns: minmax(0, 1fr);
  background: rgb(12 18 38 / 48%); overscroll-behavior: contain; overflow: auto;
}
.node-config-dialog {
  box-sizing: border-box;
  display: flex; flex-direction: column; width: min(1040px, calc(100% - 48px)); min-width: 0;
  max-height: calc(100vh - 64px);
  max-height: calc(100dvh - 64px);
  overflow: hidden; border-radius: 12px;
  background: var(--workbench-panel); color: var(--workbench-text);
  box-shadow: 0 0 0 1px var(--workbench-border), 0 20px 56px rgb(8 16 40 / 26%);
}
.node-config-header, .node-config-footer {
  display: flex; flex: none; align-items: center; justify-content: space-between;
  gap: 12px; padding: 12px 20px;
}
.node-config-header { border-bottom: 1px solid var(--workbench-border); }
.node-config-header h2 {
  margin: 0; min-width: 0; max-height: 2.8em; overflow: auto; overflow-wrap: anywhere;
  font-size: var(--workbench-font-section); font-weight: 650; line-height: 1.4;
}
.node-config-content {
  min-width: 0; min-height: 0; padding: 16px 20px;
  overflow: auto; overflow-wrap: anywhere; overscroll-behavior: contain; scroll-padding: 36px 12px;
}
.node-config-footer {
  border-top: 1px solid var(--workbench-border); background: var(--workbench-panel-muted);
  color: var(--workbench-text-regular); font-size: 13px; line-height: 1.5; overflow-wrap: anywhere;
}
.node-config-dialog button { flex-shrink: 0; cursor: pointer; border-radius: var(--workbench-radius); border: none; font-family: inherit; }
.close-button { width: 36px; height: 36px; background: transparent; color: var(--workbench-text-regular); font-size: 24px; line-height: 1; }
.close-button:hover { background: var(--workbench-accent-soft); color: var(--workbench-accent); }
.done-button {
  min-height: 36px; padding: 6px 16px;
  background: var(--workbench-accent); color: var(--workbench-on-accent);
  font-size: var(--workbench-font-body); font-weight: 600;
}
.done-button:hover { background: color-mix(in srgb, var(--workbench-accent) 88%, var(--workbench-text)); }
.node-config-header h2:focus-visible,
.node-config-dialog button:focus-visible { outline: 2px solid var(--workbench-focus); outline-offset: 2px; }
@media (max-width: 767px), (max-height: 500px) {
  .node-config-dialog { width: 100%; height: 100vh; height: 100dvh; max-height: none; border-radius: 0; }
  .node-config-header, .node-config-footer, .node-config-content {
    padding: 10px max(12px, env(safe-area-inset-right)) 10px max(12px, env(safe-area-inset-left));
  }
  .node-config-header { padding-top: max(8px, env(safe-area-inset-top)); }
  .node-config-footer { gap: 8px; font-size: 12px; padding-bottom: max(10px, env(safe-area-inset-bottom)); }
  .done-button { padding-inline: 12px; }
}
@media (max-width: 360px) {
  .node-config-footer { align-items: stretch; flex-direction: column; }
}
@media (max-height: 400px) {
  .node-config-header { padding-block: max(4px, env(safe-area-inset-top)) 4px; }
  .node-config-footer { padding-block: 4px max(4px, env(safe-area-inset-bottom)); }
  .node-config-content { padding-block: 8px; scroll-padding-block: 12px; }
}
/* If the keyboard leaves too little room for fixed actions, scroll the whole dialog. */
@media (max-height: 240px) {
  .node-config-layer { align-items: start; }
  .node-config-dialog { height: auto; }
  .node-config-content { overflow: visible; }
}
</style>
