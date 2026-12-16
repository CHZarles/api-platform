import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'
import type { DraftDetail } from './apiDrafts'
import { AuthError, type Identity } from './auth'

const id = '8836246c-f58c-4c17-bd79-a3ab963c9383'
const identity: Identity = { user: { id: '1', username: 'admin', role: 'ADMIN' }, expiresAt: '2026-12-09T00:00:00Z', mustChangePassword: false }
const secondId = 'c7553ff1-950a-4649-88f9-c6ca58352157'
const token = { headerName: 'X-CSRF-TOKEN', token: 'test-token' }
const draft: DraftDetail = { id, name: '库存查询', status: 'DRAFT' }
const problem = (code: string, status = 503) => Response.json({ code, message: code, request_id: 'test-request' }, { status })

function deferred() {
  let resolve: (response: Response) => void = () => { throw new Error('Not initialized') }
  const promise = new Promise<Response>(resolved => { resolve = resolved })
  return { promise, resolve }
}

function setup(hash: string, handler: (path: string, options?: RequestInit) => Promise<Response>, current = identity, publication = false) {
  window.history.replaceState(null, '', `/${hash}`)
  const drafts = vi.fn(handler)
  const fetchMock = vi.fn((path: string, options?: RequestInit) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(current))
    if (path === '/api/auth/csrf') return Promise.resolve(Response.json(token))
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    if (path.endsWith('/publication') && !publication) return Promise.resolve(problem('DRAFT_NOT_PUBLISHED', 404))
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

test('直接打开发布检查必须先读来源和明确未发布状态，只手动发布已保存修订', async () => {
  const complete = { ...draft, method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:18082', upstreamPath: '/stock', inputFields: [], upstreamAuth: 'NONE' }
  const version = { apiId: secondId, versionNumber: 1, sourceDraftId: id, sourceRevision: 2, configuration: { ...complete, id: undefined, status: undefined, timeoutSeconds: 30, timeoutDefaulted: true } }
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (path.endsWith('/edit')) return Response.json({ draft: complete, revision: 2 })
    if (!options) return problem('DRAFT_NOT_PUBLISHED', 404)
    expect(window.location.hash).toBe(`#/drafts/${id}/publication`)
    expect(JSON.parse(String(options.body))).toEqual({ revision: 2 })
    return Response.json(version)
  }, identity, true)
  await screen.findByRole('heading', { name: '首次发布检查' })
  await user.click(await screen.findByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(screen.getByText(secondId)).toBeTruthy()
  expect(screen.getByText('30 秒（默认值）')).toBeTruthy()
  expect(drafts.mock.calls.map(([path, options]) => [path, options?.method ?? 'GET'])).toEqual([
    [`/api/admin/api-drafts/${id}/edit`, 'GET'], [`/api/admin/api-drafts/${id}/publication`, 'GET'], [`/api/admin/api-drafts/${id}/publication`, 'POST'],
  ])
})

const published = {
  apiId: secondId, versionNumber: 1, sourceDraftId: id, sourceRevision: 2,
  configuration: { name: draft.name, method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:18082', upstreamPath: '/stock',
    inputFields: [], upstreamAuth: 'NONE', timeoutSeconds: 30, timeoutDefaulted: true },
}

test.each(['detail', 'edit', 'publish'])('已有版本的来源只读，不能按旧 DRAFT 状态编辑或发布：%s', async mode => {
  const { drafts } = setup(`#/drafts/${id}${mode === 'detail' ? '' : `/${mode}`}`, async path => path.endsWith('/publication')
    ? Response.json(published) : Response.json(mode === 'detail' ? draft : { draft, revision: 2 }), identity, true)
  await screen.findByText('此来源已有配置版本 1')
  expect(screen.getByRole('link', { name: '查看配置版本' }).getAttribute('href')).toBe(`#/drafts/${id}/publication`)
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(screen.queryByRole('link', { name: '修改草稿' })).toBeNull()
  const publish = screen.queryByRole<HTMLButtonElement>('button', { name: '首次发布' })
  if (publish) expect(publish.disabled).toBe(true)
  expect(drafts.mock.calls.every(([, options]) => !options)).toBe(true)
})

test.each(['detail', 'edit', 'publish'])('未知发布读取保留已读来源并禁止写入：%s', async mode => {
  const { drafts } = setup(`#/drafts/${id}${mode === 'detail' ? '' : `/${mode}`}`, async path => path.endsWith('/publication')
    ? problem('DRAFT_NOT_PUBLISHED', 503) : Response.json(mode === 'detail' ? draft : { draft, revision: 2 }), identity, true)
  await screen.findByText('暂时无法读取发布结果，请重新读取。当前来源只读。')
  expect(screen.getByText(draft.name)).toBeTruthy()
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(screen.queryByRole('link', { name: '修改草稿' })).toBeNull()
  if (mode === 'publish') expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
  expect(drafts.mock.calls.every(([, options]) => !options)).toBe(true)
})

test.each([undefined, '', ' \t', 42])('未发布错误缺少有效请求编号时来源只读：%j', async requestId => {
  const { drafts } = setup(`#/drafts/${id}/publish`, async path => path.endsWith('/publication')
    ? Response.json({ code: 'DRAFT_NOT_PUBLISHED', message: '未发布', request_id: requestId }, { status: 404 })
    : Response.json({ draft, revision: 2 }), identity, true)
  await screen.findByText('暂时无法读取发布结果，请重新读取。当前来源只读。')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
  expect(screen.queryByRole('link', { name: '修改来源草稿' })).toBeNull()
  expect(drafts.mock.calls.every(([, options]) => !options)).toBe(true)
})

test.each(['source', 'publication'])('成组读取任一身份拒绝清除整页并停止剩余加载：%s', async failed => {
  const { drafts, fetchMock } = setup(`#/drafts/${id}/publish`, async path => failed === 'source' || path.endsWith('/publication')
    ? problem('ADMIN_REQUIRED', 403) : Response.json({ draft, revision: 2 }), identity, true)
  const initial = fetchMock.getMockImplementation()!
  fetchMock.mockImplementation((path, options) => path === '/api/auth/me'
    ? Promise.resolve(Response.json({ ...identity, user: { ...identity.user, role: 'USER' } })) : initial(path, options))
  await waitFor(() => expect(drafts).toHaveBeenCalled())
  await waitFor(() => expect(screen.queryByRole('heading', { name: '首次发布检查' })).toBeNull())
  expect(screen.queryByText(draft.name)).toBeNull()
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(drafts.mock.calls.map(([path]) => path)).toEqual(failed === 'source' ? [`/api/admin/api-drafts/${id}/edit`]
    : [`/api/admin/api-drafts/${id}/edit`, `/api/admin/api-drafts/${id}/publication`])
})

test.each([
  [503, 'DRAFT_PUBLISH_OUTCOME_UNKNOWN'], [500, 'CSRF_TOKEN_INVALID'], [503, 'DRAFT_NOT_PUBLISHED'], [409, 'DRAFT_NOT_PUBLISHABLE'],
])('发布非契约拒绝仅 GET 核对，不刷新令牌或重放：%s %s', async (status, code) => {
  let posted = false
  const { drafts, fetchMock, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) { posted = true; return problem(code, status) }
    if (path.endsWith('/edit')) return Response.json({ draft, revision: 2 })
    return posted ? Response.json(published) : problem('DRAFT_NOT_PUBLISHED', 404)
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(screen.getByText(/暂时无法确认此次发布/)).toBeTruthy()
  expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/csrf')).toHaveLength(1)
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  expect(drafts.mock.calls.filter(([path, options]) => path.endsWith('/publication') && !options)).toHaveLength(2)
  expect(window.location.hash).toBe(`#/drafts/${id}/publication`)
  await user.click(screen.getByRole('button', { name: '重新核对发布结果' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
})

test.each(['absent', 'malformed', 'failed'])('结果未知读取 %s 后仅提供手动 GET，404 不自动发布', async result => {
  let posted = false
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) { posted = true; throw new Error('receipt lost') }
    if (path.endsWith('/edit')) return Response.json({ draft, revision: 2 })
    return !posted || result === 'absent' ? problem('DRAFT_NOT_PUBLISHED', 404) : result === 'malformed' ? Response.json({}) : problem('DRAFT_PUBLICATION_READ_FAILED')
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText(result === 'absent' ? '本次尚未查到配置版本，请稍后重新核对。' : '暂时无法读取发布结果，请重试。')
  expect(screen.queryByRole('button', { name: '首次发布' })).toBeNull()
  await user.click(screen.getByRole('button', { name: '重新核对发布结果' }))
  await screen.findByText(result === 'absent' ? '本次尚未查到配置版本，请稍后重新核对。' : '暂时无法读取发布结果，请重试。')
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
})

test('发布字段拒绝列出准确行号，保留来源基线并提供修改链接', async () => {
  const { user } = setup(`#/drafts/${id}/publish`, async (path, options) => options
    ? Response.json({ code: 'DRAFT_NOT_PUBLISHABLE', message: '补齐', request_id: 'test-request', errors: [{ field: 'inputFields[0].required', code: 'REQUIRED', message: '请选择此查询字段是否必填。' }] }, { status: 422 })
    : path.endsWith('/edit') ? Response.json({ draft, revision: 2 }) : problem('DRAFT_NOT_PUBLISHED', 404), identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('inputFields[0].required：请选择此查询字段是否必填。')
  expect(screen.getByRole('link', { name: '修改来源草稿' }).getAttribute('href')).toBe(`#/drafts/${id}/edit`)
  expect(window.location.hash).toBe(`#/drafts/${id}/publish`)
})

test('P-Q1 拒绝旧修订后清除发布依据，重读新内容才可主动发布', async () => {
  let revision = 2
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) {
      if (revision === 2) { revision = 3; return problem('DRAFT_REVISION_CONFLICT', 409) }
      return Response.json({ ...published, sourceRevision: 3 })
    }
    return path.endsWith('/edit') ? Response.json({ draft: { ...draft, name: `修订-${revision}` }, revision }) : problem('DRAFT_NOT_PUBLISHED', 404)
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('草稿已修改，请重新查看已保存内容后再发布。')
  expect(screen.queryByText('修订-2')).toBeNull()
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
  await user.click(screen.getByRole('button', { name: '重新查看已保存内容' }))
  await screen.findByText('修订-3')
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(drafts.mock.calls.filter(([, options]) => options).map(([, options]) => JSON.parse(String(options?.body)).revision)).toEqual([2, 3])
})

test.each(['SESSION_READ_FAILED', 'ACCOUNT_STATUS_READ_FAILED'])('发布前身份读取失败须手动重读来源和状态，恢复前禁止操作：%s', async code => {
  const source = deferred()
  const status = deferred()
  let posts = 0
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) return ++posts === 1 ? problem(code) : Response.json({ ...published, sourceRevision: 3 })
    if (path.endsWith('/edit')) return posts ? source.promise : Response.json({ draft, revision: 2 })
    return posts ? status.promise : problem('DRAFT_NOT_PUBLISHED', 404)
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('本次发布未完成，请恢复读取后手动发布。')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
  expect(screen.queryByText(draft.name)).toBeNull()
  expect(drafts.mock.calls).toHaveLength(3)
  await user.click(screen.getByRole('button', { name: '重新查看已保存内容' }))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
  await act(async () => source.resolve(Response.json({ draft: { ...draft, name: '恢复读取的新内容' }, revision: 3 })))
  await screen.findByText('恢复读取的新内容')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
  expect(posts).toBe(1)
  await act(async () => status.resolve(problem('DRAFT_NOT_PUBLISHED', 404)))
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  expect(posts).toBe(1)
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(drafts.mock.calls.filter(([, options]) => options).map(([, options]) => JSON.parse(String(options?.body)).revision)).toEqual([2, 3])
})

test('确认发布回滚保留已读基线，只允许手动重提', async () => {
  let posts = 0
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) return ++posts === 1 ? problem('DRAFT_PUBLISH_FAILED') : Response.json(published)
    return path.endsWith('/edit') ? Response.json({ draft, revision: 2 }) : problem('DRAFT_NOT_PUBLISHED', 404)
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('本次发布未完成，请恢复读取后手动发布。')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false)
  expect(posts).toBe(1)
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(drafts.mock.calls.filter(([, options]) => !options)).toHaveLength(2)
})

