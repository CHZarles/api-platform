import { StrictMode } from 'react'
import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'

const identity = { user: { id: '1', username: 'admin', role: 'ADMIN' }, expiresAt: '2026-12-05T12:00:00Z', mustChangePassword: false }
const token = { headerName: 'X-CSRF-TOKEN', token: 'test-token' }
const colleague = { id: '2', username: 'alice bob', role: 'USER' }
const json = (body: unknown, status = 200) => Response.json(body, { status })
const problem = (code: string, message: string, status: number) => json({ code, message }, status)
const catalogApiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const reader = { user: { id: '2', username: 'reader', role: 'USER' }, mustChangePassword: false, expiresAt: identity.expiresAt }
const catalogDocument = { apiId: catalogApiId, invocationPath: `/api/invoke/${catalogApiId}`, versionNumber: 1, name: '库存查询', method: 'GET', inputFields: [] }

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', '/')
})

test('普通用户从目录打开已发布 API，详情地址可直接读取并在刷新后保留', async () => {
  const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
  const ordinary = { user: { id: '2', username: 'reader', role: 'USER' }, mustChangePassword: false, expiresAt: identity.expiresAt }
  const detail = { apiId, invocationPath: `/api/invoke/${apiId}`, versionNumber: 1, name: '库存查询', method: 'GET', inputFields: [], responseExample: ' { "count":9007199254740993 } ' }
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(json(ordinary))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === '/api/catalog') return Promise.resolve(json({ items: [{ apiId, name: detail.name }], nextAfter: null }))
    if (path === `/api/catalog/${apiId}`) return Promise.resolve(json(detail))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  const first = render(<App />)
  await userEvent.setup().click(await screen.findByRole('link', { name: `库存查询 · ${apiId}` }))
  await screen.findByRole('heading', { name: 'API 文档' })
  expect(window.location.hash).toBe(`#/catalog/${apiId}`)
  expect((await screen.findByText(detail.responseExample, { normalizer: value => value })).textContent).toBe(detail.responseExample)
  expect(screen.getByText('当前仅供查阅，本页面不直接发起 API 调用。')).toBeTruthy()
  expect(screen.getByText(detail.invocationPath, { exact: true })).toBeTruthy()
  expect(screen.queryByRole('button', { name: /保存|发布|调用/ })).toBeNull()
  expect(fetchMock.mock.calls.some(([path]) => path.startsWith('/api/invoke/'))).toBe(false)
  first.unmount()
  fetchMock.mockClear()
  render(<App />)
  await screen.findByRole('heading', { name: 'API 文档' })
  await screen.findByText('库存查询')
  expect(window.location.hash).toBe(`#/catalog/${apiId}`)
  expect(fetchMock.mock.calls.map(([path]) => path)).toContain(`/api/catalog/${apiId}`)
  expect(fetchMock.mock.calls.some(([path]) => path === '/api/catalog' || path.startsWith('/api/admin/'))).toBe(false)
})

