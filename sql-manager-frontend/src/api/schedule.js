/** EXP-12A: durable ETL schedule definitions; the server scanner owns all run creation. */
import request from '@/utils/request'

const segment = value => encodeURIComponent(value)

export function getSchedules(params = { page: 1, pageSize: 20 }) {
  return request({ url: '/etl/schedules', method: 'get', params, silent: true })
}

export function getSchedule(id) {
  return request({ url: `/etl/schedules/${segment(id)}`, method: 'get', silent: true })
}

export function createSchedule(data) {
  return request({ url: '/etl/schedules', method: 'post', data, silent: true })
}

export function enableSchedule(id) {
  return request({ url: `/etl/schedules/${segment(id)}/enable`, method: 'post', data: {}, silent: true })
}

export function disableSchedule(id) {
  return request({ url: `/etl/schedules/${segment(id)}/disable`, method: 'post', data: {}, silent: true })
}

export function getScheduleTopology() {
  return request({ url: '/etl/schedules/topology', method: 'get', silent: true })
}

export function getScheduleDependencies(id) {
  return request({ url: `/etl/schedules/${segment(id)}/dependencies`, method: 'get', silent: true })
}

export function replaceScheduleDependencies(id, upstreamScheduleIds) {
  return request({
    url: `/etl/schedules/${segment(id)}/dependencies`,
    method: 'put',
    data: { upstreamScheduleIds },
    silent: true
  })
}

export function backfillSchedule(id, data) {
  return request({
    url: `/etl/schedules/${segment(id)}/backfill`,
    method: 'post',
    data,
    silent: true
  })
}