test('发布 CSRF 403 恢复后等待手动提交，沿用修订并清除旧提示', async () => {
  let posts = 0
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) return ++posts === 1 ? problem('CSRF_TOKEN_INVALID', 403) : Response.json(published)
    return path.endsWith('/edit') ? Response.json({ draft, revision: 2 }) : problem('DRAFT_NOT_PUBLISHED', 404)
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('页面验证信息已更新或待重试获取，请手动发布。')
  expect(posts).toBe(1)
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(screen.queryByText('页面验证信息已更新，请重新提交')).toBeNull()
  expect(drafts.mock.calls.filter(([, options]) => options).map(([, options]) => JSON.parse(String(options?.body)).revision)).toEqual([2, 2])
})

test('旧页发布状态响应不能复活编辑入口', async () => {
  const pending = deferred()
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async path => path.endsWith('/edit') ? Response.json({ draft, revision: 2 }) : pending.promise, identity, true)
  await screen.findByText(draft.name)
  await user.click(screen.getByRole('link', { name: '新建 API 草稿' }))
  await screen.findByLabelText('API 名称')
  await act(async () => pending.resolve(problem('DRAFT_NOT_PUBLISHED', 404)))
  expect(screen.queryByRole('button', { name: '首次发布' })).toBeNull()
  expect(drafts.mock.calls.every(([, options]) => !options)).toBe(true)
})

