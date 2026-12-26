import { emptyDraft, emptyFileDagConfig } from './flowDefinition'

// Unlike the example templates below, starters have no connection, relation or field guesses.
// Every call owns its graph so edits to a branch (or an earlier job) cannot leak to another.
export function buildFlowStart(id = 'union') {
  const draft = emptyDraft()
  if (id === 'linear') return draft
  if (!['union', 'join', 'route', 'fanout'].includes(id)) return null

  const source = n => ({ id: `source_${n}`, kind: 'JDBC_SOURCE', config: emptyFileDagConfig('JDBC_SOURCE') })
  const map = n => ({ id: `map_${n}`, kind: 'MAP', config: { mappings: [] } })
  const sink = n => ({ id: `sink_${n}`, kind: 'JDBC_SINK',
    config: { dataSourceId: null, schema: '', table: '', writeMode: 'INSERT', batchSize: draft.sink.batchSize } })
  const nodes = [source(1)]
  const edges = []
  const link = (source, target, targetPort = 'in', sourcePort = 'out') => {
    edges.push({ id: `edge_${edges.length + 1}`, source, sourcePort, target, targetPort })
  }
  if (id === 'union' || id === 'join') {
    const join = id === 'join'
    const merge = join
      ? { id: 'join_1', kind: 'JOIN', config: { ...emptyFileDagConfig('JOIN'), keys: [{ left: '', right: '' }] } }
      : { id: 'union_1', kind: 'UNION_ALL', config: {} }
    nodes.push(source(2), map(1), map(2), merge, sink(1))
    link('source_1', 'map_1')
    link('source_2', 'map_2')
    link('map_1', merge.id, join ? 'left' : 'in0')
    link('map_2', merge.id, join ? 'right' : 'in1')
    link(merge.id, 'sink_1')
  } else {
    const conditional = id === 'route'
    if (conditional) {
      nodes.push({ id: 'route_1', kind: 'ROUTE', config: {
        matchMode: 'FIRST_MATCH', defaultPort: 'default',
        cases: [{ port: 'case_0', predicate: { op: 'IS_NOT_NULL', field: '' } }]
      } })
      link('source_1', 'route_1')
    }
    nodes.push(map(1), map(2), sink(1), sink(2))
    if (conditional) {
      link('route_1', 'map_1', 'in', 'case_0')
      link('route_1', 'map_2', 'in', 'default')
    } else {
      link('source_1', 'map_1')
      link('source_1', 'map_2')
    }
    link('map_1', 'sink_1')
    link('map_2', 'sink_2')
  }
  draft.dag = { enabled: true, definition: { protocolVersion: 2, nodes, edges } }
  return draft
}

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
  },
  {
    id: 'file-jdbc-quality-reject',
    titleKey: 'dfDesign.jdbcRejectTitle',
    descKey: 'dfDesign.jdbcRejectDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('dfDesign.jdbcRejectName')
      draft.description = t('dfDesign.jdbcRejectDesc')
      draft.sourceKind = 'FILE_SOURCE'
      draft.fileSource = { assetId: '', format: 'CSV', fields: [{ name: 'id', type: 'INT64', nullable: true }] }
      draft.chain = {
        enabled: true,
        steps: [{
          id: 'quality_guard', kind: 'ASSERT',
          config: { predicate: { op: 'IS_NOT_NULL', field: 'id' }, quality: { action: 'REJECT' } }
        }]
      }
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = { ...draft.sink, table: 'accepted_rows', writeMode: 'INSERT' }
      return draft
    }
  },
  {
    id: 'jdbc-upsert-watermark',
    titleKey: 'jobs.templates.jdbcUpsertTitle',
    descKey: 'jobs.templates.jdbcUpsertDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.jdbcUpsertName')
      draft.description = t('jobs.templates.jdbcUpsertDesc')
      draft.sourceKind = 'JDBC_SOURCE'
      draft.source = {
        ...draft.source,
        schema: 'public',
        // A new event advances the cursor even when it updates an existing order.
        table: 'order_changes',
        watermarkMode: 'APPEND_ONLY',
        watermarkColumns: ['change_seq']
      }
      draft.chain = {
        enabled: true,
        steps: [
          {
            id: 'map_upsert',
            kind: 'MAP',
            config: {
              mappings: [
                { source: 'order_id', target: 'order_id' },
                { source: 'status', target: 'status' },
                { source: 'updated_at', target: 'updated_at' }
              ]
            }
          }
        ]
      }
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = {
        ...draft.sink,
        schema: 'dw',
        table: 'dwd_orders',
        writeMode: 'UPSERT',
        batchSize: 500
      }
      return draft
    }
  },
  {
    id: 'jdbc-delete-marked',
    titleKey: 'jobs.templates.jdbcDeleteMarkedTitle',
    descKey: 'jobs.templates.jdbcDeleteMarkedDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.jdbcDeleteMarkedName')
      draft.description = t('jobs.templates.jdbcDeleteMarkedDesc')
      draft.sourceKind = 'JDBC_SOURCE'
      draft.source = {
        ...draft.source,
        schema: 'public',
        table: 'customer_delete_batch',
        deleteFlagColumn: 'is_deleted'
      }
      draft.chain = {
        enabled: true,
        steps: [
          {
            // Selecting a real source resets its WHERE. Keep this guard in the chain:
            // unmarked rows would otherwise reach DELETE_MARKED as ordinary inserts.
            id: 'filter_deleted',
            kind: 'FILTER',
            config: { predicate: { op: 'EQ', field: 'is_deleted', value: true } }
          },
          {
            id: 'map_delete_marked',
            kind: 'MAP',
            config: { mappings: [{ source: 'id', target: 'id' }] }
          }
        ]
      }
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = {
        ...draft.sink,
        schema: 'dw',
        table: 'dim_customers',
        writeMode: 'DELETE_MARKED',
        batchSize: 500
      }
      return draft
    }
  },
  {
    id: 'clean-dedup-chain',
    titleKey: 'jobs.templates.cleanDedupTitle',
    descKey: 'jobs.templates.cleanDedupDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.cleanDedupName')
      draft.description = t('jobs.templates.cleanDedupDesc')
      draft.sourceKind = 'JDBC_SOURCE'
      draft.source = {
        ...draft.source,
        schema: 'public',
        table: 'raw_customers'
      }
      draft.chain = {
        enabled: true,
        steps: [
          { id: 'filter_1', kind: 'FILTER', config: { predicate: { op: 'NE', field: 'status', value: 'INVALID' } } },
          { id: 'string_1', kind: 'STRING', config: { fields: [{ name: 'email', action: 'TRIM' }] } },
          { id: 'dedup_1', kind: 'DEDUP', config: { keys: ['email'], keep: 'FIRST', maxRows: 10000, maxBufferBytes: 8388608 } }
        ]
      }
      draft.sinkKind = 'JDBC_SINK'
      draft.sink = {
        ...draft.sink,
        schema: 'dw',
        table: 'dwd_customers',
        writeMode: 'INSERT',
        batchSize: 500
      }
      return draft
    }
  },
  {
    id: 'file-dag-join',
    titleKey: 'jobs.templates.fileDagJoinTitle',
    descKey: 'jobs.templates.fileDagJoinDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.fileDagJoinName')
      draft.description = t('jobs.templates.fileDagJoinDesc')
      draft.sourceKind = 'FILE_SOURCE'
      draft.dag = {
        enabled: true,
        definition: {
          protocolVersion: 2,
          nodes: [
            {
              id: 'orders_csv',
              kind: 'FILE_SOURCE',
              config: {
                assetId: '',
                format: 'CSV',
                fields: [
                  { name: 'order_id', type: 'INT64', nullable: false },
                  { name: 'user_id', type: 'INT64', nullable: false }
                ]
              }
            },
            {
              id: 'users_csv',
              kind: 'FILE_SOURCE',
              config: {
                assetId: '',
                format: 'CSV',
                fields: [
                  { name: 'user_id', type: 'INT64', nullable: false },
                  { name: 'user_name', type: 'STRING', nullable: true, maxLength: 120 }
                ]
              }
            },
            {
              id: 'join_1',
              kind: 'JOIN',
              config: {
                type: 'LEFT',
                keys: [{ left: 'user_id', right: 'user_id' }],
                project: [{ right: 'user_name', as: 'user_name' }],
                maxOutputRows: 10000,
                maxBufferBytes: 8388608,
                maxFanoutPerKey: 100
              }
            },
            {
              id: 'sink_1',
              kind: 'JDBC_SINK',
              config: {
                dataSourceId: null,
                schema: 'dw',
                table: 'dwd_order_users',
                writeMode: 'INSERT',
                batchSize: 500
              }
            }
          ],
          edges: [
            { id: 'edge_1', source: 'orders_csv', sourcePort: 'out', target: 'join_1', targetPort: 'left' },
            { id: 'edge_2', source: 'users_csv', sourcePort: 'out', target: 'join_1', targetPort: 'right' },
            { id: 'edge_3', source: 'join_1', sourcePort: 'out', target: 'sink_1', targetPort: 'in' }
          ]
        }
      }
      return draft
    }
  },
  {
    id: 'route-outbound-dispatch',
    titleKey: 'jobs.templates.routeOutboundTitle',
    descKey: 'jobs.templates.routeOutboundDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.routeOutboundName')
      draft.description = t('jobs.templates.routeOutboundDesc')
      draft.sourceKind = 'FILE_SOURCE'
      draft.dag = {
        enabled: true,
        definition: {
          protocolVersion: 2,
          nodes: [
            {
              id: 'events_csv',
              kind: 'FILE_SOURCE',
              config: {
                assetId: '',
                format: 'CSV',
                fields: [
                  { name: 'tier', type: 'STRING', nullable: false, maxLength: 32 },
                  { name: 'amount', type: 'INT64', nullable: false }
                ]
              }
            },
            {
              id: 'route_1',
              kind: 'ROUTE',
              config: {
                matchMode: 'FIRST_MATCH',
                defaultPort: 'default',
                cases: [
                  { port: 'case_0', label: 'VIP', predicate: { op: 'EQ', field: 'tier', value: 'VIP' } },
                  { port: 'case_1', label: 'HIGH', predicate: { op: 'GT', field: 'amount', value: 100 } }
                ]
              }
            },
            {
              id: 'kafka_vip',
              kind: 'KAFKA_SINK',
              config: {
                bootstrapServers: 'https://kafka-rest.example.com',
                topic: 'orders.vip',
                keyField: 'tier',
                acks: 'all',
                batchSize: 100,
                timeoutSeconds: 30,
                format: 'JSON'
              }
            },
            {
              id: 'rabbit_high',
              kind: 'RABBITMQ_SINK',
              config: {
                host: 'https://rabbitmq.example.com:15671',
                virtualHost: '/',
                exchange: 'orders.high',
                routingKey: 'high',
                timeoutSeconds: 30
              }
            },
            {
              id: 'http_default',
              kind: 'HTTP_SINK',
              config: {
                url: 'https://hooks.example.com/orders',
                method: 'POST',
                batchSize: 50,
                timeoutSeconds: 30,
                retryCount: 2,
                headers: {}
              }
            }
          ],
          edges: [
            { id: 'e0', source: 'events_csv', sourcePort: 'out', target: 'route_1', targetPort: 'in' },
            { id: 'e1', source: 'route_1', sourcePort: 'case_0', target: 'kafka_vip', targetPort: 'in' },
            { id: 'e2', source: 'route_1', sourcePort: 'case_1', target: 'rabbit_high', targetPort: 'in' },
            { id: 'e3', source: 'route_1', sourcePort: 'default', target: 'http_default', targetPort: 'in' }
          ]
        }
      }
      return draft
    }
  },
  {
    id: 'jdbc-route-multi-sink',
    titleKey: 'jobs.templates.jdbcRouteMultiSinkTitle',
    descKey: 'jobs.templates.jdbcRouteMultiSinkDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.jdbcRouteMultiSinkName')
      draft.description = t('jobs.templates.jdbcRouteMultiSinkDesc')
      draft.sourceKind = 'JDBC_SOURCE'
      draft.dag = {
        enabled: true,
        definition: {
          protocolVersion: 2,
          nodes: [
            {
              id: 'orders_db',
              kind: 'JDBC_SOURCE',
              config: {
                dataSourceId: null,
                schema: 'public',
                table: 'orders',
                whereCondition: 'status = 1'
              }
            },
            {
              id: 'route_orders',
              kind: 'ROUTE',
              config: {
                matchMode: 'FIRST_MATCH',
                defaultPort: 'default',
                cases: [
                  { port: 'case_0', label: 'VIP', predicate: { op: 'GE', field: 'amount', value: 1000 } }
                ]
              }
            },
            {
              id: 'sink_vip_kafka',
              kind: 'KAFKA_SINK',
              config: {
                bootstrapServers: 'https://kafka-rest.example.com',
                topic: 'orders.vip',
                keyField: 'order_id',
                acks: 'all',
                batchSize: 100,
                timeoutSeconds: 30,
                format: 'JSON'
              }
            },
            {
              id: 'sink_dw_jdbc',
              kind: 'JDBC_SINK',
              config: {
                dataSourceId: null,
                schema: 'dw',
                table: 'dwd_orders',
                writeMode: 'INSERT',
                batchSize: 500
              }
            }
          ],
          edges: [
            { id: 'e_src', source: 'orders_db', sourcePort: 'out', target: 'route_orders', targetPort: 'in' },
            { id: 'e_vip', source: 'route_orders', sourcePort: 'case_0', target: 'sink_vip_kafka', targetPort: 'in' },
            { id: 'e_dw', source: 'route_orders', sourcePort: 'default', target: 'sink_dw_jdbc', targetPort: 'in' }
          ]
        }
      }
      return draft
    }
  },
  {
    id: 'http-route-file-db',
    titleKey: 'jobs.templates.httpRouteFileDbTitle',
    descKey: 'jobs.templates.httpRouteFileDbDesc',
    build(t) {
      const draft = emptyDraft()
      draft.name = t('jobs.templates.httpRouteFileDbName')
      draft.description = t('jobs.templates.httpRouteFileDbDesc')
      draft.sourceKind = 'HTTP_SOURCE'
      draft.dag = {
        enabled: true,
        definition: {
          protocolVersion: 2,
          nodes: [
            {
              id: 'api_orders',
              kind: 'HTTP_SOURCE',
              config: {
                url: 'https://api.example.com/v1/orders',
                format: 'JSON_ARRAY',
                maxBytes: 67108864,
                maxPages: 1,
                fields: [
                  { name: 'id', type: 'INT64', nullable: false },
                  { name: 'region', type: 'STRING', nullable: false, maxLength: 32 },
                  { name: 'amount', type: 'INT64', nullable: false }
                ]
              }
            },
            {
              id: 'route_region',
              kind: 'ROUTE',
              config: {
                matchMode: 'FIRST_MATCH',
                defaultPort: 'default',
                cases: [
                  { port: 'case_0', label: 'EXPORT_XLSX', predicate: { op: 'GE', field: 'amount', value: 500 } }
                ]
              }
            },
            {
              id: 'export_xlsx',
              kind: 'FILE_SINK',
              config: {
                format: 'XLSX',
                maxRows: 50000,
                timeoutSeconds: 120,
                maxValueBytes: 65536,
                maxBytes: 16777216
              }
            },
            {
              id: 'archive_db',
              kind: 'JDBC_SINK',
              config: {
                dataSourceId: null,
                schema: 'public',
                table: 'ods_api_orders',
                writeMode: 'INSERT',
                batchSize: 200
              }
            }
          ],
          edges: [
            { id: 'e_api', source: 'api_orders', sourcePort: 'out', target: 'route_region', targetPort: 'in' },
            { id: 'e_xlsx', source: 'route_region', sourcePort: 'case_0', target: 'export_xlsx', targetPort: 'in' },
            { id: 'e_db', source: 'route_region', sourcePort: 'default', target: 'archive_db', targetPort: 'in' }
          ]
        }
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
