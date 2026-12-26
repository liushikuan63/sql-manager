import { afterEach, describe, expect, it, vi } from 'vitest'
import tableScroll from './tableScroll'

let root
let resizeObserver

class TestResizeObserver {
  constructor(callback) {
    this.callback = callback
    this.targets = new Set()
    this.disconnected = false
    resizeObserver = this
  }

  observe(target) {
    this.targets.add(target)
  }

  unobserve(target) {
    this.targets.delete(target)
  }

  disconnect() {
    this.targets.clear()
    this.disconnected = true
  }
}

function makeTable({ clientWidth = 320, scrollWidth = 320, clientHeight = 120, scrollHeight = 120 } = {}) {
  root = document.createElement('div')
  root.className = 'el-table'
  root.innerHTML = `
    <div class="el-table__inner-wrapper">
      <div class="el-table__body-wrapper">
        <div class="el-scrollbar">
          <div class="el-scrollbar__wrap">
            <div class="el-scrollbar__view"><table class="el-table__body"></table></div>
          </div>
        </div>
      </div>
    </div>`
  const wrap = root.querySelector('.el-scrollbar__wrap')
  Object.defineProperties(wrap, {
    clientWidth: { configurable: true, value: clientWidth },
    scrollWidth: { configurable: true, value: scrollWidth },
    clientHeight: { configurable: true, value: clientHeight },
    scrollHeight: { configurable: true, value: scrollHeight }
  })
  document.body.append(root)
  return { root, wrap, body: root.querySelector('.el-table__body') }
}

afterEach(() => {
  if (root) tableScroll.unmounted(root)
  root?.remove()
  root = null
  resizeObserver = null
  vi.unstubAllGlobals()
})

describe('v-table-scroll', () => {
  it('leaves a table without overflow out of the tab order', () => {
    vi.stubGlobal('ResizeObserver', TestResizeObserver)
    const table = makeTable()

    tableScroll.mounted(table.root, { value: 'Project list' })

    expect(table.wrap.hasAttribute('tabindex')).toBe(false)
    expect(table.wrap.hasAttribute('role')).toBe(false)
    expect(table.root.classList.contains('table-scroll-overflow-x')).toBe(false)
    expect(table.root.classList.contains('table-scroll-overflow-y')).toBe(false)
  })

  it('names and focuses a horizontally overflowing table and updates its locale label', () => {
    vi.stubGlobal('ResizeObserver', TestResizeObserver)
    const table = makeTable({ scrollWidth: 640 })

    tableScroll.mounted(table.root, { value: '项目列表' })
    expect(table.wrap.getAttribute('tabindex')).toBe('0')
    expect(table.wrap.getAttribute('role')).toBe('region')
    expect(table.wrap.getAttribute('aria-label')).toBe('项目列表')
    expect(table.root.classList.contains('table-scroll-overflow-x')).toBe(true)

    tableScroll.updated(table.root, { value: 'Project list' })
    expect(table.wrap.getAttribute('aria-label')).toBe('Project list')
    expect(resizeObserver.targets.has(table.root)).toBe(true)
    expect(resizeObserver.targets.has(table.wrap)).toBe(true)
    expect(resizeObserver.targets.has(table.body)).toBe(true)
  })

  it('adds a keyboard entry point for vertical overflow and cleans observer state on unmount', () => {
    vi.stubGlobal('ResizeObserver', TestResizeObserver)
    const table = makeTable({ clientHeight: 120, scrollHeight: 260 })

    tableScroll.mounted(table.root, { value: 'Run history' })
    expect(table.wrap.getAttribute('tabindex')).toBe('0')
    expect(table.root.classList.contains('table-scroll-overflow-y')).toBe(true)

    tableScroll.unmounted(table.root)
    expect(resizeObserver.disconnected).toBe(true)
    expect(table.wrap.hasAttribute('tabindex')).toBe(false)
    expect(table.root.classList.contains('table-scroll-overflow-y')).toBe(false)
  })

  it('updates the tab order as the container shrinks, expands or hides the table', () => {
    vi.stubGlobal('ResizeObserver', TestResizeObserver)
    const { wrap } = makeTable()
    tableScroll.mounted(root, { value: 'Versions' })
    for (const width of [160, 0, 180, 320]) {
      Object.defineProperty(wrap, 'clientWidth', { value: width })
      resizeObserver.callback()
      const overflows = width > 0 && width < 320
      expect(wrap.hasAttribute('tabindex')).toBe(overflows)
      expect(wrap.hasAttribute('aria-label')).toBe(overflows)
      expect(root.classList.contains('table-scroll-overflow-x')).toBe(overflows)
    }
  })

  it('tracks replacement rows and detaches obsolete scroll regions', async () => {
    vi.stubGlobal('ResizeObserver', TestResizeObserver)
    const { wrap, body } = makeTable({ scrollWidth: 650 })
    tableScroll.mounted(root, { value: 'Versions' })
    const newBody = body.cloneNode()
    body.replaceWith(newBody)
    await Promise.resolve()
    expect(resizeObserver.targets).toEqual(new Set([root, wrap, newBody]))
    const replacement = wrap.cloneNode(true)
    Object.defineProperties(replacement, {
      clientWidth: { value: 310 }, clientHeight: { value: 100 }, scrollHeight: { value: 160 }
    })
    wrap.replaceWith(replacement)
    await Promise.resolve()
    expect(wrap.hasAttribute('tabindex')).toBe(false)
    expect(resizeObserver.targets.has(wrap)).toBe(false)
    expect(replacement.getAttribute('aria-label')).toBe('Versions')
    expect(root.classList.contains('table-scroll-overflow-x')).toBe(false)
    expect(root.classList.contains('table-scroll-overflow-y')).toBe(true)
    replacement.remove()
    await Promise.resolve()
    expect(resizeObserver.targets).toEqual(new Set([root]))
    expect(root.classList.contains('table-scroll-overflow-y')).toBe(false)
  })
})
