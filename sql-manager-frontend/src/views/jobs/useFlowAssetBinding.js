import { computed, ref } from 'vue'
import { etlAssetApi } from '@/api/etlAsset'
import { getFlowVersions } from '@/api/etl'
import { errorStatus, idempotencyKey } from './flowDefinition'

const positive = value => Number.isSafeInteger(value) && value > 0
const published = asset => typeof asset?.assetId === 'string' && !!asset.assetId.trim() && typeof asset.name === 'string'
  && !!asset.name.trim() && positive(asset.currentVersionNo) && asset.lifecycleState === 'PUBLISHED'
const inScope = (asset, scope) => asset?.scopeType === scope.scopeType && asset.scopeId === scope.scopeId
const catalogFailure = error => errorStatus(error) === 403 ? 'dfDesign.assetForbidden' : 'dfDesign.catalogFailed'

async function authorizedScope(flow) {
  // Only an unsaved job has no server-owned scope. Global catalog access itself still requires ADMIN.
  if (flow == null) return { flowId: null, scopeType: 'GLOBAL', scopeId: 0 }
  if (!flow.id) throw new Error('Missing flow ID')
  const scope = await etlAssetApi.getFlowScope(flow.id)
  if (scope?.flowId !== flow.id || !(scope.scopeType === 'PROJECT' && positive(scope.scopeId)
    || scope.scopeType === 'GLOBAL' && scope.scopeId === 0)) throw new Error('Invalid flow asset scope')
  return { flowId: flow.id, scopeType: scope.scopeType, scopeId: scope.scopeId }
}

function catalogRows(result, scope) {
  if (result?.scopeType !== scope.scopeType || ('scopeId' in result && result.scopeId !== scope.scopeId)
    || !Array.isArray(result.items)) throw new Error('Invalid scoped catalog')
  return result.items.filter(item => published(item) && inScope(item, scope))
}

// Keep the ID in the saved draft. Labels alone cannot distinguish two assets or survive a rename.
function taggedDescription(description, { assetId, name, currentVersionNo }) {
  const prefix = `[asset:${assetId}|`
  const label = `${name.replace(/[[\]]/g, ' ')}@v${currentVersionNo}]`
  const tag = prefix + label
  const start = description.indexOf(prefix)
  const end = description.indexOf(']', start + prefix.length)
  if (start >= 0 && end >= 0) return description.slice(0, start) + tag + description.slice(end + 1)
  const legacy = `[asset:${label}`
  if (description.includes(legacy)) return description.replace(legacy, () => tag)
  return description ? `${description} ${tag}` : tag
}

async function bindingTarget(flow) {
  if (!flow) return null
  if (positive(flow.latestVersionNo)) return flow.latestVersionNo
  // Flow detail does not always carry a published version. Never use a selected history page
  // or silently treat a failed version lookup as an unpublished flow.
  const page = await getFlowVersions(flow.id, { page: 1, pageSize: 20 })
  if (page?.total === 0 && Array.isArray(page.records) && !page.records.length) return null
  if (!positive(page?.total) || !Array.isArray(page.records) || !page.records.length
    || page.records.some(row => row?.flowId !== flow.id || !positive(row.versionNo))) throw new Error('Invalid flow versions')
  return Math.max(...page.records.map(row => row.versionNo))
}

function replacement(snapshot, flowId, version, asset) {
  // PUT is a full replacement. Never infer an empty set from a missing or partial read.
  if (snapshot?.flowId !== flowId || snapshot.flowVersionNo !== version || !Array.isArray(snapshot.refs)
    || !Number.isSafeInteger(snapshot.headRevision) || snapshot.headRevision < 0
    || (!snapshot.headRevision && snapshot.refs.length)) throw new Error('Invalid asset reference head')
  const slots = new Set()
  const refs = snapshot.refs.map(({ refSlot, assetId, mode, versionNo }) => {
    if (!refSlot?.trim() || slots.has(refSlot) || !assetId || !['IMMUTABLE', 'LATEST'].includes(mode)
      || (mode === 'IMMUTABLE' && !positive(versionNo))) throw new Error('Invalid asset reference')
    slots.add(refSlot)
    return { refSlot, assetId, mode, versionNo }
  })
  const match = refs.find(ref => ref.assetId === asset.assetId)
  if (match && (match.mode === 'LATEST' || match.versionNo === asset.currentVersionNo)) return null
  const refSlot = `asset:${asset.assetId}`
  if (match || slots.has(refSlot)) throw Object.assign(new Error('Conflicting asset reference'), { code: 409 })
  refs.push({ refSlot, assetId: asset.assetId, mode: 'IMMUTABLE', versionNo: asset.currentVersionNo })
  return { refs, expectedHeadRevision: snapshot.headRevision }
}

