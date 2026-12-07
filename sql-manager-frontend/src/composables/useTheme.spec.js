import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { useTheme } from './useTheme'

beforeEach(() => {
  localStorage.removeItem('theme')
  localStorage.removeItem('sql-manager.visual-style')
  document.documentElement.classList.remove('dark')
  delete document.documentElement.dataset.visualStyle
})
afterEach(() => {
  localStorage.removeItem('theme')
  localStorage.removeItem('sql-manager.visual-style')
  document.documentElement.classList.remove('dark')
  delete document.documentElement.dataset.visualStyle
})

describe('shared workbench appearance', () => {
  it('defaults to the light palette without changing session storage', () => {
    localStorage.setItem('token', 'appearance-test-token')
    const { isDark } = useTheme()
    expect(isDark.value).toBe(false)
    expect(document.documentElement.classList.contains('dark')).toBe(false)
    expect(localStorage.getItem('token')).toBe('appearance-test-token')
    localStorage.removeItem('token')
  })

  it('restores an explicit dark choice on initialization', () => {
    localStorage.setItem('theme', 'dark')
    expect(useTheme().isDark.value).toBe(true)
    expect(document.documentElement.classList.contains('dark')).toBe(true)
  })

  it('restores and persists a selectable visual style', () => {
    localStorage.setItem('sql-manager.visual-style', 'arctic')
    const appearance = useTheme()
    expect(appearance.activeStyle.value).toBe('arctic')
    expect(document.documentElement.dataset.visualStyle).toBe('arctic')
    expect(appearance.styleOptions).toEqual(['nebula', 'arctic', 'ember'])

    appearance.selectStyle('ember')
    expect(appearance.activeStyle.value).toBe('ember')
    expect(document.documentElement.dataset.visualStyle).toBe('ember')
    expect(localStorage.getItem('sql-manager.visual-style')).toBe('ember')
  })

  it('ignores style values outside the available presets', () => {
    const appearance = useTheme()
    appearance.selectStyle('unknown')
    expect(appearance.activeStyle.value).toBe('nebula')
    expect(document.documentElement.dataset.visualStyle).toBe('nebula')
    expect(localStorage.getItem('sql-manager.visual-style')).toBeNull()
  })

  it('shares toggles between public and signed-in consumers and persists both choices', () => {
    const shell = useTheme()
    const login = useTheme()
    login.toggleTheme()
    expect(shell.isDark.value).toBe(true)
    expect(localStorage.getItem('theme')).toBe('dark')
    expect(document.documentElement.classList.contains('dark')).toBe(true)
    shell.toggleTheme()
    expect(login.isDark.value).toBe(false)
    expect(localStorage.getItem('theme')).toBe('light')
    expect(document.documentElement.classList.contains('dark')).toBe(false)
  })
})
