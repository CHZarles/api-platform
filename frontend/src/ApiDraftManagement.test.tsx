import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'
import type { DraftDetail } from './apiDrafts'
import type { Identity } from './auth'

const id = '8836246c-f58c-4c17-bd79-a3ab963c9383'
const identity: Identity = { user: { id: '1', username: 'admin', role: 'ADMIN' }, expiresAt: '2026-12-09T00:00:00Z', mustChangePassword: false }
const secondId = 'c7553ff1-950a-4649-88f9-c6ca58352157'
const token = { headerName: 'X-CSRF-TOKEN', token: 'test-token' }
const draft: DraftDetail = { id, name: '库存查询', status: 'DRAFT' }
const problem = (code: string, status = 503) => Response.json({ code, message: code }, { status })

function deferred() {
  let resolve: (response: Response) => void = () => { throw new Error('Not initialized') }
  const promise = new Promise<Response>(resolved => { resolve = resolved })
  return { promise, resolve }
}

function setup(hash: string, handler: (path: string, options?: RequestInit) => Promise<Response>, current = identity) {
  window.history.replaceState(null, '', `/${hash}`)
  const drafts = vi.fn(handler)
  const fetchMock = vi.fn((path: string, options?: RequestInit) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(current))
    if (path === '/api/auth/csrf') return Promise.resolve(Response.json(token))
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    return drafts(path, options)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  return { drafts, fetchMock, user: userEvent.setup() }
}

function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  window.history.replaceState(null, '', '/')
})

test.each(['detail', 'check'])('刷新 %s 在身份恢复后立即读取，不等待 CSRF', async mode => {
  window.history.replaceState(null, '', `/#/drafts/${mode === 'check' ? 'check/' : ''}${id}`)
  vi.stubGlobal('fetch', vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(identity))
    if (path === '/api/auth/csrf') return new Promise<Response>(() => {})
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    return Promise.resolve(Response.json({ id, name: '库存查询', status: 'DRAFT' }))
  }))
  render(<App />)
  expect(await screen.findByRole('heading', { name: mode === 'check' ? '核对草稿' : '草稿详情' })).toBeTruthy()
  expect(await screen.findByText('库存查询')).toBeTruthy()
  expect(screen.getByText(id)).toBeTruthy()
})

