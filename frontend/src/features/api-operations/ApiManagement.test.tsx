import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from '../../App'

const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const otherId = '8f86a16c-4598-48bc-9762-28ec7fbd80e8'
const sourceDraftId = 'c7553ff1-950a-4649-88f9-c6ca58352157'
const token = { headerName: 'X-CSRF-TOKEN', token: 'fixture-csrf' }
const identity = { user: { id: '1', username: 'admin', role: 'ADMIN' }, expiresAt: '2027-01-01T00:00:00Z', mustChangePassword: false }
const path = '/api/admin/apis/' + apiId
const hash = '#/apis/' + apiId
const current = { apiId, invocationPath: '/api/invoke/' + apiId, sourceDraftId, sourceRevision: 4, versionNumber: 2, status: 'PUBLISHED' }
const headers = { 'Cache-Control': 'no-store', 'X-Request-ID': 'fixture-request' }

function response(body: unknown, status = 200) { return Response.json(body, { status, headers }) }
function rejection(status: number, code: string) { return response({ code, message: 'fixture', request_id: 'fixture-request' }, status) }
function pending() {
  let resolve!: (value: Response) => void
  const promise = new Promise<Response>(done => { resolve = done })
  return { promise, resolve }
}
function setup(address = hash, role = 'ADMIN', replies: (url: string) => Response | Promise<Response> = () => response(current), csrf: Response | Promise<Response> = Response.json(token)) {
  window.history.replaceState(null, '', '/' + address)
  const fetchMock = vi.fn((url: string, _options?: RequestInit) => {
    if (url === '/api/auth/me') return Promise.resolve(Response.json({ ...identity, user: { ...identity.user, role } }))
    if (url === '/api/auth/csrf') return Promise.resolve(csrf)
    return Promise.resolve(replies(url))
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  return fetchMock
}
function management() { return screen.getByRole('region', { name: 'API 管理详情' }) }
function go(address: string) {
  act(() => {
    window.history.replaceState(null, '', '/' + address)
    window.dispatchEvent(new HashChangeEvent('hashchange'))
  })
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', '/')
})

test('admin deep link shows current V2 without waiting for CSRF; refresh shows downline without changing URL', async () => {
  const csrf = pending()
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url !== path) throw new Error('Unexpected GET')
    return response(++reads === 1 ? current : { ...current, status: 'UNPUBLISHED' })
  }, csrf.promise)
  await screen.findByText('V2', { exact: true })
  expect(within(management()).getByText('提供中', { exact: true })).toBeTruthy()
  expect(within(management()).getByText(current.invocationPath, { exact: true })).toBeTruthy()
  expect(within(management()).queryByRole('link', { name: '查看首次发布回执' })).toBeNull()
  expect(within(management()).getByRole('link', { name: '查看调用文档' })).toBeTruthy()
  await userEvent.setup().click(within(management()).getByRole('button', { name: '重新读取状态' }))
  await screen.findByText('已下架', { exact: true })
  expect(within(management()).queryByRole('link', { name: '查看调用文档' })).toBeNull()
  expect(window.location.hash).toBe(hash)
  expect(fetchMock.mock.calls.filter(([url]) => url === path)).toHaveLength(2)
  expect(fetchMock.mock.calls.every(([, options]) => !options?.method || options.method === 'GET')).toBe(true)
  await act(async () => { csrf.resolve(Response.json(token)) })
})

test('normal user management deep link is denied locally without admin GET', async () => {
  const fetchMock = setup(hash, 'USER')
  await screen.findByText('当前账号不能管理 API。', { exact: true })
  expect(screen.queryByRole('region', { name: 'API 管理详情' })).toBeNull()
  expect(fetchMock.mock.calls.some(([url]) => url.startsWith('/api/admin/'))).toBe(false)
})

