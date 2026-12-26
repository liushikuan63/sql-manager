import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { parse } from 'vue/compiler-sfc'
import { describe, expect, it } from 'vitest'
import router from './router'
import en from './i18n/locales/en-US'
import zh from './i18n/locales/zh-CN'

// Inspect authored templates, including lazy panels and teleported dialogs. The
// browser suite separately checks the rendered layout, tab order and hit targets.
function elements(root) {
  return root.children.flatMap(node => node.tag ? [node, ...elements(node)] : [])
}

function attribute(node, name) {
  return node.props.find(prop => prop.name === name)?.value?.content
}

function hasName(node) {
  return ['title', 'aria-label', 'aria-labelledby'].some(name =>
    attribute(node, name)?.trim() || node.props.some(prop => prop.name === 'bind' && prop.arg?.content === name && prop.exp?.content.trim()))
}

const templates = new Map()
for (const file of Object.keys(import.meta.glob('./**/*.vue'))) {
  const filename = resolve('src', file)
  const { descriptor } = parse(readFileSync(filename, 'utf8'), { filename })
  if (descriptor.template) templates.set(filename, elements(descriptor.template.ast))
}

describe('workbench layout contracts', () => {
  it('uses a compact page window for numbered pagination on narrow screens', () => {
    const problems = []
    for (const [file, nodes] of templates) {
      for (const node of nodes) {
        if (!['el-pagination', 'ElPagination'].includes(node.tag)) continue
        const layout = attribute(node, 'layout')
        if (layout && !layout.includes('pager')) continue
        const count = node.props.find(prop => prop.name === 'bind' && prop.arg?.content === 'pager-count')
        const expression = count?.exp?.content.trim()
        if (!expression || Number(expression) > 5) {
          problems.push(file + ':' + node.loc.start.line + ' needs compact :pager-count')
        }
      }
    }
    expect(problems).toEqual([])
  })

  it('gives each Element Plus table a named scroll region when it overflows', () => {
    const problems = []
    for (const [file, nodes] of templates) {
      for (const node of nodes) {
        if (!['el-table', 'ElTable'].includes(node.tag)) continue
        const label = node.props.find(prop => prop.name === 'table-scroll')?.exp?.content
        if (!label?.trim()) problems.push(file + ':' + node.loc.start.line + ' missing v-table-scroll label')
      }
    }
    expect(problems).toEqual([])
  })

  it('requires named dialogs and drawers, and bounded Element Plus dialogs', () => {
    const problems = []
    for (const [file, nodes] of templates) {
      for (const node of nodes) {
        const dialog = ['el-dialog', 'ElDialog'].includes(node.tag)
        if (!dialog && !['el-drawer', 'ElDrawer', 'dialog'].includes(node.tag) && attribute(node, 'role') !== 'dialog') continue
        const position = file + ':' + node.loc.start.line
        if (!hasName(node)) problems.push(position + ' missing title or accessible name')
        if (dialog && !attribute(node, 'class')?.split(/\s+/).includes('workbench-form-dialog')) {
          problems.push(position + ' missing workbench-form-dialog')
        }
      }
    }
    expect(problems).toEqual([])
  })

  const routes = router.getRoutes().filter(route => !route.redirect)
  it.each(routes)('$path has one page heading and a translated title in both languages', async route => {
    const component = route.components.default
    const view = typeof component === 'function' ? (await component()).default : component
    const nodes = templates.get(resolve(view.__file))
    const headings = nodes?.filter(node => node.tag === 'h1')
    expect(headings, view.__file).toHaveLength(1)
    const headingId = attribute(headings[0], 'id')
    expect(headingId, view.__file).toMatch(/^\S+$/)
    expect(nodes.filter(node => attribute(node, 'id') === headingId), view.__file).toHaveLength(1)
    const region = nodes[0]
    expect(['section', 'main'], view.__file).toContain(region.tag)
    expect(attribute(region, 'aria-labelledby')?.split(/\s+/), view.__file).toContain(headingId)
    for (const messages of [zh, en]) {
      const title = route.meta.titleKey.split('.').reduce((group, key) => group?.[key], messages)
      expect(title, route.meta.titleKey).toMatch(/\S/)
    }
  })
})