test('迟到修改遇到冻结 409 停止保存并提供版本入口', async () => {
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => options
    ? problem('DRAFT_ALREADY_PUBLISHED', 409) : Response.json({ draft, revision: 2 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '未保存输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('此来源已形成配置版本，不能继续修改。')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(true)
  expect(screen.getByRole('link', { name: '查看配置版本' }).getAttribute('href')).toBe(`#/drafts/${id}/publication`)
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
})

test.each(['missing-status', 'invalid-errors', 'invalid-entry', 'invalid-json', 'missing-request-id', 'blank-request-id', 'missing-field-code', 'invalid-field-code'])('发布拒绝正文无效或状态缺失进入未知核对：%s', async malformed => {
  let posted = false
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async (path, options) => {
    if (options) {
      posted = true
      if (malformed === 'missing-status') throw new AuthError({ code: 'CSRF_TOKEN_INVALID', message: 'missing status' })
      if (malformed === 'invalid-json') return new Response('broken', { status: 422 })
      return Response.json({ code: 'DRAFT_NOT_PUBLISHABLE', message: 'invalid errors',
        request_id: malformed === 'missing-request-id' ? undefined : malformed === 'blank-request-id' ? ' ' : 'test-request',
        errors: malformed === 'invalid-errors' ? {} : malformed === 'invalid-entry' ? [null]
          : [{ field: 'method', message: '请填写此字段。', code: malformed === 'missing-field-code' ? undefined : malformed === 'invalid-field-code' ? 42 : 'REQUIRED' }],
      }, { status: 422 })
    }
    if (path.endsWith('/edit')) return Response.json({ draft, revision: 2 })
    return posted ? Response.json(published) : problem('DRAFT_NOT_PUBLISHED', 404)
  }, identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  await user.click(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('此来源已有配置版本 1')
  expect(screen.getByText(/暂时无法确认此次发布/)).toBeTruthy()
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
})

test('保留发布结果地址失败时不发送请求，双击也不发出多个 POST', async () => {
  const { drafts, user } = setup(`#/drafts/${id}/publish`, async path => path.endsWith('/edit')
    ? Response.json({ draft, revision: 2 }) : problem('DRAFT_NOT_PUBLISHED', 404), identity, true)
  await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(false))
  vi.spyOn(window.history, 'replaceState').mockImplementation(() => { throw new Error('address unavailable') })
  await user.dblClick(screen.getByRole('button', { name: '首次发布' }))
  await screen.findByText('无法保留发布结果地址，本次未发送，请重试。')
  expect(drafts.mock.calls.every(([, options]) => !options)).toBe(true)
})

test('发布检查不等待 CSRF 读取两项，令牌未就绪时不能发布', async () => {
  window.history.replaceState(null, '', `/#/drafts/${id}/publish`)
  const fetchMock = vi.fn(async (path: string) => {
    if (path === '/api/auth/me') return Response.json(identity)
    if (path === '/api/auth/csrf') return new Promise<Response>(() => {})
    if (path === '/api/admin/users') return Response.json({ users: [] })
    return path.endsWith('/edit') ? Response.json({ draft, revision: 2 }) : problem('DRAFT_NOT_PUBLISHED', 404)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByText(draft.name)
  await waitFor(() => expect(fetchMock.mock.calls.some(([path]) => path.endsWith('/publication'))).toBe(true))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '首次发布' }).disabled).toBe(true)
})

test('结果地址冷启动和刷新只 GET，发布已有修订不必等于原检查修订', async () => {
  const { drafts } = setup(`#/drafts/${id}/publication`, async () => Response.json({ ...published, configuration: { ...published.configuration, timeoutDefaulted: false } }), identity, true)
  await screen.findByText('30 秒（显式配置）')
  expect(screen.queryByText('来源草稿')).toBeNull()
  expect(drafts.mock.calls).toEqual([[`/api/admin/api-drafts/${id}/publication`, undefined]])
  cleanup()
  render(<App />)
  await screen.findByText(secondId)
  expect(drafts.mock.calls.every(([path, options]) => path.endsWith('/publication') && !options)).toBe(true)
})

test('详情重读来源后仍须等待本轮发布状态，不能恢复旧的未发布入口', async () => {
  const pending = deferred()
  let reads = 0
  const { user } = setup(`#/drafts/${id}`, async path => {
    if (!path.endsWith('/publication')) return Response.json(draft)
    return ++reads === 1 ? problem('DRAFT_NOT_PUBLISHED', 404) : pending.promise
  }, identity, true)
  await screen.findByRole('link', { name: '修改草稿' })
  await user.click(screen.getByRole('button', { name: '重新读取草稿' }))
  await waitFor(() => expect(reads).toBe(2))
  expect(screen.queryByRole('link', { name: '修改草稿' })).toBeNull()
  expect(screen.queryByRole('link', { name: '首次发布检查' })).toBeNull()
  await act(async () => pending.resolve(Response.json(published)))
  await screen.findByRole('link', { name: '查看配置版本' })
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

test('编辑先读取基线，原编号保存成功切普通详情，刷新继续读取普通详情', async () => {
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (path, options) => {
    if (options?.method === 'PUT') {
      expect(window.location.hash).toBe(`#/drafts/${id}/check-update`)
      expect(JSON.parse(String(options.body))).toEqual({ name: '修改库存', description: '说明', revision: 0 })
      return Response.json({ draft: { ...draft, name: '修改库存', description: '说明' }, revision: 1 })
    }
    return path.endsWith('/edit') ? Response.json({ draft, revision: 0 }) : Response.json({ ...draft, name: '修改库存', description: '说明' })
  })
  expect((await screen.findByLabelText<HTMLInputElement>('API 名称')).value).toBe('库存查询')
  fill('API 名称', '修改库存')
  fill('说明', '说明')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(screen.getByText('修改库存')).toBeTruthy()
  expect(window.location.hash).toBe(`#/drafts/${id}`)
  expect(screen.queryByText(/暂时无法确认/)).toBeNull()
  cleanup()
  render(<App />)
  await screen.findByText('修改库存')
  expect(drafts.mock.calls.at(-1)).toEqual([`/api/admin/api-drafts/${id}`, undefined])
  expect(screen.queryByRole('heading', { name: '核对修改结果' })).toBeNull()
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
  await screen.findByText('暂时无法读取草稿列表。')
  expect(screen.queryByText('暂无草稿')).toBeNull()
  await user.click(screen.getByRole('button', { name: '重新读取' }))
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

test.each(['edit', 'check-update'])('刷新修改页面 %s 读取编辑基线不等待 CSRF，加载完成前无表单', async mode => {
  const read = deferred()
  window.history.replaceState(null, '', `/#/drafts/${id}/${mode}`)
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(identity))
    if (path === '/api/auth/csrf') return new Promise<Response>(() => {})
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    if (path.endsWith('/publication')) return Promise.resolve(problem('DRAFT_NOT_PUBLISHED', 404))
    return read.promise
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByText('正在读取草稿…')
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  await act(async () => read.resolve(Response.json({ draft, revision: 0 })))
  if (mode === 'edit') {
    expect((await screen.findByLabelText<HTMLInputElement>('API 名称')).value).toBe(draft.name)
    expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(true)
  } else expect(await screen.findByText('当前保存内容')).toBeTruthy()
  await waitFor(() => expect(fetchMock.mock.calls.filter(([path]) => path.includes('/api-drafts'))).toEqual([
    [`/api/admin/api-drafts/${id}/edit`, undefined], [`/api/admin/api-drafts/${id}/publication`, undefined],
  ]))
})

test.each([draft, { draft }, { draft, revision: '0' }])('旧后端或缺少修订不可编辑且不猜测修订：%j', async receipt => {
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async () => Response.json(receipt))
  await screen.findByText('暂时无法读取草稿，请重试。')
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull()
  await user.click(screen.getByRole('button', { name: '重新读取草稿' }))
  await screen.findByText('暂时无法读取草稿，请重试。')
  expect(drafts.mock.calls.every(([path, options]) => path.endsWith('/edit') && !options)).toBe(true)
})

test('编辑共享全部控件和清除序列化，400 位超时保留输入且不发 PUT', async () => {
  const complete = { ...draft, description: '原说明', method: 'GET', upstreamBaseUrl: 'http://localhost', upstreamPath: '/stock', inputFields: [{ name: 'count', required: false }, {}], upstreamAuth: 'NONE', timeoutSeconds: 5, requestExample: 'null', responseExample: '{"count":9007199254740993}' }
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => {
    if (!options) return Response.json({ draft: complete, revision: 4 })
    expect(JSON.parse(String(options.body))).toEqual({ name: draft.name, inputFields: [], revision: 4 })
    return Response.json({ draft: { ...draft, inputFields: [] }, revision: 5 })
  })
  await screen.findByLabelText('API 名称')
  expect(screen.getByLabelText<HTMLSelectElement>('必填', { selector: '#draft-required-0' }).value).toBe('false')
  expect(screen.getByLabelText<HTMLTextAreaElement>('响应示例').value).toBe(complete.responseExample)
  const huge = '9'.repeat(400)
  fill('超时（秒）', huge)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  expect((await screen.findByText('请输入 1 至 120 的整数。')).id).toBe(screen.getByLabelText('超时（秒）').getAttribute('aria-describedby'))
  expect(screen.getByLabelText<HTMLInputElement>('超时（秒）').value).toBe(huge)
  expect(drafts).toHaveBeenCalledTimes(1)
  for (const field of ['说明', '上游地址', '上游路径', '超时（秒）', '请求示例', '响应示例']) fill(field, '')
  await user.selectOptions(screen.getByLabelText('HTTP 方法'), '')
  await user.selectOptions(screen.getByLabelText('上游认证'), '')
  await user.click(screen.getByRole('button', { name: '移除字段 2' }))
  await user.click(screen.getByRole('button', { name: '移除字段 1' }))
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(screen.getByText('空定义（0 项）')).toBeTruthy()
})

test.each(['lost', 'DRAFT_UPDATE_OUTCOME_UNKNOWN', 'malformed'])('修改结果未知 %s 撤下表单，仅核对当前内容且刷新不重发', async outcome => {
  let current = { ...draft, name: '稍后由别人保存', description: '不能判定本次结果' }
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => {
    if (options?.method === 'PUT') {
      if (outcome === 'lost') throw new TypeError('lost')
      return outcome === 'malformed' ? Response.json({ draft: { ...draft, name: '本次输入' }, revision: 0 }) : problem(outcome)
    }
    return Response.json({ draft: drafts.mock.calls.length === 1 ? draft : current, revision: drafts.mock.calls.length === 1 ? 0 : 2 })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '本次输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '核对修改结果' })
  await screen.findByText(current.name)
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull()
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(screen.getByText(/不能据此判定此次请求结果/)).toBeTruthy()
  expect(window.location.hash).toBe(`#/drafts/${id}/check-update`)
  current = { ...current, name: '又一次后续保存' }
  await user.click(screen.getByRole('button', { name: '重新核对' }))
  await screen.findByText(current.name)
  cleanup()
  render(<App />)
  await screen.findByText(current.name)
  expect(screen.queryByText('本次输入')).toBeNull()
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
  expect(drafts.mock.calls.filter(([, options]) => !options).every(([path]) => path === `/api/admin/api-drafts/${id}/edit`)).toBe(true)
  await user.click(screen.getByRole('link', { name: '修改草稿' }))
  expect((await screen.findByLabelText<HTMLInputElement>('API 名称')).value).toBe(current.name)
})

test.each(['DRAFT_READ_FAILED', 'DRAFT_NOT_FOUND'])('修改未知后的核对 %s 不推断未保存，只允许继续 GET', async code => {
  const read = deferred()
  let reads = 0
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => {
    if (options) throw new TypeError('lost response')
    if (++reads === 1) return Response.json({ draft, revision: 0 })
    if (reads === 2) return read.promise
    return Response.json({ draft: { ...draft, name: '当前内容' }, revision: 1 })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '本次输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '核对修改结果' })
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull()
  await act(async () => read.resolve(problem(code, code === 'DRAFT_NOT_FOUND' ? 404 : 503)))
  await screen.findByText(code === 'DRAFT_NOT_FOUND' ? '本次尚未查到此编号，请稍后重新核对。' : '暂时无法读取草稿，请重试。')
  expect(screen.getByText(/不能据此判定此次请求结果/)).toBeTruthy()
  await user.click(screen.getByRole('button', { name: '重新核对' }))
  await screen.findByText('当前内容')
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
  expect(drafts.mock.calls.filter(([, options]) => !options).every(([path]) => path.endsWith('/edit'))).toBe(true)
})

test('修订冲突保留本地输入并停用保存，读取失败可重读，对照后显式采用最新基线', async () => {
  let reads = 0
  let writes = 0
  const latest = { ...draft, name: '别人修改', description: '最新说明' }
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => {
    if (options?.method === 'PUT') {
      if (++writes === 1) return problem('DRAFT_REVISION_CONFLICT', 409)
      expect(JSON.parse(String(options.body))).toEqual({ name: '重新编辑', description: '最新说明', revision: 1 })
      return Response.json({ draft: { ...latest, name: '重新编辑' }, revision: 2 })
    }
    if (++reads === 2) return problem('DRAFT_READ_FAILED')
    return Response.json({ draft: reads === 1 ? draft : latest, revision: reads === 1 ? 0 : 1 })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '本地修改')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('草稿已被修改，请重新读取后再保存。')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(true)
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('本地修改')
  await user.click(screen.getByRole('button', { name: '重新读取草稿' }))
  await screen.findByText('暂时无法读取草稿，请重试。')
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('本地修改')
  await user.click(screen.getByRole('button', { name: '重新读取草稿' }))
  await screen.findByText('别人修改')
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('本地修改')
  expect(writes).toBe(1)
  expect(screen.getByText('按最新内容重新编辑会丢弃本地未保存输入。')).toBeTruthy()
  await user.click(screen.getByRole('button', { name: '按最新内容重新编辑' }))
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('别人修改')
  fill('API 名称', '重新编辑')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(writes).toBe(2)
  expect(drafts).toHaveBeenCalledTimes(5)
})

test.each(['DRAFT_UPDATE_FAILED', 'VALIDATION_FAILED', 'CSRF_TOKEN_INVALID'])('确认未修改 %s 保留输入及修订，CSRF 恢复后仅手动重提', async code => {
  let writes = 0
  const { drafts, fetchMock, user } = setup(`#/drafts/${id}/edit`, async (_, options) => {
    if (!options) return Response.json({ draft, revision: 3 })
    if (++writes === 1) return code === 'VALIDATION_FAILED'
      ? Response.json({ code, message: '请检查字段。', errors: [{ field: 'name', message: '名称错误。' }] }, { status: 400 }) : problem(code, code === 'CSRF_TOKEN_INVALID' ? 403 : 503)
    return Response.json({ draft: { ...draft, name: '保留输入' }, revision: 4 })
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '保留输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText(code === 'CSRF_TOKEN_INVALID' ? '页面验证信息已更新或待重试获取，请手动保存。' : code === 'VALIDATION_FAILED' ? '名称错误。' : '本次未保存。DRAFT_UPDATE_FAILED')
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('保留输入')
  expect(window.location.hash).toBe(`#/drafts/${id}/edit`)
  expect(writes).toBe(1)
  if (code === 'CSRF_TOKEN_INVALID') expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/csrf')).toHaveLength(2)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(screen.queryByText('页面验证信息已更新，请重新提交')).toBeNull()
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'PUT').map(([, options]) => JSON.parse(String(options?.body)).revision)).toEqual([3, 3])
})

test.each(['DRAFT_NOT_FOUND', 'DRAFT_REVISION_LIMIT'])('修改拒绝 %s 保留输入且禁止继续保存', async code => {
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => options ? problem(code, code === 'DRAFT_NOT_FOUND' ? 404 : 409) : Response.json({ draft, revision: 0 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '保留输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText(code === 'DRAFT_NOT_FOUND' ? '未找到此编号的草稿，不能保存修改。' : '草稿修订已达上限，无法继续修改。')
  expect(screen.getByLabelText<HTMLInputElement>('API 名称').value).toBe('保留输入')
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(true)
  expect(drafts).toHaveBeenCalledTimes(2)
})

test('修改前无法保留核对地址不发送 PUT，成功后地址恢复失败保留核对页', async () => {
  const { drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => options ? Response.json({ draft: { ...draft, name: '修改' }, revision: 1 }) : Response.json({ draft: { ...draft, name: '修改' }, revision: 0 }))
  await screen.findByLabelText('API 名称')
  const original = window.history.replaceState.bind(window.history)
  const replace = vi.spyOn(window.history, 'replaceState').mockImplementation(() => {})
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('无法保留核对地址，本次未发送，请重试。')
  expect(drafts).toHaveBeenCalledTimes(1)
  replace.mockImplementation((state, unused, url) => {
    if (url === `#/drafts/${id}`) throw new Error('cannot replace')
    original(state, unused, url)
  })
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '核对修改结果' })
  await screen.findByText('修改')
  expect(window.location.hash).toBe(`#/drafts/${id}/check-update`)
  expect(screen.queryByRole('heading', { name: '草稿详情' })).toBeNull()
  expect(screen.queryByLabelText('API 名称')).toBeNull()
  expect(drafts.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
})

test.each(['success', 'auth'])('切换草稿后旧修改 %s 不覆盖当前页及身份', async outcome => {
  const old = deferred()
  const { user } = setup(`#/drafts/${id}/edit`, async (path, options) => options ? old.promise : path.endsWith('/edit') ? Response.json({ draft, revision: 0 }) : Response.json({ ...draft, id: secondId, name: '当前草稿' }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '旧输入')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await act(async () => { window.location.hash = `#/drafts/${secondId}` })
  await screen.findByText('当前草稿')
  await act(async () => old.resolve(outcome === 'success' ? Response.json({ draft: { ...draft, name: '旧输入' }, revision: 1 }) : problem('AUTHENTICATION_REQUIRED', 401)))
  expect(screen.getByText('当前草稿')).toBeTruthy()
  expect(screen.getByRole('heading', { name: '控制台' })).toBeTruthy()
  expect(window.location.hash).toBe(`#/drafts/${secondId}`)
  expect(screen.queryByText('旧输入')).toBeNull()
})

test('修改失权后撤下敏感输入，旧请求不影响重新登录身份', async () => {
  const old = deferred()
  const { fetchMock, drafts, user } = setup(`#/drafts/${id}/edit`, async (_, options) => options ? old.promise : Response.json({ draft, revision: 0 }))
  await screen.findByLabelText('API 名称')
  fill('API 名称', '旧敏感配置')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  fetchMock.mockImplementation((path: string, options?: RequestInit) => {
    if (path === '/api/auth/logout') return Promise.resolve(new Response(null, { status: 204 }))
    if (path === '/api/auth/login') return Promise.resolve(Response.json({ ...identity, user: { ...identity.user, username: 'new-admin' } }))
    if (path === '/api/auth/csrf') return Promise.resolve(Response.json(token))
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    return drafts(path, options)
  })
  await user.click(screen.getByRole('button', { name: '退出登录' }))
  expect(screen.queryByText('旧敏感配置')).toBeNull()
  const login = within(await screen.findByRole('form', { name: '登录' }))
  await user.type(login.getByLabelText('用户名'), 'new-admin')
  await user.type(login.getByLabelText('密码'), 'example-password')
  await user.click(login.getByRole('button', { name: '登录' }))
  await screen.findByText('new-admin')
  await screen.findByText('当前保存内容')
  await act(async () => old.resolve(problem('AUTHENTICATION_REQUIRED', 401)))
  expect(screen.getByText('new-admin')).toBeTruthy()
  expect(screen.getByRole('heading', { name: '控制台' })).toBeTruthy()
  expect(screen.queryByLabelText('API 名称')).toBeNull()
})

test('发布结果页优先显示确认结果和下一步，技术详情按需展开且不产生请求', async () => {
  const { drafts, user } = setup(`#/drafts/${id}/publication`, async () => Response.json(published), identity, true)
  await screen.findByText('发布版本已确认')
  expect(screen.getByRole('heading', { name: '发布结果' })).toBeTruthy()
  expect(screen.getByText(draft.name, { exact: true })).toBeTruthy()
  expect(screen.getByText('此来源已有配置版本 1')).toBeTruthy()
  expect(screen.getByText('已确认版本存在，不代表 API 当前仍可调用。')).toBeTruthy()
  expect(screen.getByRole('link', { name: '返回草稿列表' }).getAttribute('href')).toBe('#/drafts')
  expect(screen.queryByRole('link', { name: '新建 API 草稿' })).toBeNull()
  expect(screen.queryByRole('button', { name: '首次发布' })).toBeNull()
  const snapshot = screen.getByText('完整配置快照', { exact: true })
  const metadata = screen.getByText('来源与修订信息', { exact: true })
  expect(snapshot.closest('details')?.open).toBe(false)
  expect(metadata.closest('details')?.open).toBe(false)
  await user.click(snapshot)
  await user.click(metadata)
  expect(snapshot.closest('details')?.open).toBe(true)
  expect(metadata.closest('details')?.open).toBe(true)
  expect(within(snapshot.closest('details')!).getByText('/stock', { exact: true })).toBeTruthy()
  expect(within(metadata.closest('details')!).getByText(secondId, { exact: true })).toBeTruthy()
  expect(within(metadata.closest('details')!).getByText(id, { exact: true })).toBeTruthy()
  expect(drafts.mock.calls).toEqual([[`/api/admin/api-drafts/${id}/publication`, undefined]])
})


test('编辑已有 POST Bearer 草稿时保留方法、字段位置与已配置凭据', async () => {
  const bearerDraft: DraftDetail = {
    ...draft, method: 'POST', upstreamBaseUrl: 'https://upstream.example.test', upstreamPath: '/orders/{orderId}',
    inputFields: [
      { location: 'PATH', name: 'orderId', type: 'STRING', required: true },
      { location: 'BODY', name: 'sku', type: 'STRING', required: true },
    ],
    upstreamAuth: 'BEARER', upstreamTokenConfigured: true,
  }
  const { drafts, user } = setup('#/drafts/' + id + '/edit', async (path, options) => {
    if (path.endsWith('/edit')) return Response.json({ draft: bearerDraft, revision: 2 })
    if (options?.method === 'PUT') {
      const body = JSON.parse(String(options.body))
      expect(body.method).toBe('POST')
      expect(body.upstreamAuth).toBe('BEARER')
      expect(body.upstreamToken).toBeUndefined()
      expect(body.inputFields).toEqual(bearerDraft.inputFields)
      return Response.json({ draft: { ...bearerDraft, name: '修改订单' }, revision: 3 })
    }
    return Response.json(bearerDraft)
  })
  expect((await screen.findByLabelText<HTMLSelectElement>('HTTP 方法')).value).toBe('POST')
  expect((screen.getByLabelText<HTMLSelectElement>('位置') as HTMLSelectElement).value).toBe('PATH')
  expect(screen.getByText(/凭据已配置/)).toBeTruthy()
  await user.selectOptions(screen.getByLabelText('上游认证'), 'NONE')
  await user.selectOptions(screen.getByLabelText('上游认证'), 'BEARER')
  expect(screen.getByText(/凭据已配置/)).toBeTruthy()
  fill('API 名称', '修改订单')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(screen.getByText('POST')).toBeTruthy()
  expect(screen.getByText(/BEARER（凭据已配置）/)).toBeTruthy()
  expect(drafts.mock.calls.some(([, options]) => options?.method === 'PUT')).toBe(true)
})

test('新建 POST Bearer 草稿发送 Token 一次，详情与界面均不回显秘密', async () => {
  const secret = 'only-once-upstream-token'
  const { user } = setup('#/drafts/new', async (_path, options) => {
    if (options?.method === 'POST') {
      const request = JSON.parse(String(options.body))
      expect(request.method).toBe('POST')
      expect(request.upstreamAuth).toBe('BEARER')
      expect(request.upstreamToken).toBe(secret)
      const { upstreamToken, ...safe } = request
      return Response.json({ ...safe, status: 'DRAFT', upstreamTokenConfigured: true }, { status: 201 })
    }
    return problem('DRAFT_NOT_FOUND', 404)
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '创建订单')
  await user.selectOptions(screen.getByLabelText('HTTP 方法'), 'POST')
  fill('上游地址', 'https://upstream.example.test')
  fill('上游路径', '/orders')
  await user.selectOptions(screen.getByLabelText('上游认证'), 'BEARER')
  fill('上游 Bearer Token', secret)
  await user.click(screen.getByRole('button', { name: '添加输入字段' }))
  await user.selectOptions(screen.getByLabelText('位置'), 'BODY')
  fill('字段名称', 'sku')
  await user.selectOptions(screen.getByLabelText('类型'), 'STRING')
  await user.selectOptions(screen.getByLabelText('必填'), 'true')
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '草稿详情' })
  expect(screen.getByText('POST')).toBeTruthy()
  expect(screen.getByText(/BEARER（凭据已配置）/)).toBeTruthy()
  expect(document.body.textContent).not.toContain(secret)
})

test('创建结果未知时从核对状态丢弃待提交 Token', async () => {
  const secret = 'unknown-result-secret'
  const { user } = setup('#/drafts/new', async (_path, options) => {
    if (options?.method === 'POST') throw new TypeError('connection lost')
    return problem('DRAFT_NOT_FOUND', 404)
  })
  await screen.findByLabelText('API 名称')
  fill('API 名称', '创建订单')
  await user.selectOptions(screen.getByLabelText('上游认证'), 'BEARER')
  fill('上游 Bearer Token', secret)
  await user.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('heading', { name: '核对草稿' })
  expect(document.body.textContent).not.toContain(secret)
  expect(document.body.textContent).toContain('Token 已从核对状态清除')
})
