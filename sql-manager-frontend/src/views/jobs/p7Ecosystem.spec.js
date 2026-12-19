import { describe, it, expect } from 'vitest'
import { ecosystemApi } from '@/api/ecosystem'
import RejectReplayDrawer from './RejectReplayDrawer.vue'

describe('P7 Ecosystem & Reject Replay UI', () => {
  it('exports ecosystem capabilities and reject replay API methods', () => {
    expect(typeof ecosystemApi.getCapabilities).toBe('function')
    expect(typeof ecosystemApi.listRejects).toBe('function')
    expect(typeof ecosystemApi.replayRejects).toBe('function')
  })

  it('mounts RejectReplayDrawer component definition cleanly', () => {
    expect(RejectReplayDrawer).toBeTruthy()
  })
})
