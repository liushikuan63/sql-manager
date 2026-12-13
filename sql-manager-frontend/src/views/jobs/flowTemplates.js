import { emptyDraft } from './flowDefinition'

const TEMPLATES = [
  {
    id: 'jdbc-sync',
    titleKey: 'jobs.templates.jdbcSyncTitle',
    descKey: 'jobs.templates.jdbcSyncDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.jdbcSyncName')
      draft.description = t('jobs.templates.jdbcSyncDesc')
      draft.sourceKind = 'JDBC_SOURCE'
      draft.source = {
        ...draft.source,
        schema: 'public',
        table: 'orders',
        whereCondition: 'status = 1'
      }
      draft.mappings = [
        { source: 'id', target: 'order_id' },
        { source: 'customer_name', target: 'customer_name' },
        { source: 'amount', target: 'total_amount' }
      ]
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = {
        ...draft.sink,
        schema: 'dw',
        table: 'dwd_orders',
        writeMode: 'INSERT',
        batchSize: 500
      }
      return draft
    }
  },
  {
    id: 'http-to-db',
    titleKey: 'jobs.templates.httpToDbTitle',
    descKey: 'jobs.templates.httpToDbDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.httpToDbName')
      draft.description = t('jobs.templates.httpToDbDesc')
      draft.sourceKind = 'HTTP_SOURCE'
      draft.httpSource = {
        url: 'https://api.example.com/v1/orders',
        format: 'JSON_ARRAY',
        maxBytes: 67108864,
        fields: [
          { name: 'id', type: 'INT64', nullable: false },
          { name: 'title', type: 'STRING', nullable: true, maxLength: 255 }
        ]
      }
      draft.mappings = [
        { source: 'id', target: 'id' },
        { source: 'title', target: 'title' }
      ]
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = {
        ...draft.sink,
        schema: 'public',
        table: 'ods_api_orders',
        writeMode: 'INSERT',
        batchSize: 200
      }
      return draft
    }
  },
  {
    id: 'csv-to-db',
    titleKey: 'jobs.templates.csvToDbTitle',
    descKey: 'jobs.templates.csvToDbDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.csvToDbName')
      draft.description = t('jobs.templates.csvToDbDesc')
      draft.sourceKind = 'FILE_SOURCE'
      draft.fileSource = {
        assetId: '',
        format: 'CSV',
        fields: [
          { name: 'user_id', type: 'INT64', nullable: false },
          { name: 'email', type: 'STRING', nullable: false, maxLength: 255 }
        ]
      }
      draft.mappings = [
        { source: 'user_id', target: 'user_id' },
        { source: 'email', target: 'email' }
      ]
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = {
        ...draft.sink,
        schema: 'public',
        table: 'ods_users',
        writeMode: 'INSERT',
        batchSize: 200
      }
      return draft
    }
  }
]

export function listFlowTemplates(t) {
  return TEMPLATES.map(item => ({
    id: item.id,
    title: t(item.titleKey),
    description: t(item.descKey)
  }))
}

export function buildFlowTemplate(templateId, t) {
  const item = TEMPLATES.find(entry => entry.id === templateId)
  return item ? item.build(t) : null
}
