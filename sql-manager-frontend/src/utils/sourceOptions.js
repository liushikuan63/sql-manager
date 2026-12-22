import { getSourceList } from '@/api/datasource'

// Selects that filter locally need every page. The designer has a separate remote search.
export async function loadSourceOptions({ silent = false, current = () => true } = {}) {
  const options = new Map()
  const size = 100
  let total = null
  let pages = 1
  for (let page = 1; page <= pages && current(); page++) {
    const params = { page, size }
    const res = silent ? await getSourceList(params, { silent }) : await getSourceList(params)
    if (!current()) return []
    const payload = res?.data ?? res
    const rows = Array.isArray(payload) ? payload : payload?.records
    if (!Array.isArray(rows)) throw new Error('Invalid data source list')
    if (page === 1 && payload.total != null) {
      total = Number(payload.total)
      if (!Number.isSafeInteger(total) || total < 0) throw new Error('Invalid data source count')
      pages = Math.ceil(total / size)
    }
    const previous = options.size
    for (const row of rows) options.set(row.id, row)
    if (!rows.length || previous === options.size) break
  }
  // Even a deterministic sort can shift if the catalog changes during paging.
  if (total != null && options.size !== total) throw new Error('Incomplete data source list')
  return [...options.values()]
}
