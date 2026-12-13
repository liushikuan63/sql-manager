import { describe, expect, it } from 'vitest'
import router from '@/router'
import * as workbenchApi from '@/api/workbench'

describe('P4 SQL Workbench & Schema Governance wiring', () => {
  it('registers /workbench and /schema-governance routes', () => {
    const paths = router.getRoutes().map(r => r.path)
    expect(paths).toContain('/workbench')
    expect(paths).toContain('/schema-governance')
  })

  it('exports all workbench and schema governance API functions', () => {
    expect(typeof workbenchApi.executeWorkbenchSql).toBe('function')
    expect(typeof workbenchApi.exportWorkbenchSql).toBe('function')
    expect(typeof workbenchApi.listWorkbenchHistory).toBe('function')
    expect(typeof workbenchApi.listWorkbenchSnippets).toBe('function')
    expect(typeof workbenchApi.saveWorkbenchSnippet).toBe('function')
    expect(typeof workbenchApi.deleteWorkbenchSnippet).toBe('function')
    expect(typeof workbenchApi.convertWorkbenchSqlToEtlDraft).toBe('function')
    expect(typeof workbenchApi.runSchemaDiff).toBe('function')
    expect(typeof workbenchApi.getSchemaDictionary).toBe('function')
    expect(typeof workbenchApi.getSchemaErGraph).toBe('function')
  })
})