test.each(['#/apis', '#/apis/' + apiId + '?x=1', '#/apis/' + apiId.toUpperCase()])('invalid management address %s does not fetch admin data', async address => {
  const fetchMock = setup(address)
  await screen.findByText('API 管理地址有误，请返回草稿列表。')
  expect(fetchMock.mock.calls.some(([url]) => url.startsWith('/api/admin/'))).toBe(false)
})

test('only exact not-found is missing; read failure removes previous state and allows manual retry', async () => {
  let reads = 0
  setup(hash, 'ADMIN', () => {
    switch (++reads) {
      case 1: return response(current)
      case 2: return rejection(500, 'ADMIN_API_NOT_FOUND')
      case 3: return rejection(404, 'ADMIN_API_NOT_FOUND')
      default: return response({ ...current, versionNumber: 1 })
    }
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '重新读取状态' }))
  await screen.findByText('暂时无法读取 API 当前状态，请重试。')
  expect(screen.queryByText('V2', { exact: true })).toBeNull()
  await user.click(screen.getByRole('button', { name: '重新读取状态' }))
  await screen.findByText('本次未查到此 API。')
  await user.click(screen.getByRole('button', { name: '重新读取状态' }))
  await screen.findByText('V1', { exact: true })
  expect(screen.getByRole('link', { name: '查看首次发布回执' }).getAttribute('href')).toBe('#/drafts/' + sourceDraftId + '/publication')
})

test.each([false, true])('late old-target result or identity rejection cannot replace current target (%s)', async staleError => {
  const old = pending()
  const fetchMock = setup(hash, 'ADMIN', url => url === path ? old.promise
    : response({ ...current, apiId: otherId, invocationPath: '/api/invoke/' + otherId, versionNumber: 3 }))
  await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === path)).toBe(true))
  go('#/apis/' + otherId)
  await screen.findByText('V3', { exact: true })
  await act(async () => { old.resolve(staleError ? rejection(401, 'SESSION_EXPIRED') : response(current)) })
  expect(screen.getByText('V3', { exact: true })).toBeTruthy()
  expect(screen.queryByText('V2', { exact: true })).toBeNull()
  expect(screen.queryByRole('heading', { name: '登录' })).toBeNull()
  expect(fetchMock.mock.calls.filter(([url]) => url === '/api/auth/me')).toHaveLength(1)
})

test('expired current management read returns to login without preserving management data', async () => {
  const fetchMock = setup(hash, 'ADMIN', () => rejection(401, 'SESSION_EXPIRED'))
  await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === path)).toBe(true))
  await screen.findByText('登录已过期，请重新登录', { exact: true })
  await waitFor(() => {
    expect(screen.getByRole('heading', { name: '登录' })).toBeTruthy()
    expect(screen.queryByRole('region', { name: 'API 管理详情' })).toBeNull()
  })
})

test('verified historical receipt links to independent current state, never reads it implicitly', async () => {
  const receipt = {
    apiId, sourceDraftId, sourceRevision: 0, versionNumber: 1,
    configuration: { name: '历史库存接口', method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:9',
      upstreamPath: '/stock', upstreamAuth: 'NONE', inputFields: [], timeoutSeconds: 30, timeoutDefaulted: true },
  }
  const fetchMock = setup('#/drafts/' + sourceDraftId + '/publication', 'ADMIN', url => {
    if (url === '/api/admin/api-drafts/' + sourceDraftId + '/publication') return Response.json(receipt)
    if (url === path) return response(current)
    throw new Error('Unexpected request')
  })
  const link = await screen.findByRole('link', { name: '查看 API 当前状态' })
  expect(link.getAttribute('href')).toBe(hash)
  expect(fetchMock.mock.calls.some(([url]) => url === path)).toBe(false)
  await userEvent.setup().click(link)
  await screen.findByText('V2', { exact: true })
  expect(screen.queryByText('历史库存接口', { exact: true })).toBeNull()
})