test.each(['detail', 'check'])('身份恢复失败不发送草稿请求：%s', async mode => {
  window.history.replaceState(null, '', `/#/drafts/${mode === 'check' ? 'check/' : ''}${id}`)
  const fetchMock = vi.fn(() => Promise.resolve(problem('SESSION_READ_FAILED')))
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByRole('button', { name: '重试读取登录状态' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  expect(screen.queryByRole('heading', { name: 'API 草稿' })).toBeNull()
})

test.each([
  { ...identity, user: { ...identity.user, role: 'USER' } } satisfies Identity,
  { ...identity, mustChangePassword: true },
])('受限身份直接打开详情不读取草稿', async current => {
  const { drafts } = setup(`#/drafts/${id}`, async () => Response.json(draft), current)
  await screen.findByRole('heading', { name: current.mustChangePassword ? '设置新密码' : '控制台' })
  expect(drafts).not.toHaveBeenCalled()
  expect(screen.queryByRole('heading', { name: 'API 草稿' })).toBeNull()
})

test('首次仅名称保存先保留核对地址，成功详情使用同一编号', async () => {
  let created = ''
  const { drafts, user } = setup('#/drafts/new', async (_, options) => {
    const input = JSON.parse(String(options?.body))
    created = input.id
    expect(window.location.hash).toBe(`#/drafts/check/${created}`)
    expect(input).toEqual({ id: created, name: '库存查询' })
    return Response.json({ ...input, status: 'DRAFT' }, { status: 201 })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('库存查询')
  expect(window.location.hash).toBe(`#/drafts/${created}`)
  expect(screen.getByText(created)).toBeTruthy()
  expect(drafts).toHaveBeenCalledTimes(1)
})

test('全字段和部分定义按原值保存，详情以纯文本显示 false、大整数及 null 示例', async () => {
  const requestExample = 'null'
  const responseExample = '{\n "count":9007199254740993, "html":"<b>原文</b>"\n}'
  const { drafts, user } = setup('#/drafts/new', async (_, options) => Response.json({ ...JSON.parse(String(options?.body)), status: 'DRAFT' }, { status: 201 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  fill('说明', '按仓库\n查库存')
  await user.selectOptions(screen.getByLabelText('HTTP 方法'), 'GET')
  fill('上游地址', 'http://127.0.0.1:18082')
  fill('上游路径', '/stock')
  await user.click(screen.getByRole('button', { name: '添加输入字段' }))
  await user.selectOptions(screen.getByLabelText('位置'), 'QUERY')
  fill('字段名称', 'warehouse')
  await user.selectOptions(screen.getByLabelText('类型'), 'STRING')
  await user.selectOptions(screen.getByLabelText('必填'), 'false')
  await user.click(screen.getByRole('button', { name: '添加输入字段' }))
  await user.selectOptions(screen.getByLabelText('上游认证'), 'NONE')
  fill('超时（秒）', '5')
  fill('请求示例', requestExample)
  fill('响应示例', responseExample)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(JSON.parse(String(drafts.mock.calls[0][1]?.body))).toMatchObject({
    name: '库存查询', description: '按仓库\n查库存', method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:18082', upstreamPath: '/stock',
    inputFields: [{ location: 'QUERY', name: 'warehouse', type: 'STRING', required: false }, {}],
    upstreamAuth: 'NONE', timeoutSeconds: 5, requestExample, responseExample,
  })
  expect(screen.getByText('false')).toBeTruthy()
  expect(screen.getByText('null')).toBeTruthy()
  expect(screen.getByText(/9007199254740993/).textContent).toBe(responseExample)
  expect(document.querySelector('b')).toBeNull()
  expect(screen.getByRole('heading', { name: '字段 2' })).toBeTruthy()
})

test.each(['9'.repeat(400), '0', '121', '-1', '1.5', '1e2'])('超时无效时保留输入、定位错误且不发送创建：%s', async timeout => {
  const { drafts, user } = setup('#/drafts/new', async (_, options) => Response.json({ ...JSON.parse(String(options?.body)), status: 'DRAFT' }, { status: 201 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  fill('超时（秒）', timeout)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  const error = await screen.findByText('请输入 1 至 120 的整数。')
  const field = screen.getByLabelText<HTMLInputElement>('超时（秒）')
  expect(field.value).toBe(timeout)
  expect(field.getAttribute('aria-invalid')).toBe('true')
  expect(field.getAttribute('aria-describedby')).toBe(error.id)
  expect(window.location.hash).toBe('#/drafts/new')
  expect(drafts).not.toHaveBeenCalled()
})

test.each([1, 120])('超时有效边界按整数保存并显示详情：%s', async timeout => {
  const { drafts, user } = setup('#/drafts/new', async (_, options) => Response.json({ ...JSON.parse(String(options?.body)), status: 'DRAFT' }, { status: 201 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  fill('超时（秒）', String(timeout))
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(screen.getByText(String(timeout))).toBeTruthy()
  expect(drafts).toHaveBeenCalledTimes(1)
  expect(JSON.parse(String(drafts.mock.calls[0][1]?.body)).timeoutSeconds).toBe(timeout)
})

test('字段错误保留输入并定位名称、地址和数组成员，手动重提沿用编号', async () => {
  const { drafts, user } = setup('#/drafts/new', async (_, options) => {
    if (drafts.mock.calls.length === 1) return Response.json({ code: 'VALIDATION_FAILED', message: '请检查草稿字段。', errors: [
      { field: 'name', message: '请输入名称。' }, { field: 'upstreamBaseUrl', message: '请输入含主机的地址。' }, { field: 'inputFields[0].required', message: '请选择布尔值。' },
    ] }, { status: 400 })
    return Response.json({ ...JSON.parse(String(options?.body)), status: 'DRAFT' }, { status: 201 })
  })
  await screen.findByLabelText('API 名称')
  fill('上游地址', 'broken')
  await user.click(screen.getByRole('button', { name: '添加输入字段' }))
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('请输入名称。')
  for (const [label, message] of [['API 名称', '请输入名称。'], ['上游地址', '请输入含主机的地址。'], ['必填', '请选择布尔值。']]) {
    expect(screen.getByLabelText(label).getAttribute('aria-describedby')).toBe(screen.getByText(message).id)
  }
  expect(screen.getByLabelText<HTMLInputElement>('上游地址').value).toBe('broken')
  expect(window.location.hash).toBe('#/drafts/new')
  fill('API 名称', '库存查询')
  fill('上游地址', '')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('库存查询')
  expect(JSON.parse(String(drafts.mock.calls[0][1]?.body)).id).toBe(JSON.parse(String(drafts.mock.calls[1][1]?.body)).id)
})

test.each(['lost', 'DRAFT_CREATE_OUTCOME_UNKNOWN', 'DRAFT_ID_EXISTS'])('未知或冲突 %s 只核对原编号，404 后仍仅手动 GET', async code => {
  const { drafts, user } = setup('#/drafts/new', async (_, options) => {
    if (options?.method === 'POST') {
      if (code === 'lost') throw new TypeError('response lost')
      return problem(code, code === 'DRAFT_ID_EXISTS' ? 409 : 503)
    }
    return problem('DRAFT_NOT_FOUND', 404)
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  await user.dblClick(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('本次尚未查到此编号，请稍后重新核对。')
  const original = JSON.parse(String(drafts.mock.calls[0][1]?.body)).id
  expect(window.location.hash).toBe(`#/drafts/check/${original}`)
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull()
  await user.click(screen.getByRole('button', { name: '重新核对' }))
  await screen.findByText('本次尚未查到此编号，请稍后重新核对。')
  expect(drafts.mock.calls.map(([path, options]) => [path, options?.method ?? 'GET'])).toEqual([
    ['/api/admin/api-drafts', 'POST'], [`/api/admin/api-drafts/${original}`, 'GET'], [`/api/admin/api-drafts/${original}`, 'GET'],
  ])
})

test.each([
  [200, draft], [201, { ...draft, id: secondId }], [201, { ...draft, inputFields: [null] }],
  [201, { ...draft, timeoutSeconds: '5' }], [201, { ...draft, responseExample: {} }], [201, { id }],
])('无效创建回执不宣称成功并转为核对：%s %j', async (status, receipt) => {
  const { drafts, user } = setup('#/drafts/new', async (_, options) => options?.method === 'POST'
    ? Response.json({ ...receipt, id: receipt.id === secondId ? secondId : JSON.parse(String(options.body)).id }, { status }) : problem('DRAFT_READ_FAILED'))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('暂时无法读取草稿，请重试。')
  expect(screen.getByRole('heading', { name: '核对草稿' })).toBeTruthy()
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
})

test('令牌尚未就绪时可填写新草稿，但不能保存', async () => {
  window.history.replaceState(null, '', '/#/drafts/new')
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(identity))
    if (path === '/api/auth/csrf') return new Promise<Response>(() => {})
    return Promise.resolve(Response.json({ users: [] }))
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByLabelText('API 名称')
  fill('API 名称', '等待令牌')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(true)
  expect(fetchMock.mock.calls.some(([path]) => path === '/api/admin/api-drafts')).toBe(false)
})

test('无法写入或核实核对地址时不发送创建', async () => {
  const { drafts, user } = setup('#/drafts/new', async () => Response.json(draft))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  vi.spyOn(window.history, 'replaceState').mockImplementation(() => {})
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('无法保留核对地址，本次未发送，请重试。')
  expect(drafts).not.toHaveBeenCalled()
})

test('确认未保存与 CSRF 恢复均保留原输入，令牌获取后等待手动保存', async () => {
  const { drafts, fetchMock, user } = setup('#/drafts/new', async (_, options) => {
    const count = drafts.mock.calls.length
    if (count === 1) return problem('DRAFT_CREATE_FAILED')
    if (count === 2) return problem('CSRF_TOKEN_INVALID', 403)
    return Response.json({ ...JSON.parse(String(options?.body)), status: 'DRAFT' }, { status: 201 })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('本次未保存。DRAFT_CREATE_FAILED')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('页面验证信息已更新或待重试获取，请手动保存。')
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('库存查询')
  expect(drafts).toHaveBeenCalledTimes(2)
  expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/csrf')).toHaveLength(2)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('库存查询')
  expect(drafts).toHaveBeenCalledTimes(3)
})

test.each(['success', 'unknown'])('CSRF 恢复后手动重提清除旧全局提示，第二次结果为 %s', async outcome => {
  const second = deferred()
  let savedId = ''
  const { drafts, fetchMock, user } = setup('#/drafts/new', async (_, options) => {
    if (options?.method === 'POST') {
      savedId = JSON.parse(String(options.body)).id
      return drafts.mock.calls.filter(([, request]) => request?.method === 'POST').length === 1
        ? problem('CSRF_TOKEN_INVALID', 403) : second.promise
    }
    return Response.json({ ...draft, id: savedId })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '库存查询')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('页面验证信息已更新或待重试获取，请手动保存。')
  expect(screen.getByText('页面验证信息已更新，请重新提交')).toBeTruthy()
  expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/csrf')).toHaveLength(2)
  expect(drafts).toHaveBeenCalledTimes(1)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  expect(screen.queryByText('页面验证信息已更新，请重新提交')).toBeNull()
  await act(async () => second.resolve(outcome === 'success'
    ? Response.json({ ...draft, id: savedId }, { status: 201 }) : problem('DRAFT_CREATE_OUTCOME_UNKNOWN')))
  await screen.findByRole('heading', { name: outcome === 'success' ? '草稿详情' : '核对草稿' })
  await screen.findByText('库存查询')
  expect(screen.queryByText('页面验证信息已更新，请重新提交')).toBeNull()
  expect(window.location.hash).toBe(`#/drafts/${outcome === 'unknown' ? 'check/' : ''}${savedId}`)
  if (outcome === 'unknown') {
    expect(screen.getByText('暂时无法确认此次保存，请按编号核对。')).toBeTruthy()
    expect(screen.getByText('已查到此编号的草稿。')).toBeTruthy()
  }
  const posts = drafts.mock.calls.filter(([, options]) => options?.method === 'POST')
  expect(posts).toHaveLength(2)
  expect(posts.map(([, options]) => JSON.parse(String(options?.body)).id)).toEqual([savedId, savedId])
  expect(drafts).toHaveBeenCalledTimes(outcome === 'success' ? 2 : 3)
})

test('同名草稿以完整编号区分，列表失败可重读，下一页使用服务端游标', async () => {
  const { drafts, user } = setup('#/drafts', async path => {
    if (drafts.mock.calls.length === 1) return problem('DRAFT_READ_FAILED')
    if (path.includes('?after=')) return Response.json({ items: [{ ...draft, id: secondId }], nextAfter: null })
    if (path.endsWith(secondId)) return Response.json({ ...draft, id: secondId, description: '第二份' })
    return Response.json({ items: [draft, { ...draft, id: secondId }], nextAfter: secondId })
  })
  await screen.findByText('暂时无法读取草稿列表，请重试。')
  expect(screen.queryByText('暂无草稿')).toBeNull()
  await user.click(screen.getByRole('button', { name: '刷新草稿列表' }))
  await screen.findByRole('link', { name: `库存查询 · ${id}` })
  expect(screen.getByRole('link', { name: `库存查询 · ${secondId}` })).toBeTruthy()
  await user.click(screen.getByRole('button', { name: '下一页草稿' }))
  await waitFor(() => expect(drafts).toHaveBeenCalledWith(`/api/admin/api-drafts?after=${secondId}`, undefined))
  await user.click(screen.getByRole('link', { name: `库存查询 · ${secondId}` }))
  await screen.findByText('第二份')
})

test('切换编号后旧详情或旧 401 不覆盖当前页面和身份', async () => {
  const old = deferred()
  const { user, drafts } = setup(`#/drafts/${id}`, async path => path.endsWith(id) ? old.promise : Response.json({ ...draft, id: secondId, description: '当前详情' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  await act(async () => { window.location.hash = `#/drafts/${secondId}` })
  await screen.findByText('当前详情')
  await act(async () => old.resolve(problem('AUTHENTICATION_REQUIRED', 401)))
  expect(screen.getByText('当前详情')).toBeTruthy()
  expect(screen.getByRole('heading', { name: '控制台' })).toBeTruthy()
  await user.click(screen.getByRole('button', { name: '重新读取草稿' }))
  await screen.findByText('当前详情')
  expect(drafts).toHaveBeenCalledTimes(3)
})

test('失权后立即撤下输入，重新读取身份后普通用户没有草稿入口', async () => {
  const { drafts, fetchMock, user } = setup('#/drafts/new', async () => problem('ADMIN_REQUIRED', 403))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '敏感配置')
  fetchMock.mockImplementation((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json({ ...identity, user: { ...identity.user, role: 'USER' } }))
    if (path === '/api/auth/csrf') return Promise.resolve(Response.json(token))
    return drafts(path)
  })
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('普通用户')
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(screen.queryByRole('heading', { name: 'API 草稿' })).toBeNull()
  expect(screen.queryByText('敏感配置')).toBeNull()
})

test('详情和核对冷启动从服务读取，读取故障只重试 GET', async () => {
  const { drafts, user } = setup(`#/drafts/check/${id}`, async () => drafts.mock.calls.length === 1 ? problem('DRAFT_READ_FAILED') : Response.json(draft))
  await screen.findByText('暂时无法读取草稿，请重试。')
  await user.click(screen.getByRole('button', { name: '重新核对' }))
  await screen.findByText('已查到此编号的草稿。')
  expect(screen.getByText('库存查询')).toBeTruthy()
  expect(drafts.mock.calls.every(([, options]) => options === undefined)).toBe(true)
})

test('退出并登录新身份后，旧草稿 401 不清除新会话', async () => {
  const old = deferred()
  let readCount = 0
  const { fetchMock, drafts, user } = setup(`#/drafts/${id}`, async () => ++readCount === 1 ? old.promise : Response.json(draft))
  await screen.findByRole('heading', { name: '草稿详情' })
  fetchMock.mockImplementation((path: string, options?: RequestInit) => {
    if (path === '/api/auth/logout') return Promise.resolve(new Response(null, { status: 204 }))
    if (path === '/api/auth/login') return Promise.resolve(Response.json({ ...identity, user: { ...identity.user, username: 'new-admin' } }))
    if (path === '/api/auth/csrf') return Promise.resolve(Response.json(token))
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    return drafts(path, options)
  })
  await user.click(screen.getByRole('button', { name: '退出登录' }))
  const login = within(await screen.findByRole('form', { name: '登录' }))
  await user.type(login.getByLabelText('用户名'), 'new-admin')
  await user.type(login.getByLabelText('密码'), 'example-password')
  await user.click(login.getByRole('button', { name: '登录' }))
  await screen.findByText('new-admin')
  await screen.findByText('库存查询')
  await act(async () => old.resolve(problem('AUTHENTICATION_REQUIRED', 401)))
  expect(screen.getByText('new-admin')).toBeTruthy()
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '退出登录' }).disabled).toBe(false)
})

test('合法的 Unicode 非空白名称回执不会误判为未知', async () => {
  const { user } = setup('#/drafts/new', async (_, options) => Response.json({ ...JSON.parse(String(options?.body)), status: 'DRAFT' }, { status: 201 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '\uFEFF')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(window.location.hash).toMatch(/^#\/drafts\/[0-9a-f-]{36}$/)
})

test('旧身份令牌恢复与延迟 401 不解除新登录的等待状态或覆盖新令牌', async () => {
  const oldToken = deferred()
  const oldRead = deferred()
  const loginResponse = deferred()
  let tokenCount = 0
  let meCount = 0
  vi.stubGlobal('fetch', vi.fn((path: string, options?: RequestInit) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(++meCount === 1 ? identity : { ...identity, user: { ...identity.user, username: 'new-admin' } }))
    if (path === '/api/auth/csrf') return ++tokenCount === 2 ? oldToken.promise : Promise.resolve(Response.json({ ...token, token: `token-${tokenCount}` }))
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    if (path === '/api/auth/logout') return Promise.resolve(new Response(null, { status: 204 }))
    if (path === '/api/auth/login') return loginResponse.promise
    if (path === '/api/admin/api-drafts' && options?.method === 'POST') return Promise.resolve(problem('CSRF_TOKEN_INVALID', 403))
    return oldRead.promise
  }))
  window.history.replaceState(null, '', '/#/drafts/new')
  const user = userEvent.setup()
  render(<App />)
  await screen.findByLabelText('API 名称')
  fill('API 名称', '旧输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await waitFor(() => expect(tokenCount).toBe(2))
  await act(async () => { window.location.hash = `#/drafts/${id}` })
  await screen.findByRole('heading', { name: '草稿详情' })
  await act(async () => oldRead.resolve(problem('AUTHENTICATION_REQUIRED', 401)))
  await screen.findByRole('heading', { name: '登录' })
  fill('用户名', 'new-admin')
  fill('密码', 'new-password')
  await user.click(screen.getByRole('button', { name: '登录' }))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '登录' }).disabled).toBe(true)
  await act(async () => oldToken.resolve(Response.json({ ...token, token: 'stale-token' })))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '登录' }).disabled).toBe(true)
  await act(async () => loginResponse.resolve(Response.json({ ...identity, user: { ...identity.user, username: 'new-admin' } })))
  await screen.findByText('new-admin')
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '退出登录' }).disabled).toBe(false))
})

test('hash 路由离开后旧成功详情不能覆盖新页面，返回新建不恢复旧输入', async () => {
  const old = deferred()
  const { user } = setup(`#/drafts/${id}`, async path => path.endsWith(id) ? old.promise : Response.json({ items: [], nextAfter: null }))
  await screen.findByRole('heading', { name: '草稿详情' })
  await user.click(screen.getByRole('link', { name: '草稿列表' }))
  await screen.findByText('暂无草稿')
  await act(async () => old.resolve(Response.json({ ...draft, description: '过期内容' })))
  expect(screen.queryByText('过期内容')).toBeNull()
  await user.click(screen.getByRole('link', { name: '新建 API 草稿' }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '临时输入')
  await user.click(screen.getByRole('link', { name: '草稿列表' }))
  await screen.findByText('暂无草稿')
  await user.click(screen.getByRole('link', { name: '新建 API 草稿' }))
  expect((await screen.findByLabelText<HTMLInputElement>('API 名称')).value).toBe('')
})
