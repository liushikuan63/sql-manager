import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'

/**
 * One refresh owns a list snapshot and a bounded set of progress reads.
 * A changed query invalidates that owner immediately; its replacement waits for
 * the existing reads to settle, so manual, WebSocket and timer triggers cannot pile up.
 */
export function useTaskMonitor({ getQuery, fetchList, fetchProgress, onIdentityChange,
  progressLimit = 20, progressConcurrency = 4, staleAfterMs = 60000 }) {
  const tasks = ref([])
  const total = ref(0)
  const loading = ref(false)
  const lastSuccessfulAt = ref(null)
  const refreshFailed = ref(false)
  const progressFailedCount = ref(0)
  const now = ref(Date.now())
  const isStale = computed(() => lastSuccessfulAt.value != null
    && now.value - lastSuccessfulAt.value >= staleAfterMs)
  let disposed = false
  let mounted = false
  let generation = 0
  let inFlight = null
  let refreshAgain = false
  let scheduled = false
  let progressOffset = 0
  let clockTimer = null

  const queryKey = () => JSON.stringify(getQuery())

  async function refreshProgress(isCurrent) {
    const active = tasks.value.filter(row => [2, 7, 8].includes(row.status))
    if (!active.length) return
    const count = Math.min(progressLimit, active.length)
    const selected = Array.from({ length: count }, (_value, index) =>
      active[(progressOffset + index) % active.length])
    progressOffset = (progressOffset + count) % active.length
    let next = 0
    const fields = ['status', 'totalRows', 'migratedRows', 'speed', 'estimatedRemainingSec',
      'currentBatch', 'lastPkValue', 'checkpointTime', 'errorRows', 'lastError', 'failureCode', 'failureArgs']
    await Promise.all(Array.from({ length: Math.min(progressConcurrency, count) }, async () => {
      while (isCurrent() && next < selected.length) {
        const row = selected[next++]
        try {
          const progress = await fetchProgress(row.id)
          if (!isCurrent()) return
          for (const field of fields) {
            if (Object.prototype.hasOwnProperty.call(progress, field)) row[field] = progress[field]
          }
        } catch {
          if (isCurrent()) progressFailedCount.value++
        }
      }
    }))
  }

  async function runRefresh() {
    do {
      refreshAgain = false
      const currentGeneration = generation
      const query = { ...getQuery() }
      const key = JSON.stringify(query)
      const isCurrent = () => !disposed && currentGeneration === generation && key === queryKey()
      loading.value = true
      try {
        const response = await fetchList(query)
        if (!isCurrent()) continue
        tasks.value = response.records || []
        total.value = response.total || 0
        lastSuccessfulAt.value = Date.now()
        now.value = Date.now()
        refreshFailed.value = false
        progressFailedCount.value = 0
        await refreshProgress(isCurrent)
      } catch {
        if (isCurrent()) refreshFailed.value = true
      } finally {
        if (isCurrent()) loading.value = false
      }
    } while (!disposed && refreshAgain)
  }

  function refresh({ force = false } = {}) {
    if (disposed) return Promise.resolve()
    if (inFlight) {
      if (force) refreshAgain = true
      return inFlight
    }
    inFlight = runRefresh().finally(() => { inFlight = null })
    return inFlight
  }

  watch(queryKey, () => {
    generation++
    progressOffset = 0
    tasks.value = []
    total.value = 0
    lastSuccessfulAt.value = null
    refreshFailed.value = false
    progressFailedCount.value = 0
    onIdentityChange?.()
    if (!mounted || disposed) return
    loading.value = true
    if (inFlight) refreshAgain = true
    // Coalesce a filter change plus its page reset in the same interaction.
    if (!scheduled) {
      scheduled = true
      queueMicrotask(() => {
        scheduled = false
        if (!disposed) refresh()
      })
    }
  }, { flush: 'sync' })

  onMounted(() => {
    mounted = true
    clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
  })
  onBeforeUnmount(() => {
    disposed = true
    generation++
    if (clockTimer) clearInterval(clockTimer)
  })

  return { tasks, total, loading, lastSuccessfulAt, refreshFailed, progressFailedCount, isStale, refresh }
}