test('unpublish is available only for published APIs and requires explicit confirmation', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => url === path + '/unpublish'
    ? response({ ...current, status: 'UNPUBLISHED' }) : response(current))
  await screen.findByText('V2', { exact: true })
  expect(screen.getByRole('button', { name: '下架 API' })).toBeTruthy()
  expect(screen.queryByRole('button', { name: '归档 API' })).toBeNull()
  expect(fetchMock.mock.calls.some(([url]) => url === path + '/unpublish')).toBe(false)
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await screen.findByRole('dialog')
  expect(within(screen.getByRole('dialog')).getByText(apiId, { exact: true })).toBeTruthy()
  expect(within(screen.getByRole('dialog')).getByText(/新调用会被拒绝/)).toBeTruthy()
  expect(fetchMock.mock.calls.some(([url]) => url === path + '/unpublish')).toBe(false)
  await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('已下架', { exact: true })
  expect(fetchMock.mock.calls.filter(([url, options]) => url === path + '/unpublish' && options?.method === 'POST')).toHaveLength(1)
  expect(fetchMock.mock.calls.filter(([url]) => url === path)).toHaveLength(1)
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
})

test('unknown write result reconciles with GET only and never repeats POST', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/unpublish') throw new Error('network lost after commit')
    if (url === path) return response(++reads === 1 ? current : { ...current, status: 'UNPUBLISHED' })
    throw new Error('unexpected request')
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('当前状态已核对为已下架。')
  expect(fetchMock.mock.calls.filter(([url, options]) => url === path + '/unpublish' && options?.method === 'POST')).toHaveLength(1)
  expect(fetchMock.mock.calls.filter(([url]) => url === path)).toHaveLength(2)
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
})

test('unknown write with still-published GET requires a new manual confirmation', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/unpublish') throw new Error('network lost')
    if (url === path) return response(current)
    throw new Error('unexpected request')
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('当前状态仍为提供中。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await waitFor(() => expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(2))
})

test('confirmed rollback shows failure without retrying and keeps explicit confirmation available', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => url === path + '/unpublish'
    ? rejection(503, 'API_UNPUBLISH_FAILED') : response(current))
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('本次下架未完成。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
  expect(screen.getByRole('button', { name: '下架 API' })).toBeTruthy()
})

test('CSRF rejection refreshes token but never resubmits the downline command', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => url === path + '/unpublish'
    ? rejection(403, 'CSRF_TOKEN_INVALID') : response(current))
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('验证信息已过期。')
  await waitFor(() => expect(fetchMock.mock.calls.filter(([url]) => url === '/api/auth/csrf')).toHaveLength(2))
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
})


test('unpublished API never offers a second downline action', async () => {
  setup(hash, 'ADMIN', () => response({ ...current, status: 'UNPUBLISHED' }))
  await screen.findByText('已下架', { exact: true })
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
})

test('failed unknown-outcome reconciliation stays blocked until a manual GET succeeds', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/unpublish') throw new Error('connection lost')
    if (url === path) {
      reads += 1
      if (reads === 1) return response(current)
      if (reads === 2) throw new Error('status read unavailable')
      return response(current)
    }
    throw new Error('unexpected request')
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('暂时无法确认下架结果。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
  await user.click(screen.getByRole('button', { name: '重新读取状态' }))
  await screen.findByText('当前状态仍为提供中。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
})


test('late unpublish response after route change cannot overwrite the new API detail', async () => {
  const post = pending()
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/unpublish') return post.promise
    if (url === path) return response(current)
    if (url === '/api/admin/apis/' + otherId) return response({
      ...current, apiId: otherId, invocationPath: '/api/invoke/' + otherId, versionNumber: 3,
    })
    throw new Error('unexpected request')
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === path + '/unpublish')).toBe(true))
  go('#/apis/' + otherId)
  await screen.findByText('V3', { exact: true })
  await act(async () => { post.resolve(response({ ...current, status: 'UNPUBLISHED' })) })
  expect(screen.getByText('V3', { exact: true })).toBeTruthy()
  expect(screen.queryByText('已下架', { exact: true })).toBeNull()
})


