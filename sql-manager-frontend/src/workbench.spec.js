import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

// Vite transforms CSS URL imports for the browser; read the source from Vitest's project cwd.
const css = readFileSync(resolve(process.cwd(), 'src/workbench.css'), 'utf8')

function tokens(selector) {
  const selectorStart = css.indexOf(selector)
  if (selectorStart < 0) throw new Error(`Missing palette selector ${selector}`)
  const block = css.slice(selectorStart + selector.length).split('\n}')[0]
  return Object.fromEntries([...block.matchAll(/(--[\w-]+):\s*(#[\da-f]{6});/gi)].map(match => [match[1], match[2]]))
}
function palette(...selectors) {
  return Object.assign({}, ...selectors.map(tokens))
}
function luminance(hex) {
  const rgb = hex.slice(1).match(/.{2}/g).map(part => parseInt(part, 16) / 255)
    .map(value => value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4)
  return rgb[0] * 0.2126 + rgb[1] * 0.7152 + rgb[2] * 0.0722
}
function contrast(a, b) {
  const values = [luminance(a), luminance(b)].sort((x, y) => y - x)
  return (values[0] + 0.05) / (values[1] + 0.05)
}

const light = palette(':root {')
const dark = palette(':root {', ':root.dark {')
const arcticLight = palette(':root {', ':root[data-visual-style="arctic"] {')
const arcticDark = palette(':root {', ':root.dark {', ':root[data-visual-style="arctic"] {', ':root.dark[data-visual-style="arctic"] {')
const emberLight = palette(':root {', ':root[data-visual-style="ember"] {')
const emberDark = palette(':root {', ':root.dark {', ':root[data-visual-style="ember"] {', ':root.dark[data-visual-style="ember"] {')

describe('workbench palette guardrails (static tokens, not browser coverage)', () => {
  it('defines three distinct visual presets in both color modes', () => {
    expect(light['--workbench-accent']).toBe('#5c46d8')
    expect(arcticLight['--workbench-accent']).toBe('#135bb9')
    expect(emberLight['--workbench-accent']).toBe('#b54237')
    expect(dark['--workbench-page']).toBe('#101018')
    expect(arcticDark['--workbench-page']).toBe('#0d1622')
    expect(emberDark['--workbench-page']).toBe('#191110')
  })
  it('keeps the dashboard hero coordinated with each preset and readable in both modes', () => {
    const palettes = [light, dark, arcticLight, arcticDark, emberLight, emberDark]
    const heroGradients = new Set()

    for (const colors of palettes) {
      const gradient = `${colors['--workbench-hero-from']} ${colors['--workbench-hero-to']}`
      heroGradients.add(gradient)
      expect(contrast('#ffffff', colors['--workbench-hero-from'])).toBeGreaterThanOrEqual(4.5)
      expect(contrast('#ffffff', colors['--workbench-hero-to'])).toBeGreaterThanOrEqual(4.5)
      expect(contrast(colors['--workbench-hero-detail'], colors['--workbench-hero-to'])).toBeGreaterThanOrEqual(4.5)
    }

    expect(heroGradients.size).toBe(6)
  })
  it('retains an outer focus outline when a component error border overrides its shadow', () => {
    const rule = css.match(/\.el-input:focus-within[^{}]+\{([^}]+)\}/)?.[0]
    expect(rule).toContain('.el-input:focus-within .el-input__wrapper')
    expect(rule).toContain('.el-select:focus-within .el-select__wrapper')
    expect(rule).toContain('.el-textarea:focus-within .el-textarea__inner')
    expect(rule).toContain('outline: 2px solid var(--workbench-focus)')
    expect(rule).toContain('outline-offset: 2px')
  })
  for (const [name, colors] of Object.entries({
    'Nebula light': light,
    'Nebula dark': dark,
    'Arctic light': arcticLight,
    'Arctic dark': arcticDark,
    'Ember light': emberLight,
    'Ember dark': emberDark
  })) {
    it(`${name}: text, actions, statuses, controls and focus remain distinguishable`, () => {
      for (const key of ['--workbench-text', '--workbench-text-regular', '--workbench-text-muted', '--workbench-accent']) {
        expect(contrast(colors[key], colors['--workbench-panel']), key).toBeGreaterThanOrEqual(4.5)
      }
      for (const surface of ['--workbench-panel-muted', '--workbench-accent-soft']) {
        expect(contrast(colors['--workbench-text-muted'], colors[surface]), surface).toBeGreaterThanOrEqual(4.5)
      }
      expect(contrast(colors['--workbench-on-accent'], colors['--workbench-accent'])).toBeGreaterThanOrEqual(4.5)
      for (const status of ['success', 'warning', 'danger', 'info']) {
        expect(contrast(colors[`--el-color-${status}`], colors[`--el-color-${status}-light-9`]), status).toBeGreaterThanOrEqual(4.5)
        expect(contrast(colors['--workbench-on-accent'], colors[`--el-color-${status}`]), `${status} button`).toBeGreaterThanOrEqual(4.5)
      }
      expect(contrast(colors['--workbench-control-border'], colors['--workbench-panel'])).toBeGreaterThanOrEqual(3)
      expect(contrast(colors['--workbench-focus'], colors['--workbench-panel'])).toBeGreaterThanOrEqual(3)
      expect(contrast(colors['--workbench-nav-text'], colors['--workbench-nav'])).toBeGreaterThanOrEqual(4.5)
    })
  }
})
