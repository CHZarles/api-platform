import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'

const token = { headerName: 'X-CSRF-TOKEN', token: 'password-token' }
const restricted = { user: { id: '2', username: 'alice', role: 'ADMIN' }, expiresAt: '2026-12-07T12:00:00Z', mustChangePassword: true }
const problem = (code: string, status = 503) => Response.json({ code, message: code }, { status })

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

// 在 HTTP 边界提供响应队列，页面的全部分流和恢复仍使用真实组件。
function page(...responses: Response[]) {
  const fetchMock = vi.fn()
  responses.forEach(response => fetchMock.mockResolvedValueOnce(response))
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  return fetchMock
}

test('刷新恢复待改密管理员只显示改密和退出，改密后要求重新登录', async () => {
  const fetchMock = page(Response.json(restricted), Response.json(token), new Response(null, { status: 204 }), Response.json(token))
  const user = userEvent.setup()
  const form = within(await screen.findByRole('form', { name: '设置新密码' }))
  expect(screen.queryByRole('region', { name: '用户管理' })).toBeNull()
  expect(screen.queryByRole('form', { name: '创建普通用户' })).toBeNull()
  await user.type(form.getByLabelText('新密码'), 'new-password-for-tests')
  await user.click(form.getByRole('button', { name: '设置新密码' }))
  await screen.findByRole('heading', { name: '登录' })
  expect(fetchMock.mock.calls.map(([path]) => path)).toEqual(['/api/auth/me', '/api/auth/csrf', '/api/auth/change-password', '/api/auth/csrf'])
  expect(fetchMock.mock.calls[2][1].body).toBe('{"newPassword":"new-password-for-tests"}')
})

test('改密CSRF失效后保留输入，取新令牌后等待手动重提', async () => {
  const fetchMock = page(Response.json(restricted), Response.json(token), problem('CSRF_TOKEN_INVALID', 403),
    Response.json({ ...token, token: 'new-token' }), new Response(null, { status: 204 }), Response.json(token))
  const user = userEvent.setup()
  const input = await screen.findByLabelText<HTMLInputElement>('新密码')
  await user.type(input, 'new-password-for-tests')
  await user.click(screen.getByRole('button', { name: '设置新密码' }))
  await screen.findByText('页面验证信息已更新，请重新提交')
  expect(input.value).toBe('new-password-for-tests')
  expect(fetchMock).toHaveBeenCalledTimes(4)
  await user.click(screen.getByRole('button', { name: '设置新密码' }))
  await screen.findByRole('heading', { name: '登录' })
  expect(fetchMock.mock.calls[4][1].headers['X-CSRF-TOKEN']).toBe('new-token')
})

test('改密结果未知只读核对，读取失败时禁止再写，恢复后允许手动提交', async () => {
  const fetchMock = page(Response.json(restricted), Response.json(token), problem('PASSWORD_CHANGE_OUTCOME_UNKNOWN'),
    problem('SESSION_READ_FAILED'), Response.json(restricted), new Response(null, { status: 204 }), Response.json(token))
  const user = userEvent.setup()
  await user.type(await screen.findByLabelText('新密码'), 'new-password-for-tests')
  await user.click(screen.getByRole('button', { name: '设置新密码' }))
  const retry = await screen.findByRole('button', { name: '重试核对改密结果' })
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '设置新密码' }).disabled).toBe(true)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '退出登录' }).disabled).toBe(true)
  expect(screen.getByLabelText<HTMLInputElement>('新密码').value).toBe('')
  await user.click(retry)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '设置新密码' }).disabled).toBe(false))
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  await user.type(screen.getByLabelText('新密码'), 'new-password-for-tests')
  await user.click(screen.getByRole('button', { name: '设置新密码' }))
  await screen.findByRole('heading', { name: '登录' })
})

test('残留Cookie直接登录遇到401后清空密码并取令牌，等待手动再次登录', async () => {
  const normal = { ...restricted, user: { ...restricted.user, role: 'USER' }, mustChangePassword: false }
  const fetchMock = page(problem('AUTHENTICATION_REQUIRED', 401), Response.json(token),
    problem('AUTHENTICATION_REQUIRED', 401), Response.json({ ...token, token: 'new-token' }), Response.json(normal), Response.json(token))
  const user = userEvent.setup()
  await user.type(await screen.findByLabelText('用户名'), 'alice')
  await user.type(screen.getByLabelText('密码'), 'new-password-for-tests')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText('登录已失效，请重新登录')
  expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  await user.type(screen.getByLabelText('用户名'), 'alice')
  await user.type(screen.getByLabelText('密码'), 'new-password-for-tests')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByRole('heading', { name: '控制台' })
  expect(fetchMock.mock.calls[4][1].headers['X-CSRF-TOKEN']).toBe('new-token')
})