function responses(...replies: Response[]) {
  const fetchMock = vi.fn()
  replies.forEach(reply => fetchMock.mockResolvedValueOnce(reply))
  // 列表初始加载独立于本文件验收的登录、退出和开户交互。
  vi.stubGlobal('fetch', (path: string, options?: RequestInit) => path === '/api/admin/users' && !options
    ? Promise.resolve(json({ users: [] })) : fetchMock(path, options))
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

async function fillAccountForm() {
  const user = userEvent.setup()
  // 开户表单在“创建用户”弹窗内，先打开弹窗再定位表单。
  await user.click(await screen.findByRole('button', { name: '创建用户' }))
  const form = within(await screen.findByRole('form', { name: '创建普通用户' }))
  const username = form.getByLabelText<HTMLInputElement>('用户名')
  const password = form.getByLabelText<HTMLInputElement>('密码')
  const submit = form.getByRole<HTMLButtonElement>('button', { name: '创建账号' })
  await user.type(username, colleague.username)
  await user.type(password, ' example password ')
  return { user, username, password, submit }
}

test('开户字段错误指向密码，更新 CSRF 后只在手动提交时开户', async () => {
  const fetchMock = responses(json(identity), json(token),
    json({ code: 'VALIDATION_FAILED', message: '请检查账号信息。',
      errors: [{ field: 'password', message: '密码至少需要 12 个字符。' }] }, 400),
    problem('CSRF_TOKEN_INVALID', '页面验证信息已失效。', 403),
    json({ ...token, token: 'new-token' }), json(colleague, 201))
  const { user, username, password, submit } = await fillAccountForm()
  await user.click(submit)
  const fieldError = await screen.findByText('密码至少需要 12 个字符。')
  expect(password.getAttribute('aria-describedby')).toBe(fieldError.id)
  await user.click(submit)
  await screen.findByText('页面验证信息已更新，请重新提交')
  expect(fetchMock).toHaveBeenCalledTimes(5)
  expect(username.value).toBe(colleague.username)
  expect(password.value).toBe(' example password ')
  await user.click(submit)
  await screen.findByText('已创建普通用户 alice bob。')
  expect(fetchMock).toHaveBeenLastCalledWith('/api/admin/users', {
    method: 'POST', headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': 'new-token' },
    body: JSON.stringify({ username: colleague.username, password: ' example password ' }),
  })
  // 创建成功后弹窗关闭；重新打开应得到空白表单。
  await user.click(screen.getByRole('button', { name: '创建用户' }))
  const reopened = within(screen.getByRole('form', { name: '创建普通用户' }))
  expect(reopened.getByLabelText<HTMLInputElement>('用户名').value).toBe('')
  expect(reopened.getByLabelText<HTMLInputElement>('密码').value).toBe('')
})

test.each([
  ['lost', '未收到开户结果，请先核对原账号。'],
  ['unknown', '暂时无法确认开户结果，请先核对原账号。'],
])('开户结果 %s 时保留用户名，原账号重名时提示先核对', async (outcome, message) => {
  const conflict = () => json({ code: 'USERNAME_ALREADY_EXISTS', message: '用户名已存在',
    errors: [{ field: 'username', message: '此用户名已被使用。' }] }, 409)
  const fetchMock = responses(json(identity), json(token))
  if (outcome === 'lost') fetchMock.mockRejectedValueOnce(new TypeError('network error'))
  else fetchMock.mockResolvedValueOnce(problem('ACCOUNT_CREATE_OUTCOME_UNKNOWN', message, 503))
  fetchMock.mockResolvedValueOnce(conflict()).mockResolvedValueOnce(conflict())
  const { user, username, submit } = await fillAccountForm()
  await user.click(submit)
  await screen.findByText(message)
  expect(username.value).toBe(colleague.username)
  expect(fetchMock).toHaveBeenCalledTimes(3)
  await user.click(submit)
  await screen.findByText('该用户名已存在，请先核对原账号。')
  expect(screen.queryByText('此用户名已被使用。')).toBeNull()
  await user.clear(username)
  await user.type(username, 'another colleague')
  await user.click(submit)
  await screen.findByText('此用户名已被使用。')
})

test.each([
  ['SESSION_EXPIRED', '登录已过期，请重新登录'],
  ['AUTHENTICATION_REQUIRED', '登录已失效，请重新登录'],
])('开户遇到 %s 时返回空白登录表单', async (code, notice) => {
  responses(json(identity), json(token), problem(code, '请先登录。', 401), json(token))
  const { user, submit } = await fillAccountForm()
  await user.click(submit)
  await screen.findByText(notice)
  expect(screen.getByLabelText<HTMLInputElement>('用户名').value).toBe('')
  expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
})

// 在公开网络边界控制完成时机，检查旧身份回调是否仍有可见影响。
function pendingReply() {
  let resolve!: (value: Response) => void
  const promise = new Promise<Response>(done => { resolve = done })
  return { promise, resolve }
}

test.each([[500, 'SESSION_EXPIRED'], [500, 'AUTHENTICATION_REQUIRED'], [403, 'PASSWORD_CHANGE_REQUIRED']])('初始身份读取的 %s %s 保留为可重试故障', async (status, code) => {
  const fetchMock = vi.fn().mockResolvedValueOnce(problem(code, '身份读取故障', status))
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByRole('button', { name: '重试读取登录状态' })
  expect(screen.queryByRole('form', { name: '登录' })).toBeNull()
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
  expect(screen.queryByText('登录已过期，请重新登录')).toBeNull()
  expect(fetchMock.mock.calls).toEqual([['/api/auth/me', undefined]])
})

test.each(['AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED'])('初始身份读取的真实 401 %s 返回登录', async code => {
  const fetchMock = vi.fn((path: string) => Promise.resolve(path === '/api/auth/me'
    ? problem(code, '请先登录。', 401) : json(token)))
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByRole('button', { name: '登录' })
  expect(screen.queryByRole('button', { name: '重试读取登录状态' })).toBeNull()
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
})

test('目录直达不等待挂起的 CSRF，也不发送管理或写请求', async () => {
  window.history.replaceState(null, '', `#/catalog/${catalogApiId}`)
  const csrf = pendingReply()
  const fetchMock = vi.fn((path: string, _options?: RequestInit) => {
    if (path === '/api/auth/me') return Promise.resolve(json(reader))
    if (path === '/api/auth/csrf') return csrf.promise
    if (path === `/api/catalog/${catalogApiId}`) return Promise.resolve(json(catalogDocument))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByText('库存查询')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '退出登录' }).disabled).toBe(true)
  expect(fetchMock.mock.calls.map(([path]) => path).sort()).toEqual(['/api/auth/csrf', '/api/auth/me', `/api/catalog/${catalogApiId}`].sort())
  expect(fetchMock.mock.calls.every(call => call.length === 1 || call[1] === undefined)).toBe(true)
})

