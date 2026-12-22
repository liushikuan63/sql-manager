import { shallowRef } from 'vue'

// This allowlist is intentionally independent of titles, menu visibility and URL prefixes.
const pages = {
  Dashboard: [], DataSource: [], ProjectList: [], ProjectWizard: [], ProjectDetail: [], FlowList: [],
  FlowCreate: ['WORKFLOW'], FlowDesigner: ['WORKFLOW', 'DIAGNOSE'], RunMonitor: ['DIAGNOSE'],
  ScheduleList: ['DIAGNOSE'], ValidationStandalone: [], ValidationReport: [], TypeMapping: ['SCHEMA'],
  SqlWorkbench: ['SQL'], SchemaGovernance: ['SCHEMA'], AlertCenter: ['DIAGNOSE'], Observability: ['DIAGNOSE'],
  JdbcDriverManagement: [], SystemConfig: [], UserManagement: [], AssetList: [], SecretList: [], AuditLog: []
}
const adminOnly = ['JdbcDriverManagement', 'UserManagement', 'SecretList', 'AuditLog', 'Observability']
const operatorOnly = ['DataSource', 'ProjectWizard', 'FlowCreate']

export function aiTasks(route, role) {
  const page = route.name
  if (route.meta?.public || !Object.hasOwn(pages, page) || !['ADMIN', 'DBA', 'VIEWER'].includes(role)
    || (route.meta?.roles && !route.meta.roles.includes(role))
    || (adminOnly.includes(page) && role !== 'ADMIN')
    || (operatorOnly.includes(page) && role === 'VIEWER')) return []
  return ['HELP', ...pages[page].filter(task => task !== 'WORKFLOW' || role !== 'VIEWER')]
}

// No event queue: an open request must never survive logout or a route transition.
let launcher
export function connectAiAssistant(open) {
  launcher = open
  return () => { if (launcher === open) launcher = undefined }
}
export function openAiAssistant(task = 'HELP') {
  return launcher?.(task) ?? false
}

const registration = shallowRef(null)
export function registerAiPage(provider) {
  const handle = { provider }
  registration.value = handle
  return () => { if (registration.value === handle) registration.value = null }
}

// Never spread a business component's snapshot onto the wire. In particular, stamp
// can incorporate the entire unsaved editor; it is private even with context enabled.
export function captureAiPage(route) {
  const handle = registration.value
  let snapshot
  try {
    if (handle) {
      snapshot = handle.provider.snapshot()
      if (typeof snapshot?.stamp !== 'string' || !snapshot.stamp.trim()) return null
    } else {
      snapshot = {}
      if (route.name === 'ProjectDetail') snapshot.projectId = Number(route.params?.id)
    }
    const refs = {}
    for (const key of ['projectId', 'generation', 'revision', 'runId', 'flowId', 'dialect']) {
      const value = snapshot[key]
      if (value == null || value === '') continue
      if (['projectId', 'generation', 'revision'].includes(key)) {
        if (!Number.isSafeInteger(value) || value < 1) return null
      } else if (typeof value !== 'string' || value.length > 128 || !value.trim()) return null
      refs[key] = value
    }
    return { handle, stamp: snapshot.stamp, refs, canApply: snapshot.canApply !== false }
  } catch { return null }
}

export function sameAiPage(captured, route) {
  const now = captureAiPage(route)
  return !!captured && !!now && captured.handle === now.handle && captured.stamp === now.stamp
    && captured.canApply === now.canApply
    && JSON.stringify(captured.refs) === JSON.stringify(now.refs)
}
