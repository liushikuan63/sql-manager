// Keep the snapshot entirely in memory. It must never invoke the query/export APIs.
export function columnKey(column) {
  return column.key ?? column.label
}

export function cellValue(row, column) {
  const key = columnKey(column)
  return Object.prototype.hasOwnProperty.call(row, key) ? row[key] : null
}

function csvField(value) {
  // Match WorkbenchResult.appendField: NULL is bare, empty text is quoted.
  if (value == null) return ''
  const text = String(value)
  return !text.length || /[",\n\r]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text
}

export function snapshotExport(result, format) {
  const { columns, rows, rowCount, maxRows, truncated } = result
  const keys = columns.map(columnKey)
  if (!columns.length || new Set(keys).size !== keys.length || rowCount !== rows.length ||
      !Number.isInteger(maxRows) || maxRows < rowCount || typeof truncated !== 'boolean') {
    throw new Error('INCOMPLETE_WORKBENCH_SNAPSHOT')
  }
  const json = format === 'JSON'
  const content = json
    ? JSON.stringify(rows.map(row => Object.fromEntries(columns.map(col => [columnKey(col), cellValue(row, col)]))), null, 2)
    : [columns.map(col => csvField(col.label)).join(','),
        ...rows.map(row => columns.map(col => csvField(cellValue(row, col))).join(','))].join('\n') + '\n'
  return {
    format, rowCount, maxRows, truncated, columns, content,
    contentType: json ? 'application/json;charset=UTF-8' : 'text/csv;charset=UTF-8',
    fileName: `workbench-snapshot${truncated ? '-truncated' : ''}.${format.toLowerCase()}`
  }
}

export function downloadExport(payload) {
  if (typeof payload?.content !== 'string' || !payload.content.length || typeof payload.truncated !== 'boolean' ||
      !Number.isInteger(payload.rowCount) || payload.rowCount < 0 || !Number.isInteger(payload.maxRows) ||
      payload.maxRows <= 0 || payload.rowCount > payload.maxRows || (payload.truncated && payload.rowCount !== payload.maxRows)) {
    throw new Error('INCOMPLETE_WORKBENCH_EXPORT')
  }
  const blob = new Blob([payload.content], { type: payload.contentType })
  const url = URL.createObjectURL(blob)
  try {
    const link = document.createElement('a')
    link.href = url
    link.download = payload.fileName
    link.click()
  } finally {
    URL.revokeObjectURL(url)
  }
}