test.each(['SESSION_EXPIRED', 'AUTHENTICATION_REQUIRED'])('目录真实 401 %s 清除文档并保留重新登录后的详情地址', async code => {
  window.history.replaceState(null, '', `#/catalog/${catalogApiId}`)
  let reads = 0
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me' || path === '/api/auth/login') return Promise.resolve(json(reader))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === `/api/catalog/${catalogApiId}`) return Promise.resolve(++reads === 2 ? problem(code, '请先登录', 401) : json(catalogDocument))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByText('库存查询')
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  await screen.findByRole('button', { name: '登录' })
  expect(screen.queryByText('库存查询')).toBeNull()
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
  expect(window.location.hash).toBe(`#/catalog/${catalogApiId}`)
  await user.type(screen.getByLabelText('用户名'), 'reader')
  await user.type(screen.getByLabelText('密码'), 'password')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText('库存查询')
  expect(reads).toBe(3)
  expect(window.location.hash).toBe(`#/catalog/${catalogApiId}`)
})

test.each(['success', 'expired', 'restricted', 'failure'])('换账号后旧目录的 %s 不能影响新身份和新文档', async outcome => {
  window.history.replaceState(null, '', `#/catalog/${catalogApiId}`)
  const old = pendingReply()
  const nextReader = { ...reader, user: { ...reader.user, id: '3', username: 'second-reader' } }
  let reads = 0
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(json(reader))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === '/api/auth/logout') return Promise.resolve(new Response(null, { status: 204 }))
    if (path === '/api/auth/login') return Promise.resolve(json(nextReader))
    if (path === `/api/catalog/${catalogApiId}`) {
      reads += 1
      return reads === 2 ? old.promise : Promise.resolve(json({ ...catalogDocument, name: reads === 1 ? '旧身份文档' : '新身份文档' }))
    }
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByText('旧身份文档')
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  expect(screen.queryByText('旧身份文档')).toBeNull()
  await user.click(screen.getByRole('button', { name: '退出登录' }))
  await screen.findByRole('button', { name: '登录' })
  await user.type(screen.getByLabelText('用户名'), 'second-reader')
  await user.type(screen.getByLabelText('密码'), 'password')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText('新身份文档')
  const count = fetchMock.mock.calls.length
  await act(async () => old.resolve(outcome === 'success' ? json({ ...catalogDocument, name: '迟到旧文档' })
    : outcome === 'expired' ? problem('SESSION_EXPIRED', '请先登录', 401)
      : outcome === 'restricted' ? problem('PASSWORD_CHANGE_REQUIRED', '请改密', 403) : problem('CATALOG_READ_FAILED', '故障', 503)))
  expect(screen.getByText('second-reader')).toBeTruthy()
  expect(screen.getByText('新身份文档')).toBeTruthy()
  expect(screen.queryByText('迟到旧文档')).toBeNull()
  expect(screen.queryByRole('button', { name: '登录' })).toBeNull()
  expect(screen.queryByRole('heading', { name: '设置新密码' })).toBeNull()
  expect(fetchMock).toHaveBeenCalledTimes(count)
})

