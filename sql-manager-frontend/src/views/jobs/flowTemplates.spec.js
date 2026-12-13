import { describe, expect, it } from 'vitest'
import { buildFlowTemplate, listFlowTemplates } from './flowTemplates'
import { draftPayload } from './flowDefinition'

const identityT = key => key

describe('flowTemplates', () => {
  it('lists all built-in templates with id, title, and description', () => {
    const templates = listFlowTemplates(identityT)
    expect(templates.map(item => item.id)).toEqual(['jdbc-sync', 'http-to-db', 'csv-to-db'])
    for (const item of templates) {
      expect(item.title).toBeTruthy()
      expect(item.description).toBeTruthy()
    }
  })

  it('builds valid drafts serializable by draftPayload', () => {
    for (const item of listFlowTemplates(identityT)) {
      const draft = buildFlowTemplate(item.id, identityT)
      expect(draft).not.toBeNull()
      const payload = draftPayload(draft)
      expect(payload.name).toBeTruthy()
      expect(payload.definition).toBeTruthy()
      expect(Array.isArray(payload.definition.nodes)).toBe(true)
      expect(payload.definition.nodes.length).toBeGreaterThanOrEqual(2)
    }
    expect(buildFlowTemplate('non-existent', identityT)).toBeNull()
  })
})
