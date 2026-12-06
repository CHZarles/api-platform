import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'

const administrator = { id: '1', username: 'admin', role: 'ADMIN' as const, enabled: true }
const colleague = { id: '2', username: 'alice', role: 'USER' as const, enabled: true }
const token = { headerName: 'X-CSRF-TOKEN', token: 'management-token' }

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

// 在 HTTP 边界提供身份、令牌与列表，让测试通过实际页面操作验收。
function managementPage(statusRequest: (options: RequestInit) => Promise<Response>) {
  let users = [administrator, colleague]
  const fetchMock = vi.fn(async (path: string, options?: RequestInit) => {
    if (path === '/api/auth/me') return Response.json({ user: administrator, expiresAt: '2026-12-07T00:00:00Z' })
    if (path === '/api/auth/csrf') return Response.json(token)
    if (path === '/api/admin/users' && !options) return Response.json({ users })
    const response = await statusRequest(options!)
    if (response.ok) users = [administrator, await response.clone().json()]
    return response
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  return fetchMock
}

test('管理员查看列表、禁用和重新启用其他用户，自身禁用不可操作', async () => {
  managementPage(async options => Response.json({ ...colleague, ...JSON.parse(options.body as string) }))
  const user = userEvent.setup()
  const management = within(await screen.findByRole('region', { name: '用户管理' }))
  const ownRow = within(await management.findByRole('row', { name: /admin/ }))
  expect(ownRow.getByRole<HTMLButtonElement>('button', { name: '禁用' }).disabled).toBe(true)
  const target = within(management.getByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await management.findByText('已禁用用户 alice。')
  expect(target.getByText('已禁用')).toBeTruthy()
  await user.click(target.getByRole('button', { name: '重新启用' }))
  await management.findByText('已重新启用用户 alice。')
  expect(target.getByText('已启用')).toBeTruthy()
})

test('列表读取失败可手动刷新，普通用户不显示管理区域', async () => {
  const fetchMock = managementPage(async () => Response.json(colleague))
  const user = userEvent.setup()
  const management = within(await screen.findByRole('region', { name: '用户管理' }))
  await management.findByRole('row', { name: /alice/ })
  fetchMock.mockResolvedValueOnce(Response.json({ code: 'ACCOUNT_STATUS_READ_FAILED', message: '暂时无法读取账号状态，请重试。' }, { status: 503 }))
  await user.click(management.getByRole('button', { name: '刷新用户列表' }))
  await management.findByRole('alert')
  expect(management.getByRole('row', { name: /alice/ })).toBeTruthy()
  await user.click(management.getByRole('button', { name: '刷新用户列表' }))
  await waitFor(() => expect(management.queryByRole('alert')).toBeNull())
  expect(management.getByRole('row', { name: /alice/ })).toBeTruthy()

  cleanup()
  fetchMock.mockImplementation(async path => Response.json(path === '/api/auth/csrf' ? token
    : { user: colleague, expiresAt: '2026-12-07T00:00:00Z' }))
  render(<App />)
  await screen.findByRole('heading', { name: '控制台' })
  expect(screen.queryByRole('region', { name: '用户管理' })).toBeNull()
})

test('CSRF 更新后只在管理员手动重提时写入', async () => {
  const fetchMock = managementPage(async () => Response.json({ code: 'CSRF_TOKEN_INVALID', message: '页面验证信息已失效。' }, { status: 403 }))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('页面验证信息已更新，请重新提交')
  expect(target.getByText('已启用')).toBeTruthy()
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
  fetchMock.mockResolvedValueOnce(Response.json({ ...colleague, enabled: false }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('已禁用用户 alice。')
  expect(screen.queryByText('页面验证信息已更新，请重新提交')).toBeNull()
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(2)
})

test.each(['unknown', 'network'])('状态结果 %s 时只读列表核对，不自动重发写请求', async outcome => {
  const fetchMock = managementPage(async () => Response.json(colleague))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  if (outcome === 'network') fetchMock.mockRejectedValueOnce(new TypeError('network error'))
  else fetchMock.mockResolvedValueOnce(Response.json({ code: 'ACCOUNT_STATUS_OUTCOME_UNKNOWN', message: '暂时无法确认操作结果，请先核对账号状态。' }, { status: 503 }))
  fetchMock.mockResolvedValueOnce(Response.json({ users: [administrator, { ...colleague, enabled: false }] }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('暂时无法确认操作结果，请先核对账号状态。列表只反映读取时的当前状态。')
  await target.findByText('已禁用')
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
  expect(fetchMock.mock.calls.at(-1)?.[0]).toBe('/api/admin/users')
})

test('结果未知后列表仍失败时，先成功核对才允许再次写入', async () => {
  const fetchMock = managementPage(async () => Response.json(colleague))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  fetchMock.mockRejectedValueOnce(new TypeError('network error'))
    .mockResolvedValueOnce(Response.json({ code: 'ACCOUNT_STATUS_READ_FAILED', message: '暂时无法读取账号状态，请重试。' }, { status: 503 }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('暂时无法读取账号状态，请重试。')
  expect(target.getByRole<HTMLButtonElement>('button', { name: '禁用' }).disabled).toBe(true)
  await user.click(screen.getByRole('button', { name: '刷新用户列表' }))
  await waitFor(() => expect(target.getByRole<HTMLButtonElement>('button', { name: '禁用' }).disabled).toBe(false))
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
})

test('状态写入确认回滚保留列表，管理员可以手动重试', async () => {
  const fetchMock = managementPage(async () => Response.json({ code: 'ACCOUNT_STATUS_UPDATE_FAILED', message: '本次操作未完成，请稍后重试。' }, { status: 503 }))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('本次操作未完成，请稍后重试。')
  expect(target.getByText('已启用')).toBeTruthy()
  fetchMock.mockResolvedValueOnce(Response.json({ ...colleague, enabled: false }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('已禁用用户 alice。')
})

test('管理请求发现会话失效时回到登录页并获取匿名令牌', async () => {
  managementPage(async () => Response.json({ code: 'AUTHENTICATION_REQUIRED', message: '请先登录。' }, { status: 401 }))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '禁用' }))
  await screen.findByText('登录已失效，请重新登录')
  expect(screen.getByRole('heading', { name: '登录' })).toBeTruthy()
  expect(screen.queryByRole('region', { name: '用户管理' })).toBeNull()
})
