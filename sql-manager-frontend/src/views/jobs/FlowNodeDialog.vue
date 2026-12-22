<template>
  <!-- Keep the form mounted: uploads, partial inputs and validation belong to the draft. -->
  <div v-show="modelValue" ref="layer" class="node-config-layer" :data-open="modelValue || undefined" @keydown="onKeydown">
    <section class="node-config-dialog" role="dialog" aria-modal="true" :aria-labelledby="titleId" data-testid="node-dialog">
      <header class="node-config-header">
        <h2 :id="titleId" ref="heading" tabindex="-1">{{ title }}</h2>
        <button ref="closeButton" type="button" class="close-button" data-testid="node-dialog-close" :aria-label="t('common.close')" @click="close">×</button>
      </header>
      <div ref="content" class="node-config-content"><slot /></div>
      <footer class="node-config-footer">
        <span>{{ t('dfNodeDialog.hint') }}</span>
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
    to.focus({ preventScroll: true })
  }
}
</script>

<style scoped>
:global(.app-main:has(.node-config-layer[data-open])) { overflow: hidden; scrollbar-gutter: stable; }
.node-config-layer {
  position: fixed; inset: 0; z-index: 1900; display: grid; place-items: center;
  background: rgb(12 18 38 / 44%); overscroll-behavior: contain; overflow: auto;
}
.node-config-dialog {
  display: flex; flex-direction: column; width: min(1040px, calc(100vw - 48px)); max-width: 100%;
  max-height: calc(100dvh - 64px); overflow: hidden; border-radius: 12px;
  background: var(--workbench-panel); color: var(--workbench-text); box-shadow: 0 16px 48px rgb(8 16 40 / 22%);
}
.node-config-header, .node-config-footer { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 12px 20px; }
.node-config-header { border-bottom: 1px solid var(--workbench-border); }
.node-config-header h2 { margin: 0; font-size: 17px; overflow-wrap: anywhere; line-height: 1.4; }
.node-config-content { min-height: 0; padding: 16px 20px; overflow: auto; overscroll-behavior: contain; scroll-padding: 36px 12px; }
.node-config-footer { border-top: 1px solid var(--workbench-border); color: var(--workbench-text-muted); font-size: 13px; line-height: 1.5; }
.node-config-dialog button { flex-shrink: 0; cursor: pointer; border-radius: 6px; border: none; }
.close-button { width: 36px; height: 36px; background: transparent; color: var(--workbench-text-regular); font-size: 24px; line-height: 1; }
.close-button:hover { background: var(--workbench-panel-muted); }
.done-button { min-height: 36px; padding: 6px 16px; background: var(--workbench-accent); color: var(--workbench-on-accent); font-weight: 600; }
.done-button:hover { background: var(--el-color-primary-dark-2); }
.node-config-header h2:focus-visible,
.node-config-dialog button:focus-visible { outline: 2px solid var(--workbench-accent); outline-offset: 2px; }
@media (max-width: 767px), (max-height: 500px) {
  .node-config-dialog { width: 100vw; height: 100dvh; max-height: 100dvh; border-radius: 0; }
  .node-config-header, .node-config-footer, .node-config-content { padding: 10px 12px; }
  .node-config-footer { font-size: 12px; padding-bottom: max(10px, env(safe-area-inset-bottom)); }
  .done-button { padding-inline: 12px; }
}
</style>
