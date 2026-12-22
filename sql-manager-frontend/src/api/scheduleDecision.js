import request from '@/utils/request'

const count = n => Number.isSafeInteger(n) && n >= 0

// A missing preview is not an empty topology. Never fall back to an unversioned PUT.
export function isSchedulePreview(data, id) {
  const impact = data?.impact
  return data?.scheduleId === id && typeof data.enabled === 'boolean'
    && typeof data.dependencyVersion === 'string' && /^[A-Za-z0-9_-]{43}$/.test(data.dependencyVersion)
    && Array.isArray(data.upstream) && data.upstream.every(item => typeof item === 'string' && item.length > 0)
    && count(impact?.ordinary) && count(impact.paused) && impact.paused <= impact.ordinary
    && count(impact.frozen) && count(impact.releaseLimit) && impact.releaseLimit > 0
}

export function saveScheduleDecision(id, upstreamScheduleIds, existingSlotAction, expectedVersion) {
  return request({
    url: `/etl/schedules/${encodeURIComponent(id)}/dependencies`,
    method: 'put',
    silent: true,
    data: { upstreamScheduleIds, existingSlotAction, expectedVersion }
  })
}

export function matchesScheduleDecision(result, preview, upstream, action, affected) {
  const d = result?.decision
  const cancelled = action === 'CANCEL' ? affected : 0
  const released = action === 'RELEASE' ? Math.min(preview.impact.releaseLimit, affected) : 0
  return isSchedulePreview(result, preview.scheduleId) && result.upstream.length === upstream.length
    && upstream.every(id => result.upstream.includes(id)) && d?.action === action && d.affected === affected
    && d.frozen === preview.impact.frozen && d.cancelled === cancelled && d.released === released
    && d.paused === affected - cancelled - released
}
