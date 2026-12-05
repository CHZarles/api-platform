import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'

const identity = { user: { id: '1', username: 'admin', role: 'ADMIN' }, expiresAt: '2026-12-05T12:00:00Z' }
const token = { headerName: 'X-CSRF-TOKEN', token: 'test-token' }
const json = (body: unknown, status = 200) => Response.json(body, { status })
const problem = (code: string, message: string, status: number) => json({ code, message }, status)

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

function responses(...replies: Response[]) {
  const fetchMock = vi.fn()
  replies.forEach(reply => fetchMock.mockResolvedValueOnce(reply))
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  return fetchMock
}

test('CSRF 更新后保留原值，等待用户手动重提', async () => {
  const fetchMock = responses(problem('AUTHENTICATION_REQUIRED', '请先登录。', 401), json(token),
    problem('CSRF_TOKEN_INVALID', '页面验证信息已失效。', 403),
    problem('CSRF_TOKEN_UNAVAILABLE', '暂时无法获取页面验证信息，请重试。', 503),
    json({ ...token, token: 'new-token' }),
    json(identity), json(token))
  const user = userEvent.setup()
  const login = await screen.findByRole('button', { name: '登录' })
  await user.type(screen.getByLabelText('用户名'), 'a+b')
  await user.type(screen.getByLabelText('密码'), ' example ')
  await user.click(login)
  await user.click(await screen.findByRole('button', { name: '重试获取验证信息' }))
  await screen.findByText('页面验证信息已更新，请重新提交')
  expect(fetchMock).toHaveBeenCalledTimes(5)
  expect((screen.getByLabelText('密码') as HTMLInputElement).value).toBe(' example ')
  await user.click(login)
  await screen.findByRole('heading', { name: '控制台' })
  expect(fetchMock.mock.calls[5][1].body.toString()).toBe('username=a%2Bb&password=+example+')
  expect(fetchMock.mock.calls[5][1].headers).toEqual({ 'X-CSRF-TOKEN': 'new-token' })
})

test('登录成功但取令牌失败时保留身份，重试只获取令牌', async () => {
  const fetchMock = responses(problem('AUTHENTICATION_REQUIRED', '请先登录。', 401), json(token), json(identity),
    problem('CSRF_TOKEN_UNAVAILABLE', '暂时无法获取页面验证信息，请重试。', 503), json(token))
  const user = userEvent.setup()
  await user.type(await screen.findByLabelText('用户名'), 'admin')
  await user.type(screen.getByLabelText('密码'), 'example')
  await user.click(screen.getByRole('button', { name: '登录' }))
  const retry = await screen.findByRole('button', { name: '重试获取验证信息' })
  expect(screen.getByRole('heading', { name: '控制台' })).toBeTruthy()
  const logout = screen.getByRole<HTMLButtonElement>('button', { name: '退出登录' })
  expect(logout.disabled).toBe(true)
  await user.click(retry)
  await waitFor(() => expect(logout.disabled).toBe(false))
  expect(fetchMock).toHaveBeenLastCalledWith('/api/auth/csrf', undefined)
  expect(fetchMock).toHaveBeenCalledTimes(5)
})

test.each([
  ['SESSION_EXPIRED', '登录已过期，请重新登录'],
  ['AUTHENTICATION_REQUIRED', '登录已失效，请重新登录'],
])('退出待确认后手动重试，按 %s 返回登录页', async (code, notice) => {
  const fetchMock = responses(json(identity), json(token),
    problem('SESSION_REVOCATION_FAILED', '暂时无法确认已退出，请重试。', 503),
    problem(code, '请先登录。', 401), json(token))
  const user = userEvent.setup()
  const logout = await screen.findByRole('button', { name: '退出登录' })
  await user.click(logout)
  await screen.findByText('暂时无法确认已退出，请重试。')
  expect(fetchMock).toHaveBeenCalledTimes(3)
  expect(screen.getByRole('heading', { name: '控制台' })).toBeTruthy()
  await user.click(logout)
  await screen.findByText(notice)
  expect(screen.getByRole('heading', { name: '登录' })).toBeTruthy()
})
