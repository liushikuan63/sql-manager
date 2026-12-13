import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import i18n from '@/i18n'
import { useUserStore } from '@/stores/user'
import { parseEtlJson } from '@/utils/etlJson'
import * as etlApi from '@/api/etl'
import NodeSamplePreview from './NodeSamplePreview.vue'

vi.mock('@/api/etl', async () => {
  const actual = await vi.importActual('@/api/etl')
  return {
    ...actual,
    startFlowPreview: vi.fn(),
    getFlowPreview: vi.fn(),
    cancelFlowPreview: vi.fn()
  }
})

const FLOW_ID = '11111111-1111-4111-8111-111111111111'
const PREVIEW_ID = '22222222-2222-4222-8222-222222222222'

describe('NodeSamplePreview', () => {
  let wrapper = null

  beforeEach(() => {
    vi.useFakeTimers()
    localStorage.clear()
    localStorage.setItem('token', 'valid-operator-token')
    setActivePinia(createPinia())
    const user = useUserStore()
    user.setToken('valid-operator-token')
    user.setUserInfo({ id: 7, username: 'dba_user', role: 'DBA' }, 'valid-operator-token')
    i18n.global.locale.value = 'zh-CN'
    vi.clearAllMocks()
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    vi.useRealTimers()
  })

  function mountPreview(props = {}) {
    wrapper = mount(NodeSamplePreview, {
      props: {
        flowId: FLOW_ID,
        revision: 3,
        dirty: false,
        nodeId: 'filter_1',
        sourceKind: 'FILE_SOURCE',
        rejectBlocked: false,
        active: true,
        disabled: false,
        ...props
      },
      global: {
        plugins: [ElementPlus, i18n]
      }
    })
    return wrapper
  }

  it('renders exact INT64 and trailing-zero DECIMAL values, NULL and empty string badges, truncation, and node counters', async () => {
    const completedPayload = parseEtlJson(JSON.stringify({
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'filter_1',
      capabilityVersion: 'file-preview-v1',
      status: 'RUNNING',
      cleanupState: 'ACTIVE',
      failureCode: null,
      budgets: { maxReadRows: 200, maxSampleRows: 20, maxValueBytes: 16384, maxSampleTotalBytes: 131072, maxHttpPages: 2, timeoutSeconds: 10 },
      outputFields: [
        { name: 'id', type: 'INT64', nullable: false },
        { name: 'amount', type: 'DECIMAL', nullable: false, precision: 30, scale: 4 },
        { name: 'note', type: 'STRING', nullable: true, maxLength: 80 },
        { name: 'tag', type: 'STRING', nullable: false, maxLength: 40 }
      ],
      readRows: null,
      sampleRows: null,
      valueBytes: null,
      elapsedMillis: null,
      truncated: false,
      truncationReason: 'NONE',
      rows: null,
      nodeDiagnostics: null
    }))

    const settledPayload = parseEtlJson(`{
      "previewId": "${PREVIEW_ID}",
      "flowId": "${FLOW_ID}",
      "draftRevision": 3,
      "nodeId": "filter_1",
      "capabilityVersion": "file-preview-v1",
      "status": "SUCCEEDED",
      "cleanupState": "CLEANED",
      "failureCode": null,
      "budgets": {"maxReadRows":200,"maxSampleRows":2,"maxValueBytes":16384,"maxSampleTotalBytes":131072,"maxHttpPages":2,"timeoutSeconds":10},
      "outputFields": [
        {"name":"id","type":"INT64","nullable":false},
        {"name":"amount","type":"DECIMAL","nullable":false,"precision":30,"scale":4},
        {"name":"note","type":"STRING","nullable":true,"maxLength":80},
        {"name":"tag","type":"STRING","nullable":false,"maxLength":40}
      ],
      "readRows": 5,
      "sampleRows": 2,
      "valueBytes": 128,
      "elapsedMillis": 14,
      "truncated": true,
      "truncationReason": "SAMPLE_ROW_LIMIT",
      "rows": [
        {"id": 9223372036854775807, "amount": 12.3400, "note": null, "tag": ""},
        {"id": 9007199254740993, "amount": 0.0000, "note": "ok", "tag": "v1"}
      ],
      "nodeDiagnostics": {
        "version": 1,
        "nodes": [
          {"nodeId":"source","kind":"FILE_SOURCE","input":5,"output":5,"dropped":0,"rejected":0,"error":null},
          {"nodeId":"filter_1","kind":"FILTER","input":5,"output":2,"dropped":3,"rejected":0,"error":null}
        ],
        "events": [
          {"seq":1,"code":"SOURCE_READ_FAILED","nodeId":"source","ruleIndex":null,"fieldIndex":null,"elapsedMillis":14}
        ],
        "eventsTruncated": false
      }
    }`)

    etlApi.startFlowPreview.mockResolvedValueOnce(completedPayload)
    etlApi.getFlowPreview
      .mockResolvedValueOnce(completedPayload)
      .mockResolvedValueOnce(settledPayload)

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="preview-status"]').text()).toContain('预览运行中')

    vi.advanceTimersByTime(150)
    await flushPromises()
    expect(etlApi.getFlowPreview).toHaveBeenCalledTimes(1)

    vi.advanceTimersByTime(249)
    await flushPromises()
    expect(etlApi.getFlowPreview).toHaveBeenCalledTimes(1)

    vi.advanceTimersByTime(1)
    await flushPromises()
    expect(etlApi.getFlowPreview).toHaveBeenCalledTimes(2)

    const tableText = wrapper.get('[data-testid="preview-sample-table"]').text()
    expect(tableText).toContain('9223372036854775807')
    expect(tableText).toContain('9007199254740993')
    expect(tableText).toContain('12.3400')
    expect(tableText).toContain('0.0000')
    expect(wrapper.find('.preview-null-badge').text()).toBe('NULL')
    expect(wrapper.find('.preview-empty-badge').exists()).toBe(true)
    expect(wrapper.get('[data-testid="preview-truncation"]').text()).toContain('2')
    expect(wrapper.get('[data-testid="preview-node-counters"]').text()).toContain('filter_1')
    expect(wrapper.get('[data-testid="preview-node-counters"]').text()).toContain('来源读取失败')
    expect(wrapper.get('[data-testid="preview-node-counters"]').text()).toContain('14 毫秒')

    // Mark draft dirty -> stale banner appears and run button disables
    await wrapper.setProps({ dirty: true })
    expect(wrapper.find('[data-testid="preview-dirty-hint"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="preview-stale-banner"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="run-node-preview"]').attributes('disabled')).toBeDefined()
  })

  it('blocks invalid budget input, supports HTTP page budget only on HTTP_SOURCE, and cancels in-flight preview on node switch', async () => {
    let resolvePoll
    etlApi.startFlowPreview.mockResolvedValueOnce({
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'source',
      status: 'RUNNING',
      cleanupState: 'ACTIVE',
      outputFields: []
    })
    etlApi.getFlowPreview.mockImplementationOnce(() => new Promise(resolve => { resolvePoll = resolve }))
    etlApi.cancelFlowPreview.mockResolvedValue({ status: 'CANCELLED', cleanupState: 'CLEANED' })

    mountPreview({ sourceKind: 'HTTP_SOURCE', nodeId: 'source' })
    expect(wrapper.find('[data-testid="preview-max-http-pages"]').exists()).toBe(true)

    const sampleInput = wrapper.get('input[data-testid="preview-max-sample-rows"]')
    await sampleInput.setValue('101')
    expect(wrapper.find('[data-testid="preview-budget-error"]').attributes('role')).toBe('alert')
    expect(sampleInput.attributes('aria-invalid')).toBe('true')
    expect(sampleInput.attributes('aria-describedby')).toBe('preview-source-budget-error')
    expect(wrapper.get('[data-testid="preview-budget-error"]').attributes('id')).toBe('preview-source-budget-error')
    const maxReadInput = wrapper.get('input[data-testid="preview-max-read-rows"]')
    expect(maxReadInput.attributes('aria-invalid')).toBeUndefined()
    expect(maxReadInput.attributes('aria-describedby')).toBeUndefined()
    expect(wrapper.get('[data-testid="run-node-preview"]').attributes('disabled')).toBeDefined()

    await sampleInput.setValue('10')
    expect(wrapper.find('[data-testid="preview-budget-error"]').exists()).toBe(false)
    expect(sampleInput.attributes('aria-invalid')).toBeUndefined()
    expect(sampleInput.attributes('aria-describedby')).toBeUndefined()

    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()
    vi.advanceTimersByTime(150)
    await flushPromises()

    // Switch node while poll is in flight -> cancels server preview and ignores late poll response
    await wrapper.setProps({ nodeId: 'step_2' })
    expect(etlApi.cancelFlowPreview).toHaveBeenCalledWith(FLOW_ID, PREVIEW_ID)
    resolvePoll({
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'source',
      status: 'SUCCEEDED',
      cleanupState: 'CLEANED',
      outputFields: [{ name: 'id', type: 'INT64', nullable: false }],
      rows: [{ id: 1 }]
    })
    await flushPromises()
    expect(wrapper.find('[data-testid="preview-sample-table"]').exists()).toBe(false)
  })

  it('does not cancel an accepted preview with a new session identity', async () => {
    etlApi.startFlowPreview.mockResolvedValueOnce({
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'filter_1',
      status: 'RUNNING',
      cleanupState: 'ACTIVE',
      outputFields: []
    })

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="preview-status"]').exists()).toBe(true)
    expect(etlApi.cancelFlowPreview).not.toHaveBeenCalled()

    const user = useUserStore()
    user.setToken('new-admin-token')
    user.setUserInfo({ id: 8, username: 'admin_user', role: 'ADMIN' }, 'new-admin-token')
    await flushPromises()

    expect(etlApi.cancelFlowPreview).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="preview-status"]').exists()).toBe(false)
  })

  it('cancels a preview created after its node scope became stale', async () => {
    let resolveCreate
    const createdPreview = {
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'filter_1',
      status: 'RUNNING',
      cleanupState: 'ACTIVE',
      outputFields: []
    }
    etlApi.startFlowPreview.mockImplementationOnce(() => new Promise(resolve => { resolveCreate = resolve }))
      .mockResolvedValueOnce(createdPreview)
    etlApi.cancelFlowPreview.mockResolvedValueOnce({ status: 'CANCELLED', cleanupState: 'CLEANED' })

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    expect(wrapper.find('[data-testid="cancel-node-preview"]').exists()).toBe(false)

    await wrapper.setProps({ nodeId: 'step_2' })
    await flushPromises()
    expect(etlApi.startFlowPreview).toHaveBeenCalledTimes(2)
    expect(etlApi.cancelFlowPreview).toHaveBeenCalledWith(FLOW_ID, PREVIEW_ID)

    resolveCreate(createdPreview)
    await flushPromises()

    expect(etlApi.cancelFlowPreview).toHaveBeenCalledTimes(1)
    expect(etlApi.getFlowPreview).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="preview-status"]').exists()).toBe(false)
  })

  it('does not poll an invalid idempotent create response and retries the same response with the same key', async () => {
    const invalidReceipt = { previewId: '../invalid', status: 'RUNNING', cleanupState: 'ACTIVE' }
    etlApi.startFlowPreview
      .mockResolvedValueOnce(invalidReceipt)
      .mockResolvedValueOnce(invalidReceipt)

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="preview-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="preview-status"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="cancel-node-preview"]').exists()).toBe(false)
    expect(etlApi.getFlowPreview).not.toHaveBeenCalled()

    const firstRequest = etlApi.startFlowPreview.mock.calls[0]
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()

    const retryRequest = etlApi.startFlowPreview.mock.calls[1]
    expect(retryRequest[1]).toEqual(firstRequest[1])
    expect(retryRequest[2]).toBe(firstRequest[2])
    expect(wrapper.find('[data-testid="preview-status"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="cancel-node-preview"]').exists()).toBe(false)
    expect(etlApi.getFlowPreview).not.toHaveBeenCalled()
    expect(etlApi.cancelFlowPreview).not.toHaveBeenCalled()
  })

  it('reuses the same idempotency key and payload after an uncertain create failure', async () => {
    const completedPreview = {
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'filter_1',
      status: 'SUCCEEDED',
      cleanupState: 'CLEANED',
      outputFields: [],
      rows: []
    }
    etlApi.startFlowPreview
      .mockRejectedValueOnce(new Error('Network Error'))
      .mockResolvedValueOnce(completedPreview)
      .mockResolvedValueOnce({ ...completedPreview, previewId: '33333333-3333-4333-8333-333333333333' })

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="preview-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="run-node-preview"]').attributes('disabled')).toBeUndefined()
    const firstRequest = etlApi.startFlowPreview.mock.calls[0]

    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()

    const retriedRequest = etlApi.startFlowPreview.mock.calls[1]
    expect(retriedRequest[1]).toEqual(firstRequest[1])
    expect(retriedRequest[2]).toBe(firstRequest[2])

    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()

    expect(etlApi.startFlowPreview.mock.calls[2][2]).not.toBe(firstRequest[2])
  })

  it('keeps a still-running preview cancellable after the bounded polling window', async () => {
    const runningSnapshot = {
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'filter_1',
      status: 'RUNNING',
      cleanupState: 'ACTIVE',
      outputFields: []
    }
    etlApi.startFlowPreview.mockResolvedValueOnce(runningSnapshot)
    etlApi.getFlowPreview.mockResolvedValue(runningSnapshot)
    etlApi.cancelFlowPreview.mockResolvedValueOnce({
      ...runningSnapshot,
      status: 'CANCELLED',
      cleanupState: 'CLEANED'
    })

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()

    await vi.advanceTimersByTimeAsync(150 + 250 * 180)
    expect(etlApi.getFlowPreview).toHaveBeenCalledTimes(180)
    expect(wrapper.get('[data-testid="preview-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="cancel-node-preview"]').exists()).toBe(true)

    await wrapper.get('[data-testid="cancel-node-preview"]').trigger('click')
    await flushPromises()
    expect(etlApi.cancelFlowPreview).toHaveBeenCalledWith(
      FLOW_ID,
      PREVIEW_ID,
      expect.objectContaining({ signal: expect.any(AbortSignal) })
    )
    expect(wrapper.find('[data-testid="cancel-node-preview"]').exists()).toBe(false)
  })

  it('keeps the active preview cancellable after polling and cancellation requests fail', async () => {
    const runningSnapshot = {
      previewId: PREVIEW_ID,
      flowId: FLOW_ID,
      draftRevision: 3,
      nodeId: 'filter_1',
      status: 'RUNNING',
      cleanupState: 'ACTIVE',
      outputFields: []
    }
    etlApi.startFlowPreview.mockResolvedValueOnce(runningSnapshot)
    etlApi.getFlowPreview.mockRejectedValueOnce({ response: { status: 503 } })
    etlApi.cancelFlowPreview
      .mockRejectedValueOnce({ response: { status: 503 } })
      .mockResolvedValueOnce({
        ...runningSnapshot,
        status: 'CANCELLED',
        cleanupState: 'CLEANED'
      })

    mountPreview()
    await wrapper.get('[data-testid="run-node-preview"]').trigger('click')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(150)

    expect(wrapper.get('[data-testid="preview-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="cancel-node-preview"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="run-node-preview"]').attributes('disabled')).toBeDefined()

    await wrapper.get('[data-testid="cancel-node-preview"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-testid="cancel-node-preview"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="run-node-preview"]').attributes('disabled')).toBeDefined()

    await wrapper.get('[data-testid="cancel-node-preview"]').trigger('click')
    await flushPromises()

    expect(etlApi.cancelFlowPreview).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="cancel-node-preview"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="run-node-preview"]').attributes('disabled')).toBeUndefined()
  })
})