test('临时密码登录正文丢失后手动重试403，只读恢复身份并用新令牌改密', async () => {
  const lostResponse = Response.json(restricted)
  vi.spyOn(lostResponse, 'json').mockRejectedValueOnce(new TypeError('response body lost after Cookie accepted'))
  const fetchMock = page(problem('AUTHENTICATION_REQUIRED', 401), Response.json(token), lostResponse,
    problem('PASSWORD_CHANGE_REQUIRED', 403), Response.json(restricted),
    Response.json({ ...token, token: 'recovered-token' }), new Response(null, { status: 204 }), Response.json(token))
  const user = userEvent.setup()
  await user.type(await screen.findByLabelText('用户名'), 'alice')
  await user.type(screen.getByLabelText('密码'), 'temporary-password-for-tests')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText('未能完成登录，请检查连接后重试。')
  expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/login')).toHaveLength(1)
  await user.click(screen.getByRole('button', { name: '登录' }))
  const form = within(await screen.findByRole('form', { name: '设置新密码' }))
  await waitFor(() => expect(form.getByRole<HTMLButtonElement>('button', { name: '设置新密码' }).disabled).toBe(false))
  expect(screen.queryByRole('region', { name: '用户管理' })).toBeNull()
  expect(screen.queryByRole('form', { name: '创建普通用户' })).toBeNull()
  expect(screen.queryByDisplayValue('temporary-password-for-tests')).toBeNull()
  expect(screen.getByRole('button', { name: '退出登录' })).toBeTruthy()
  expect(fetchMock.mock.calls.map(([path]) => path)).toEqual([
    '/api/auth/me', '/api/auth/csrf', '/api/auth/login', '/api/auth/login', '/api/auth/me', '/api/auth/csrf',
  ])
  await user.type(form.getByLabelText('新密码'), 'new-password-for-tests')
  await user.click(form.getByRole('button', { name: '设置新密码' }))
  await screen.findByRole('heading', { name: '登录' })
  expect(fetchMock.mock.calls[6][1].headers['X-CSRF-TOKEN']).toBe('recovered-token')
  expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/login')).toHaveLength(2)
  expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
})

// 管理列表读取与重置写入分开响应，避免用列表值推断凭证写入结果。
function resetPage(write: () => Promise<Response>) {
  const admin = { id: '1', username: 'admin', role: 'ADMIN', enabled: true }
  const target = { id: '2', username: 'alice', role: 'USER', enabled: true }
  const fetchMock = vi.fn(async (path: string, options?: RequestInit): Promise<Response> => {
    if (path === '/api/auth/me') return Response.json({ user: admin, expiresAt: restricted.expiresAt, mustChangePassword: false })
    if (path === '/api/auth/csrf') return Response.json(token)
    if (path === '/api/admin/users' && !options) return Response.json({ users: [admin, target] })
    return write()
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  return fetchMock
}

test('管理员不能重置自己，取消清空临时密码，确认后展示成功', async () => {
  const fetchMock = resetPage(async () => new Response(null, { status: 204 }))
  const user = userEvent.setup()
  const own = within(await screen.findByRole('row', { name: /admin/ }))
  expect(own.getByRole<HTMLButtonElement>('button', { name: '重置密码' }).disabled).toBe(true)
  const target = within(screen.getByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '重置密码' }))
  await user.type(screen.getByLabelText('临时密码'), 'temporary-password-for-tests')
  await user.click(screen.getByRole('button', { name: '取消' }))
  await user.click(target.getByRole('button', { name: '重置密码' }))
  expect(screen.getByLabelText<HTMLInputElement>('临时密码').value).toBe('')
  await user.type(screen.getByLabelText('临时密码'), 'temporary-password-for-tests')
  await user.click(screen.getByRole('button', { name: '确认重置密码' }))
  await screen.findByText('已重置用户 alice 的密码，请通知用户用临时密码登录并设置新密码。')
  expect(screen.queryByLabelText('临时密码')).toBeNull()
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
})

test.each(['network', 'PASSWORD_RESET_OUTCOME_UNKNOWN'])('重置结果未知 %s 时只读列表，清空密码且不声称成功', async fault => {
  const fetchMock = resetPage(async () => {
    if (fault === 'network') throw new TypeError('connection lost')
    return problem(fault)
  })
  const user = userEvent.setup()
  const target = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(target.getByRole('button', { name: '重置密码' }))
  await user.type(screen.getByLabelText('临时密码'), 'temporary-password-for-tests')
  await user.click(screen.getByRole('button', { name: '确认重置密码' }))
  // 结果未知时关闭确认弹窗，改由页面提示说明核对方式；不自动重发写请求。
  await screen.findByText(/暂时无法确认重置结果。列表不能确认密码是否更新/)
  await waitFor(() => expect(screen.queryByRole('button', { name: '确认重置密码' })).toBeNull())
  expect(fetchMock.mock.calls.filter(([path, options]) => path === '/api/admin/users' && !options)).toHaveLength(2)
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  expect(screen.queryByText(/已重置用户/)).toBeNull()
  // 再次打开同一用户的确认弹窗时，临时密码必须是空的。
  await user.click(target.getByRole('button', { name: '重置密码' }))
  expect(screen.getByLabelText<HTMLInputElement>('临时密码').value).toBe('')
})