test.each([[500, 'SESSION_EXPIRED'], [500, 'AUTHENTICATION_REQUIRED'], [503, 'SESSION_READ_FAILED']])('待改密后的身份重读 %s %s 撤下目录并允许手动核对', async (status, code) => {
  window.history.replaceState(null, '', `#/catalog/${catalogApiId}`)
  const restored = pendingReply()
  let identityReads = 0
  let catalogReads = 0
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return ++identityReads === 2 ? restored.promise : Promise.resolve(json(reader))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === `/api/catalog/${catalogApiId}`) return Promise.resolve(++catalogReads === 2
      ? problem('PASSWORD_CHANGE_REQUIRED', '请改密', 403) : json(catalogDocument))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByText('库存查询')
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  await screen.findByText('正在读取登录状态…')
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
  await act(async () => restored.resolve(problem(code, '身份重读故障', status)))
  await screen.findByRole('button', { name: '重试读取登录状态' })
  expect(screen.queryByRole('form', { name: '登录' })).toBeNull()
  expect(screen.queryByText('登录已过期，请重新登录')).toBeNull()
  expect(catalogReads).toBe(2)
  await user.click(screen.getByRole('button', { name: '重试读取登录状态' }))
  await screen.findByText('库存查询')
  expect(identityReads).toBe(3)
  expect(catalogReads).toBe(3)
})

test.each(['restricted', 'expired', 'unauthenticated'])('目录待改密拒绝后按真实身份读取结果 %s 恢复', async outcome => {
  let identityReads = 0
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(++identityReads === 1 ? json(reader)
      : outcome === 'restricted' ? json({ ...reader, mustChangePassword: true })
        : problem(outcome === 'expired' ? 'SESSION_EXPIRED' : 'AUTHENTICATION_REQUIRED', '请先登录', 401))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === '/api/catalog') return Promise.resolve(problem('PASSWORD_CHANGE_REQUIRED', '请改密', 403))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByRole('button', { name: outcome === 'restricted' ? '设置新密码' : '登录' })
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
  expect(identityReads).toBe(2)
})

test('StrictMode 初次挂载的身份回应不能注销第二次挂载的用户', async () => {
  const oldIdentity = pendingReply()
  let identityReads = 0
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return ++identityReads === 1 ? oldIdentity.promise : Promise.resolve(json(reader))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === '/api/catalog') return Promise.resolve(json({ items: [{ apiId: catalogApiId, name: '库存查询' }], nextAfter: null }))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<StrictMode><App /></StrictMode>)
  await screen.findByRole('link', { name: `库存查询 · ${catalogApiId}` })
  const count = fetchMock.mock.calls.length
  await act(async () => oldIdentity.resolve(problem('SESSION_EXPIRED', '请重新登录', 401)))
  expect(screen.getByText('reader')).toBeTruthy()
  expect(screen.getByRole('link', { name: `库存查询 · ${catalogApiId}` })).toBeTruthy()
  expect(screen.queryByRole('button', { name: '登录' })).toBeNull()
  expect(fetchMock).toHaveBeenCalledTimes(count)
})

test.each([
  ['204', undefined],
  ['缺少待改密状态', { user: reader.user, expiresAt: reader.expiresAt }],
  ['空用户', { ...reader, user: null }],
  ['错误角色', { ...reader, user: { ...reader.user, role: 'OWNER' } }],
  ['错误用户名', { ...reader, user: { ...reader.user, username: 1 } }],
  ['错误用户编号', { ...reader, user: { ...reader.user, id: null } }],
  ['错误待改密状态', { ...reader, mustChangePassword: 'false' }],
  ['缺少到期时间', { user: reader.user, mustChangePassword: false }],
])('无效身份成功响应 %s 保持可重试且不打开目录', async (_name, body) => {
  const fetchMock = vi.fn().mockResolvedValueOnce(body === undefined ? new Response(null, { status: 204 }) : json(body))
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByRole('button', { name: '重试读取登录状态' })
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
  expect(fetchMock.mock.calls).toEqual([['/api/auth/me', undefined]])
})

test.each([['204', undefined], ['缺少待改密状态', { user: reader.user, expiresAt: reader.expiresAt }]])('登录的无效成功响应 %s 保留登录表单且不打开目录', async (_name, body) => {
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(problem('AUTHENTICATION_REQUIRED', '请登录', 401))
    if (path === '/api/auth/csrf') return Promise.resolve(json(token))
    if (path === '/api/auth/login') return Promise.resolve(body === undefined ? new Response(null, { status: 204 }) : json(body))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  const user = userEvent.setup()
  await user.type(await screen.findByLabelText('用户名'), 'reader')
  await user.type(screen.getByLabelText('密码'), 'password')
  await user.click(screen.getByRole('button', { name: '登录' }))
  await screen.findByText('未能完成登录，请检查连接后重试。')
  expect(screen.getByRole('button', { name: '登录' })).toBeTruthy()
  expect(screen.queryByRole('region', { name: 'API 目录' })).toBeNull()
  expect(fetchMock.mock.calls.some(([path]) => path.startsWith('/api/catalog'))).toBe(false)
})
