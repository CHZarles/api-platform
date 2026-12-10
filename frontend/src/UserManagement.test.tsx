import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import { StrictMode } from 'react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'
import { UserManagement } from './UserManagement'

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
    if (path === '/api/auth/me') return Response.json({ user: administrator, expiresAt: '2026-12-07T00:00:00Z', mustChangePassword: false })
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

test('角色修改显示目标和前后角色，确认后才写入，取消不写入', async () => {
  const fetchMock = managementPage(async options => Response.json({ ...colleague, ...JSON.parse(options.body as string) }))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  const own = within(screen.getByRole('row', { name: /admin/ }))
  expect(own.getByRole<HTMLButtonElement>('button', { name: '撤销管理员' }).disabled).toBe(true)
  await user.click(target.getByRole('button', { name: '授予管理员' }))
  const confirmation = within(screen.getByRole('form', { name: '修改 alice 的角色' }))
  expect(confirmation.getByText('普通用户 → 管理员')).toBeTruthy()
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(0)
  await user.click(confirmation.getByRole('button', { name: '取消' }))
  expect(screen.queryByRole('form', { name: '修改 alice 的角色' })).toBeNull()
  await user.click(target.getByRole('button', { name: '授予管理员' }))
  await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  await screen.findByText('已修改用户 alice 的角色为管理员，请该用户重新登录。')
  expect(target.getByText('管理员')).toBeTruthy()
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toEqual([
    ['/api/admin/users/2/role', expect.objectContaining({ body: '{"role":"ADMIN"}', headers: {
      'Content-Type': 'application/json', 'X-CSRF-TOKEN': token.token,
    } })],
  ])
})

test('列表读取失败可重新读取，普通用户不显示管理区域', async () => {
  let failing = true
  const fetchMock = vi.fn(async (path: string) => {
    if (path === '/api/auth/me') return Response.json({ user: administrator, expiresAt: '2026-12-07T00:00:00Z', mustChangePassword: false })
    if (path === '/api/auth/csrf') return Response.json(token)
    if (path === '/api/admin/users' && failing) {
      failing = false
      return Response.json({ code: 'ACCOUNT_STATUS_READ_FAILED', message: '暂时无法读取账号状态，请重试。' }, { status: 503 })
    }
    return Response.json({ users: [administrator, colleague] })
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  const user = userEvent.setup()
  const management = within(await screen.findByRole('region', { name: '用户管理' }))
  expect((await management.findByRole('alert')).textContent).toContain('暂时无法读取账号状态，请重试。')
  expect(management.queryByRole('row', { name: /alice/ })).toBeNull()
  await user.click(management.getByRole('button', { name: '重新读取' }))
  await management.findByRole('row', { name: /alice/ })
  await waitFor(() => expect(management.queryByRole('alert')).toBeNull())

  cleanup()
  fetchMock.mockImplementation(async path => Response.json(path === '/api/auth/csrf' ? token
    : { user: colleague, expiresAt: '2026-12-07T00:00:00Z', mustChangePassword: false }))
  render(<App />)
  await screen.findByRole('heading', { name: '控制台' })
  expect(screen.queryByRole('region', { name: '用户管理' })).toBeNull()
})

test.each(['unknown', 'network'])('角色结果 %s 只读核对，读取失败期间禁止开户和列表写入', async outcome => {
  const fetchMock = managementPage(async () => Response.json(colleague))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '授予管理员' }))
  if (outcome === 'network') fetchMock.mockRejectedValueOnce(new TypeError('network error'))
  else fetchMock.mockResolvedValueOnce(Response.json({ code: 'ROLE_UPDATE_OUTCOME_UNKNOWN', message: '结果未知' }, { status: 503 }))
  fetchMock.mockResolvedValueOnce(Response.json({ code: 'ACCOUNT_STATUS_READ_FAILED', message: '读取失败' }, { status: 503 }))
  await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  await screen.findByText('读取失败')
  expect(screen.queryByRole('form', { name: '修改 alice 的角色' })).toBeNull()
  expect(target.getByRole<HTMLButtonElement>('button', { name: '授予管理员' }).disabled).toBe(true)
  // 开户表单在“创建用户”弹窗内，打开后检查提交按钮随写入受限停用。
  await user.click(screen.getByRole('button', { name: '创建用户' }))
  const creation = within(screen.getByRole('form', { name: '创建普通用户' }))
  expect(creation.getByRole<HTMLButtonElement>('button', { name: '创建账号' }).disabled).toBe(true)
  await user.keyboard('{Escape}')
  await waitFor(() => expect(screen.queryByRole('form', { name: '创建普通用户' })).toBeNull())
  fetchMock.mockResolvedValueOnce(Response.json({ users: [administrator, { ...colleague, role: 'ADMIN' }] }))
  await user.click(screen.getByRole('button', { name: '重新读取' }))
  await target.findByRole('button', { name: '撤销管理员' })
  await user.click(screen.getByRole('button', { name: '创建用户' }))
  expect(within(screen.getByRole('form', { name: '创建普通用户' })).getByRole<HTMLButtonElement>('button', { name: '创建账号' }).disabled).toBe(false)
  expect(screen.getByText(/暂时无法确认角色修改结果/)).toBeTruthy()
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
  expect(fetchMock.mock.calls.at(-1)?.[0]).toBe('/api/admin/users')
  expect(screen.queryByText(/已修改用户/)).toBeNull()
})