test('archived APIs remain readable but never offer unpublish', async () => {
  setup(hash, 'ADMIN', () => response({ ...current, status: 'ARCHIVED' }))
  await screen.findByText('已归档', { exact: true })
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
  expect(screen.queryByRole('button', { name: '归档 API' })).toBeNull()
})

test('archived status discovered after an unknown unpublish result is not shown as still published', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/unpublish') throw new Error('connection lost')
    if (url === path) return response(++reads === 1 ? current : { ...current, status: 'ARCHIVED' })
    throw new Error('unexpected request')
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('当前状态已核对为已归档。')
  expect(screen.getByText('已归档', { exact: true })).toBeTruthy()
  expect(screen.queryByText('当前状态仍为提供中。')).toBeNull()
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
})


test('409 API_ARCHIVED response reconciles through GET and never retries unpublish', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => url === path + '/unpublish'
    ? rejection(409, 'API_ARCHIVED') : response(++reads === 1 ? current : { ...current, status: 'ARCHIVED' }))
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('当前状态已核对为已归档。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
  expect(fetchMock.mock.calls.filter(([url]) => url === path)).toHaveLength(2)
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
})

test('CSRF unavailable disables the destructive action until a token is available', async () => {
  setup(hash, 'ADMIN', () => response(current), Response.json({}))
  await screen.findByText('V2', { exact: true })
  expect((screen.getByRole('button', { name: '下架 API' }) as HTMLButtonElement).disabled).toBe(true)
  expect(screen.getByRole('button', { name: '重新获取验证信息' })).toBeTruthy()
  expect(screen.queryByRole('dialog')).toBeNull()
})


test('503 API_UNPUBLISH_OUTCOME_UNKNOWN performs GET-only reconciliation', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/unpublish') return rejection(503, 'API_UNPUBLISH_OUTCOME_UNKNOWN')
    if (url === path) return response(++reads === 1 ? current : { ...current, status: 'UNPUBLISHED' })
    throw new Error('unexpected request')
  })
  await screen.findByText('V2', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '下架 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认下架 API' }))
  await screen.findByText('当前状态已核对为已下架。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/unpublish')).toHaveLength(1)
  expect(fetchMock.mock.calls.filter(([url]) => url === path)).toHaveLength(2)
})


test('archive is available only for unpublished APIs and requires explicit confirmation', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path) return response({ ...current, status: 'UNPUBLISHED' })
    if (url === path + '/archive') return response({ ...current, status: 'ARCHIVED' })
    throw new Error('unexpected request')
  })
  await screen.findByText('已下架', { exact: true })
  expect(screen.getByRole('button', { name: '归档 API' })).toBeTruthy()
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  const dialog = await screen.findByRole('dialog')
  expect(within(dialog).getByText(apiId, { exact: true })).toBeTruthy()
  expect(within(dialog).getByText(/不能在当前版本恢复或删除/)).toBeTruthy()
  expect(fetchMock.mock.calls.some(([url]) => url === path + '/archive')).toBe(false)
  await user.click(within(dialog).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('已归档', { exact: true })
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/archive')).toHaveLength(1)
  expect(screen.queryByRole('button', { name: '归档 API' })).toBeNull()
  expect(screen.queryByRole('button', { name: '下架 API' })).toBeNull()
})

test('unknown archive result reconciles with GET only and never repeats POST', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/archive') throw new Error('connection lost after commit')
    if (url === path) return response(++reads === 1 ? { ...current, status: 'UNPUBLISHED' } : { ...current, status: 'ARCHIVED' })
    throw new Error('unexpected request')
  })
  await screen.findByText('已下架', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('当前状态已核对为已归档。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/archive')).toHaveLength(1)
  expect(fetchMock.mock.calls.filter(([url]) => url === path)).toHaveLength(2)
  expect(screen.queryByRole('button', { name: '归档 API' })).toBeNull()
})

