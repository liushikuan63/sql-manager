import { describe, expect, it } from 'vitest'
import { currentIdentityRedirect, identityRedirect } from './identityRedirect'

describe('身份恢复后的本地返回路径', () => {
  it('保留业务深链的查询参数与锚点', () => {
    expect(identityRedirect('/project/23?tab=tasks#result')).toBe('/project/23?tab=tasks#result')
  })
  it.each([undefined, ['//outside'], '//outside', 'https://outside', '/\\outside', '/login', '/identity?redirect=/login'])(
    '不采用外部或会形成恢复循环的地址 %s', (destination) => {
      expect(identityRedirect(destination)).toBe('/dashboard')
    })

  it('业务页自己的redirect查询参数不能替换完整返回路径', () => {
    expect(currentIdentityRedirect({ currentRoute: { value: {
      path: '/project/23', fullPath: '/project/23?redirect=/audit', query: { redirect: '/audit' }, matched: [{}]
    } } })).toBe('/project/23?redirect=/audit')
  })

  it('恢复页沿用已保存的业务深链', () => {
    expect(currentIdentityRedirect({ currentRoute: { value: {
      path: '/identity', fullPath: '/identity', query: { redirect: '/project/23?tab=tasks' }, matched: [{}]
    } } })).toBe('/project/23?tab=tasks')
  })
})
