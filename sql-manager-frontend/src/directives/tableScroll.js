const tableStates = new WeakMap()

// Limit this to the table body. Expanded rows may contain other tables or dropdowns.
const bodyScrollbarSelector = ':scope > .el-table__inner-wrapper > .el-table__body-wrapper > .el-scrollbar > .el-scrollbar__wrap'

function clearWrap(wrap) {
  if (!wrap) return
  wrap.removeAttribute('tabindex')
  wrap.removeAttribute('role')
  wrap.removeAttribute('aria-label')
}

function updateTableScroll(root, state) {
  const { wrap } = state
  const visible = wrap && wrap.clientWidth > 0 && wrap.clientHeight > 0
  const horizontal = visible && wrap.scrollWidth > wrap.clientWidth + 1
  const vertical = visible && wrap.scrollHeight > wrap.clientHeight + 1

  root.classList.toggle('table-scroll-overflow-x', Boolean(horizontal))
  root.classList.toggle('table-scroll-overflow-y', Boolean(vertical))

  if (horizontal || vertical) {
    wrap.setAttribute('tabindex', '0')
    wrap.setAttribute('role', 'region')
    wrap.setAttribute('aria-label', state.label)
  } else {
    clearWrap(wrap)
  }
}

function observeTableScroll(root, state) {
  const wrap = root.querySelector(bodyScrollbarSelector)
  const body = wrap?.querySelector(':scope > .el-scrollbar__view > .el-table__body')
  if (state.wrap !== wrap) {
    clearWrap(state.wrap)
    if (state.wrap) state.resizeObserver?.unobserve(state.wrap)
    if (wrap) state.resizeObserver?.observe(wrap)
    state.wrap = wrap
  }
  if (state.body !== body) {
    if (state.body) state.resizeObserver?.unobserve(state.body)
    if (body) state.resizeObserver?.observe(body)
    state.body = body
  }
  updateTableScroll(root, state)
}

export default {
  mounted(root, binding) {
    const state = {
      label: String(binding.value || '').trim(),
      wrap: null,
      body: null,
      resizeObserver: typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(() => updateTableScroll(root, state)),
      mutationObserver: null
    }

    state.mutationObserver = new MutationObserver(() => observeTableScroll(root, state))
    state.mutationObserver.observe(root, { childList: true, characterData: true, subtree: true })
    state.resizeObserver?.observe(root)
    tableStates.set(root, state)
    observeTableScroll(root, state)
  },

  updated(root, binding) {
    const state = tableStates.get(root)
    if (!state) return
    state.label = String(binding.value || '').trim()
    observeTableScroll(root, state)
  },

  unmounted(root) {
    const state = tableStates.get(root)
    if (!state) return
    state.resizeObserver?.disconnect()
    state.mutationObserver?.disconnect()
    clearWrap(state.wrap)
    root.classList.remove('table-scroll-overflow-x', 'table-scroll-overflow-y')
    tableStates.delete(root)
  }
}