test('角色写入期间停用确认与取消，明确失败后保留确认并允许手动重提', async () => {
  let finish!: (response: Response) => void
  const fetchMock = managementPage(() => new Promise(resolve => { finish = resolve }))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '授予管理员' }))
  await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  // 写入进行中：弹窗保持打开，确认与取消都停用，避免重复提交或中途放弃。
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '确认修改角色' }).disabled).toBe(true)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '取消' }).disabled).toBe(true)
  finish(Response.json({ code: 'ROLE_UPDATE_FAILED', message: '角色修改未完成' }, { status: 503 }))
  await screen.findByText('角色修改未完成')
  expect(target.getByText('普通用户')).toBeTruthy()
  fetchMock.mockResolvedValueOnce(Response.json({ ...colleague, role: 'ADMIN' }))
  await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  await screen.findByText('已修改用户 alice 的角色为管理员，请该用户重新登录。')
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(2)
})

test('角色请求令牌恢复不自动重发，失权时回登录页', async () => {
  const fetchMock = managementPage(async () => Response.json({ code: 'CSRF_TOKEN_INVALID', message: '令牌失效' }, { status: 403 }))
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '授予管理员' }))
  await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  await screen.findByText('页面验证信息已更新，请重新提交')
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
  fetchMock.mockResolvedValueOnce(Response.json({ code: 'AUTHENTICATION_REQUIRED', message: '请先登录。' }, { status: 401 }))
  await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  await screen.findByRole('heading', { name: '登录' })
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
  await user.click(screen.getByRole('button', { name: '重新读取' }))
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

test.each([
  ['role', 'AUTHENTICATION_REQUIRED', 401],
  ['role', 'CSRF_TOKEN_INVALID', 403],
  ['role', 'ROLE_UPDATE_OUTCOME_UNKNOWN', 503],
  ['role', 'SUCCESS', 200],
  ['enabled', 'AUTHENTICATION_REQUIRED', 401],
  ['reset-password', 'AUTHENTICATION_REQUIRED', 401],
  ['list', 'AUTHENTICATION_REQUIRED', 401],
])('重新登录后忽略旧 %s 请求的 %s 响应', async (operation, code, status) => {
  let finish!: (response: Response) => void
  let delayList = false
  const identity = { user: administrator, mustChangePassword: false, expiresAt: '2026-12-07T00:00:00Z' }
  const fetchMock = vi.fn(async (path: string, options?: RequestInit) => {
    if (path === '/api/auth/me' || path === '/api/auth/login') return Response.json(identity)
    if (path === '/api/auth/csrf') return Response.json(token)
    if (path === '/api/auth/logout') return new Response(null, { status: 204 })
    if (path === '/api/admin/users' && !options) {
      if (delayList) {
        delayList = false
        return new Promise<Response>(resolve => { finish = resolve })
      }
      return Response.json({ users: [administrator, colleague] })
    }
    // 'list' 用例让状态写入以网络错误结束，由组件自动发起的核对读取进入挂起状态。
    if (path.startsWith('/api/admin/users/') && operation === 'list') return Promise.reject(new TypeError('network error'))
    return new Promise<Response>(resolve => { finish = resolve })
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  if (operation === 'role') {
    await user.click(target.getByRole('button', { name: '授予管理员' }))
    await user.click(screen.getByRole('button', { name: '确认修改角色' }))
  } else if (operation === 'enabled') {
    await user.click(target.getByRole('button', { name: '禁用' }))
  } else if (operation === 'reset-password') {
    await user.click(target.getByRole('button', { name: '重置密码' }))
    await user.type(screen.getByLabelText('临时密码'), 'temporary-password')
    await user.click(screen.getByRole('button', { name: '确认重置密码' }))
  } else {
    // 写入结果未知后组件自己重读列表；这次读取挂起，模拟登出之后才返回。
    delayList = true
    await user.click(target.getByRole('button', { name: '禁用' }))
    await screen.findByText(/暂时无法确认操作结果/)
  }
  // 写入确认以模态弹窗呈现，先关闭弹窗才能操作页头。
  if (operation === 'role' || operation === 'reset-password') await user.keyboard('{Escape}')
  await user.click(screen.getByRole('button', { name: '退出登录' }))
  await screen.findByRole('heading', { name: '登录' })
  await user.type(screen.getByLabelText('用户名'), 'admin')
  await user.type(screen.getByLabelText('密码'), 'password')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByRole('row', { name: /alice/ })
  const requestsBeforeOldResponse = fetchMock.mock.calls.length
  await act(async () => {
    finish(Response.json(code === 'SUCCESS' ? { ...colleague, role: 'ADMIN' } : { code, message: '旧请求错误' }, { status: Number(status) }))
  })
  expect(screen.queryByRole('heading', { name: '控制台' })).not.toBeNull()
  await user.click(screen.getByRole('button', { name: '创建用户' }))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '创建账号' }).disabled).toBe(false)
  expect(screen.queryByText('旧请求错误')).toBeNull()
  expect(fetchMock.mock.calls).toHaveLength(requestsBeforeOldResponse)
})

test('StrictMode 重新运行挂载效果后忽略前一次列表读取的迟到错误', async () => {
  let finish!: (response: Response) => void
  const recoverSession = vi.fn(async () => false)
  const fetchMock = vi.fn()
    .mockImplementationOnce(() => new Promise<Response>(resolve => { finish = resolve }))
    .mockResolvedValue(Response.json({ users: [administrator, colleague] }))
  vi.stubGlobal('fetch', fetchMock)
  render(<StrictMode><UserManagement currentUserId="1" csrf={token} externalBusy={false}
    recoverSession={recoverSession} refreshToken={vi.fn()} clearNotice={vi.fn()} onWriteBlockedChange={vi.fn()} /></StrictMode>)
  await screen.findByRole('row', { name: /alice/ })
  await act(async () => {
    finish(Response.json({ code: 'AUTHENTICATION_REQUIRED', message: '旧列表请求错误' }, { status: 401 }))
  })
  expect(recoverSession).not.toHaveBeenCalled()
  expect(screen.queryByText('旧列表请求错误')).toBeNull()
})
