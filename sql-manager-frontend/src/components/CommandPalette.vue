<template>
  <teleport to="body">
    <div
      v-if="visible"
      class="cmd-palette-backdrop"
      role="dialog"
      aria-modal="true"
      :aria-label="t('commandPalette.title')"
      data-testid="command-palette-dialog"
      @click.self="close"
    >
      <div class="cmd-palette-box" @keydown="onKeydown">
        <div class="cmd-palette-input-row">
          <input
            ref="inputRef"
            v-model="keyword"
            type="search"
            class="cmd-palette-input"
            :placeholder="t('commandPalette.placeholder')"
            :aria-label="t('commandPalette.placeholder')"
            data-testid="command-palette-input"
          />
          <kbd class="cmd-palette-kbd">ESC</kbd>
        </div>
        <ul class="cmd-palette-list" role="listbox">
          <li
            v-for="(item, idx) in filteredItems"
            :key="item.id"
            role="option"
            :aria-selected="idx === activeIndex"
            :class="['cmd-palette-item', { 'is-active': idx === activeIndex }]"
            :data-testid="`cmd-item-${item.id}`"
            @mouseenter="activeIndex = idx"
            @click="execute(item)"
          >
            <div class="cmd-palette-item-main">
              <span class="cmd-palette-item-title">{{ item.label }}</span>
              <span v-if="item.hint" class="cmd-palette-item-hint">{{ item.hint }}</span>
            </div>
            <span class="cmd-palette-item-group">{{ item.group }}</span>
          </li>
          <li v-if="filteredItems.length === 0" class="cmd-palette-empty">
            {{ t('commandPalette.empty') }}
          </li>
        </ul>
      </div>
    </div>
  </teleport>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'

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
const inputRef = ref(null)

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
    inputRef.value?.focus()
  }
})

watch(filteredItems, list => {
  if (activeIndex.value >= list.length) {
    activeIndex.value = Math.max(0, list.length - 1)
  }
})

function close() {
  visible.value = false
}

function execute(item) {
  if (!item) return
  close()
  item.run()
}

function onKeydown(event) {
  if (event.key === 'Escape') {
    event.preventDefault()
    close()
    return
  }
  if (event.key === 'ArrowDown') {
    event.preventDefault()
    if (filteredItems.value.length > 0) {
      activeIndex.value = (activeIndex.value + 1) % filteredItems.value.length
    }
    return
  }
  if (event.key === 'ArrowUp') {
    event.preventDefault()
    if (filteredItems.value.length > 0) {
      activeIndex.value = (activeIndex.value - 1 + filteredItems.value.length) % filteredItems.value.length
    }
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
  z-index: 3000;
  background: rgba(15, 23, 42, 0.52);
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding-top: 12vh;
  backdrop-filter: blur(2px);
}
.cmd-palette-box {
  width: min(560px, 92vw);
  background: var(--el-bg-color-overlay, #ffffff);
  color: var(--el-text-color-primary, #1e293b);
  border: 1px solid var(--el-border-color, #e2e8f0);
  border-radius: 12px;
  box-shadow: 0 24px 48px rgba(15, 23, 42, 0.24);
  overflow: hidden;
}
.cmd-palette-input-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 12px 14px;
  border-bottom: 1px solid var(--el-border-color-lighter, #e2e8f0);
}
.cmd-palette-input {
  flex: 1;
  border: none;
  outline: none;
  background: transparent;
  color: inherit;
  font-size: 15px;
}
.cmd-palette-kbd {
  font-size: 11px;
  padding: 2px 6px;
  border-radius: 4px;
  border: 1px solid var(--el-border-color, #cbd5e1);
  color: var(--el-text-color-secondary, #64748b);
}
.cmd-palette-list {
  list-style: none;
  margin: 0;
  padding: 6px;
  max-height: 360px;
  overflow-y: auto;
}
.cmd-palette-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 9px 12px;
  border-radius: 8px;
  cursor: pointer;
}
.cmd-palette-item.is-active {
  background: var(--el-color-primary-light-9, #eff6ff);
  color: var(--el-color-primary, #2563eb);
}
.cmd-palette-item-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.cmd-palette-item-title {
  font-size: 14px;
  font-weight: 500;
}
.cmd-palette-item-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary, #64748b);
}
.cmd-palette-item-group {
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--el-fill-color-light, #f1f5f9);
  color: var(--el-text-color-secondary, #475569);
  white-space: nowrap;
}
.cmd-palette-empty {
  padding: 20px;
  text-align: center;
  color: var(--el-text-color-secondary, #64748b);
  font-size: 13px;
}
</style>
