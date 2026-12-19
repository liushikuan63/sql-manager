import request from '@/utils/request'

export const userApi = {
  list() {
    return request.get('/users')
  },
  create(data) {
    return request.post('/users', data)
  },
  updateStatus(id, status) {
    return request.put(`/users/${id}/status`, { status })
  },
  resetPassword(id, password) {
    return request.put(`/users/${id}/password`, { password })
  }
}