export function useFlowAssetBinding({ flow, form, editorLocked, currentScope, noticeMessage }) {
  const assetCatalogVisible = ref(false)
  const assetCatalogLoading = ref(false)
  const assetCatalogItems = ref([])
  const catalogError = ref('')
  const assetTarget = ref(null)
  const bindingId = ref('')
  // A later save or publish replaces the notice; its status must not inherit a binding error.
  const failedAssetId = computed(() => noticeMessage.value?.failedAssetId ?? '')
  let request = 0
  let pending = null
  let catalogScope = null

  function clearCatalog(errorKey = '') {
    catalogScope = null
    assetCatalogItems.value = []
    assetTarget.value = null
    catalogError.value = errorKey
    if (failedAssetId.value) noticeMessage.value = null
  }

  function resetAssetCatalog() {
    request++
    assetCatalogVisible.value = assetCatalogLoading.value = false
    clearCatalog()
    bindingId.value = ''
    pending = null
  }

  async function openAssetCatalog() {
    if (editorLocked.value || assetCatalogLoading.value) return
    const scope = currentScope()
    const seq = ++request
    const current = () => scope() && seq === request
    assetCatalogVisible.value = assetCatalogLoading.value = true
    clearCatalog()
    try {
      const access = await authorizedScope(flow.value)
      if (!current()) return
      const params = { scopeType: access.scopeType }
      if (access.scopeType === 'PROJECT') params.scopeId = access.scopeId
      const [result, version] = await Promise.all([etlAssetApi.catalog(params), bindingTarget(flow.value)])
      if (!current()) return
      assetCatalogItems.value = catalogRows(result, access)
      assetTarget.value = version
      catalogScope = access
    } catch (error) {
      if (current()) clearCatalog(catalogFailure(error))
    } finally {
      if (current()) assetCatalogLoading.value = false
    }
  }

  async function applyAssetToFlow(selected) {
    if (!assetCatalogVisible.value || assetCatalogLoading.value || catalogError.value || editorLocked.value
      || !catalogScope || !published(selected) || !inScope(selected, catalogScope)) return
    const asset = assetCatalogItems.value.find(item => item.assetId === selected.assetId && item.currentVersionNo === selected.currentVersionNo)
    if (!asset || !published(asset) || !inScope(asset, catalogScope)) return
    const scope = currentScope()
    if (!scope()) return
    const seq = ++request
    const current = () => scope() && seq === request
    const { flowId } = catalogScope
    const version = assetTarget.value
    const params = { name: asset.name, version }
    noticeMessage.value = null
    bindingId.value = asset.assetId
    try {
      // A job can change ownership while the drawer is open, including between two attempts.
      let access
      try {
        access = await authorizedScope(flow.value)
      } catch (error) {
        if (current()) clearCatalog(catalogFailure(error))
        return
      }
      if (!current()) return
      if (access.flowId !== flowId || !inScope(access, catalogScope)) {
        clearCatalog('dfDesign.scopeChanged')
        return
      }
      const description = taggedDescription(form.description, asset)
      if (description.length > 2000) {
        noticeMessage.value = { key: 'dfDesign.descriptionFull', params, failedAssetId: asset.assetId }
        return
      }
      form.description = description
      if (!version) {
        noticeMessage.value = { key: 'dfDesign.assetDraft', params }
        assetCatalogVisible.value = false
        return
      }
      // Every retry re-reads first: a lost reply may have committed the original operation.
      const snapshot = await etlAssetApi.getFlowVersionRefs(flowId, version)
      if (!current()) return
      const body = replacement(snapshot, flowId, version, asset)
      if (body) {
        const fingerprint = JSON.stringify([access, version, body])
        if (pending?.fingerprint !== fingerprint) pending = { fingerprint, key: idempotencyKey() }
        const result = await etlAssetApi.setFlowVersionRefs(flowId, version, body, pending.key)
        if (!current()) return
        if (result?.flowId !== flowId || result.flowVersionNo !== version || result.refCount !== body.refs.length
          || result.revision !== body.expectedHeadRevision + 1) throw new Error('Unconfirmed asset binding')
      }
      pending = null
      noticeMessage.value = { key: 'dfDesign.assetBound', params }
      assetCatalogVisible.value = false
    } catch (error) {
      if (!current()) return
      const status = errorStatus(error)
      const key = status === 409 ? 'dfDesign.assetConflict' : status === 403 ? 'dfDesign.bindForbidden' : 'dfDesign.bindFailed'
      noticeMessage.value = { key, params, failedAssetId: asset.assetId }
    } finally {
      if (current()) bindingId.value = ''
    }
  }

  return { assetCatalogVisible, assetCatalogLoading, assetCatalogItems, catalogError, bindingId, failedAssetId,
    assetTarget, openAssetCatalog, applyAssetToFlow, resetAssetCatalog }
}
