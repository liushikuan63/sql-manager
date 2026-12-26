<template>
  <teleport to="body">
    <dialog
      v-if="visible"
      ref="dialogRef"
      class="cmd-palette-backdrop"
      @cancel.prevent="close"
      aria-modal="true"
      :aria-label="t('commandPalette.title')"
      data-testid="command-palette-dialog"
      @click.self="close"
    >
      <div class="cmd-palette-box" @keydown.tab.prevent="cycleFocus">
        <div class="cmd-palette-input-row">
          <Search class="cmd-palette-search" aria-hidden="true" />
          <input
            ref="inputRef"
            autofocus
            @keydown="onKeydown"
            v-model="keyword"
            type="search"
            class="cmd-palette-input"
            role="combobox"
            aria-autocomplete="list"
            aria-controls="cmd-palette-results"
            :aria-expanded="filteredItems.length > 0"
            :aria-activedescendant="filteredItems.length ? `cmd-option-${activeIndex}` : undefined"
            :placeholder="t('commandPalette.placeholder')"
            :aria-label="t('commandPalette.placeholder')"
            data-testid="command-palette-input"
          />
          <button ref="closeRef" type="button" class="cmd-palette-kbd" :aria-label="t('common.close')" @click="close">Esc</button>
        </div>
        <ul
          v-show="filteredItems.length"
          id="cmd-palette-results"
          ref="listRef"
          class="cmd-palette-list"
          role="listbox"
          :aria-label="t('commandPalette.title')"
        >
          <li
            v-for="(item, idx) in filteredItems"
            :key="item.id"
            :id="`cmd-option-${idx}`"
            role="option"
            :aria-selected="idx === activeIndex"
            :class="['cmd-palette-item', { 'is-active': idx === activeIndex }]"
            :data-testid="`cmd-item-${item.id}`"
            @mousemove="activeIndex = idx"
            @click="execute(item)"
          >
            <div class="cmd-palette-item-main">
              <span class="cmd-palette-item-title">{{ item.label }}</span>
              <span v-if="item.hint" class="cmd-palette-item-hint">{{ item.hint }}</span>
            </div>
            <span class="cmd-palette-item-group">{{ item.group }}</span>
          </li>
        </ul>
        <p v-if="!filteredItems.length" class="cmd-palette-empty" role="status">
          {{ t('commandPalette.empty') }}
        </p>
      </div>
    </dialog>
  </teleport>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { Search } from '@element-plus/icons-vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  navigationGroups: { type: Array, default: () => [] },
  canOperate: { type: Boolean, default: false }
})

const emit = defineEmits(['update:modelValue', 'toggle-theme', 'toggle-locale'])

const router = useRouter()
const { t } = useI18n()

const keyword = ref('')
const activeIndex = ref(0)
const dialogRef = ref(null)
const closeRef = ref(null)
const inputRef = ref(null)
const listRef = ref(null)

const visible = computed({
  get: () => props.modelValue,
  set: val => emit('update:modelValue', val)
})

const allItems = computed(() => {
  const items = [
    {
      id: 'nav-dashboard',
      label: t('nav.dashboard'),
      hint: '/dashboard',
      group: t('commandPalette.groupNav'),
      run: () => router.push('/dashboard')
    }
  ]
  for (const grp of props.navigationGroups || []) {
    const groupLabel = t(`nav.groups.${grp.key}`)
    for (const entry of grp.items || []) {
      items.push({
        id: `nav-${entry.key}`,
        label: t(`nav.${entry.key}`),
        hint: entry.path,
        group: groupLabel,
        run: () => router.push(entry.path)
      })
    }
  }
  if (props.canOperate) {
    items.push({
      id: 'action-new-flow',
      label: t('commandPalette.actionNewFlow'),
      hint: '/jobs/new',
      group: t('commandPalette.groupActions'),
      run: () => router.push('/jobs/new')
    })
  }
  items.push(
    {
      id: 'action-toggle-theme',
      label: t('commandPalette.actionToggleTheme'),
      hint: 'Light / Dark',
      group: t('commandPalette.groupActions'),
      run: () => emit('toggle-theme')
    },
    {
      id: 'action-toggle-locale',
      label: t('commandPalette.actionToggleLocale'),
      hint: 'zh-CN / en-US',
      group: t('commandPalette.groupActions'),
      run: () => emit('toggle-locale')
    }
  )
  return items
})

const filteredItems = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return allItems.value
  return allItems.value.filter(item =>
    item.label.toLowerCase().includes(q)
    || (item.hint && item.hint.toLowerCase().includes(q))
    || (item.group && item.group.toLowerCase().includes(q))
  )
})

watch(visible, async isOpen => {
  if (isOpen) {
    keyword.value = ''
    activeIndex.value = 0
    await nextTick()
    dialogRef.value?.showModal()
  } else {
    // Close before v-if removes the dialog so the browser can restore the opener.
    dialogRef.value?.close()
  }
}, { immediate: true })

function cycleFocus() {
  // The options use aria-activedescendant. Only the input and close button are Tab stops.
  const next = document.activeElement === inputRef.value ? closeRef : inputRef
  next.value?.focus()
}

watch(filteredItems, list => {
  if (activeIndex.value >= list.length) {
    activeIndex.value = Math.max(0, list.length - 1)
  }
  nextTick(revealActiveItem)
})

