import { ref } from 'vue'

const STYLE_STORAGE_KEY = 'sql-manager.visual-style'
const DEFAULT_STYLE = 'nebula'
const STYLE_OPTIONS = Object.freeze(['nebula', 'arctic', 'ember'])

// One appearance state for the signed-in shell and the public sign-in page.
const isDark = ref(false)
const activeStyle = ref(DEFAULT_STYLE)

function applyTheme() {
  const root = document.documentElement
  root.classList.toggle('dark', isDark.value)
  root.dataset.visualStyle = activeStyle.value
}

function toggleTheme() {
  isDark.value = !isDark.value
  localStorage.setItem('theme', isDark.value ? 'dark' : 'light')
  applyTheme()
}

function selectStyle(style) {
  if (!STYLE_OPTIONS.includes(style)) return
  activeStyle.value = style
  localStorage.setItem(STYLE_STORAGE_KEY, style)
  applyTheme()
}

export function useTheme() {
  isDark.value = localStorage.getItem('theme') === 'dark'
  const storedStyle = localStorage.getItem(STYLE_STORAGE_KEY)
  activeStyle.value = STYLE_OPTIONS.includes(storedStyle) ? storedStyle : DEFAULT_STYLE
  applyTheme()
  return { isDark, activeStyle, styleOptions: STYLE_OPTIONS, selectStyle, toggleTheme }
}