test('unknown archive still UNPUBLISHED requires a new explicit confirmation', async () => {
  let reads = 0, writes = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/archive') {
      writes += 1
      if (writes === 1) throw new Error('connection lost')
      return response({ ...current, status: 'ARCHIVED' })
    }
    if (url === path) return response(++reads === 1 ? { ...current, status: 'UNPUBLISHED' } : { ...current, status: 'UNPUBLISHED' })
    throw new Error('unexpected request')
  })
  await screen.findByText('已下架', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('当前状态仍为已下架。')
  expect(writes).toBe(1)
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('已归档', { exact: true })
  expect(writes).toBe(2)
})

test('API_NOT_UNPUBLISHED rejection refreshes current status and does not retry archive', async () => {
  let reads = 0
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path + '/archive') return rejection(409, 'API_NOT_UNPUBLISHED')
    if (url === path) return response(++reads === 1 ? { ...current, status: 'UNPUBLISHED' } : current)
    throw new Error('unexpected request')
  })
  await screen.findByText('已下架', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('服务端拒绝了归档请求。')
  await screen.findByText('提供中', { exact: true })
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/archive')).toHaveLength(1)
  expect(screen.queryByRole('button', { name: '归档 API' })).toBeNull()
  expect(screen.getByRole('button', { name: '下架 API' })).toBeTruthy()
})

test('API_ARCHIVE_FAILED reports confirmed rollback without retrying', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => url === path + '/archive'
    ? rejection(503, 'API_ARCHIVE_FAILED') : response({ ...current, status: 'UNPUBLISHED' }))
  await screen.findByText('已下架', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('本次归档未完成。')
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/archive')).toHaveLength(1)
  expect(screen.getByRole('button', { name: '归档 API' })).toBeTruthy()
})

test('CSRF rejection refreshes token but never resubmits archive', async () => {
  const fetchMock = setup(hash, 'ADMIN', url => url === path + '/archive'
    ? rejection(403, 'CSRF_TOKEN_INVALID') : response({ ...current, status: 'UNPUBLISHED' }))
  await screen.findByText('已下架', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await screen.findByText('验证信息已过期。')
  await waitFor(() => expect(fetchMock.mock.calls.filter(([url]) => url === '/api/auth/csrf')).toHaveLength(2))
  expect(fetchMock.mock.calls.filter(([url]) => url === path + '/archive')).toHaveLength(1)
})


test('late archive response after route change cannot overwrite the new API detail', async () => {
  const pendingArchive = pending()
  const otherId = '8f86a16c-4598-48bc-9762-28ec7fbd80e8'
  const fetchMock = setup(hash, 'ADMIN', url => {
    if (url === path) return response({ ...current, status: 'UNPUBLISHED' })
    if (url === path + '/archive') return pendingArchive.promise
    if (url === '/api/admin/apis/' + otherId) return response({
      ...current, apiId: otherId, invocationPath: '/api/invoke/' + otherId, versionNumber: 3,
    })
    throw new Error('unexpected request')
  })
  await screen.findByText('已下架', { exact: true })
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '归档 API' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '确认归档 API' }))
  await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === path + '/archive')).toBe(true))
  go('#/apis/' + otherId)
  await screen.findByText('V3', { exact: true })
  await act(async () => { pendingArchive.resolve(response({ ...current, status: 'ARCHIVED' })) })
  expect(screen.getByText('V3', { exact: true })).toBeTruthy()
  expect(screen.queryByText('已归档', { exact: true })).toBeNull()
})


test('CSRF unavailable disables archive until a valid token is refreshed', async () => {
  setup(hash, 'ADMIN', () => response({ ...current, status: 'UNPUBLISHED' }), Response.json({}))
  await screen.findByText('已下架', { exact: true })
  expect((screen.getByRole('button', { name: '归档 API' }) as HTMLButtonElement).disabled).toBe(true)
  expect(screen.getByRole('button', { name: '重新获取验证信息' })).toBeTruthy()
  expect(screen.queryByRole('dialog')).toBeNull()
})