// Keep keyboard focus in the search field while revealing the active option.
function revealActiveItem() {
  listRef.value?.querySelector('[aria-selected="true"]')?.scrollIntoView?.({ block: 'nearest' })
}

function close() {
  visible.value = false
}

function execute(item) {
  if (!item) return
  close()
  item.run()
}

function onKeydown(event) {
  if (event.isComposing) return
  if (event.key === 'Escape') {
    event.preventDefault()
    close()
    return
  }
  if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    event.preventDefault()
    const count = filteredItems.value.length
    if (!count) return
    const step = event.key === 'ArrowDown' ? 1 : -1
    activeIndex.value = (activeIndex.value + step + count) % count
    nextTick(revealActiveItem)
    return
  }
  if (event.key === 'Enter') {
    event.preventDefault()
    execute(filteredItems.value[activeIndex.value])
  }
}

function onGlobalKeydown(event) {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault()
    visible.value = !visible.value
  }
}

onMounted(() => {
  window.addEventListener('keydown', onGlobalKeydown)
})

onUnmounted(() => {
  window.removeEventListener('keydown', onGlobalKeydown)
})
</script>

<style scoped>
.cmd-palette-backdrop {
  position: fixed;
  inset: 0;
  margin: 0;
  border: 0;
  width: 100%;
  max-width: none;
  max-height: none;
  color: var(--workbench-text);
  background: transparent;
  overscroll-behavior: contain;
  justify-content: center;
  align-items: flex-start;
  padding: 12vh var(--workbench-space-2) var(--workbench-space-2);
  height: 100vh;
  height: 100dvh;
}
.cmd-palette-backdrop[open] { display: flex; }
.cmd-palette-backdrop::backdrop {
  background: color-mix(in srgb, var(--workbench-nav) 52%, transparent);
  backdrop-filter: blur(4px);
}
.cmd-palette-box {
  display: flex;
  flex-direction: column;
  width: min(560px, 100%);
  max-height: 100%;
  background: var(--workbench-panel);
  color: var(--workbench-text);
  border: 1px solid var(--workbench-border);
  border-radius: calc(var(--workbench-radius) + 6px);
  box-shadow: var(--workbench-shadow);
  overflow: hidden;
}
.cmd-palette-input-row {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  gap: var(--workbench-space-1);
  padding: var(--workbench-space-2);
  border-bottom: 1px solid var(--workbench-border);
}
.cmd-palette-input-row:focus-within {
  border-color: var(--workbench-focus);
  box-shadow: inset 0 -1px var(--workbench-focus);
}
.cmd-palette-search {
  flex: 0 0 20px;
  height: 20px;
  color: var(--workbench-accent);
}
.cmd-palette-input {
  flex: 1;
  min-width: 0;
  border: none;
  outline: none;
  background: transparent;
  color: inherit;
  caret-color: var(--workbench-accent);
  font-size: var(--workbench-font-section);
  text-overflow: ellipsis;
}
.cmd-palette-input::placeholder {
  color: var(--workbench-text-muted);
}
.cmd-palette-kbd {
  min-height: 30px;
  cursor: pointer;
  font-size: var(--workbench-font-meta);
  padding: 2px 6px;
  border-radius: 4px;
  border: 1px solid var(--workbench-border);
  border-bottom-width: 2px;
  color: var(--workbench-text-regular);
  background: var(--workbench-panel-muted);
}
.cmd-palette-list {
  list-style: none;
  margin: 0;
  min-height: 0;
  max-height: 400px;
  padding: var(--workbench-space-1);
  scroll-padding-block: var(--workbench-space-1);
  overflow-y: auto;
  overscroll-behavior: contain;
}
.cmd-palette-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--workbench-space-1);
  padding: var(--workbench-space-1) 12px;
  border-radius: var(--workbench-radius);
  overflow-wrap: anywhere;
  cursor: pointer;
}
.cmd-palette-item.is-active {
  background: var(--workbench-accent-soft);
  color: var(--workbench-accent);
  box-shadow: inset 3px 0 var(--workbench-accent);
}
.cmd-palette-item-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.cmd-palette-item-title {
  font-size: var(--workbench-font-body);
  font-weight: 600;
}
.cmd-palette-item-hint {
  font-family: ui-monospace, Consolas, monospace;
  font-size: var(--workbench-font-meta);
  color: var(--workbench-text-muted);
}
.cmd-palette-item-group {
  flex-shrink: 0;
  max-width: 42%;
  font-size: var(--workbench-font-meta);
  text-align: right;
  color: var(--workbench-text-muted);
}
.is-active .cmd-palette-item-hint,
.is-active .cmd-palette-item-group {
  color: var(--workbench-text-regular);
}
.cmd-palette-empty {
  padding: var(--workbench-space-3) var(--workbench-space-2);
  overflow-wrap: anywhere;
  overflow-y: auto;
  text-align: center;
  color: var(--workbench-text-muted);
  font-size: var(--workbench-font-body);
}
@media (max-height: 480px), (max-width: 480px) {
  .cmd-palette-backdrop { padding: var(--workbench-space-1); }
  .cmd-palette-input-row { padding-block: 12px; }
}
@media (forced-colors: active) {
  .cmd-palette-item.is-active { outline: 2px solid Highlight; }
}
</style>
