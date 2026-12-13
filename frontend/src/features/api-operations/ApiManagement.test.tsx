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
  expect(screen.queryByRole('heading', { name: '登录', exact: true })).toBeNull()
  expect(fetchMock.mock.calls.filter(([url]) => url === '/api/auth/me')).toHaveLength(1)
})

test('expired current management read returns to login without preserving management data', async () => {
  const fetchMock = setup(hash, 'ADMIN', () => rejection(401, 'SESSION_EXPIRED'))
  await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === path)).toBe(true))
  await screen.findByText('登录已过期，请重新登录', { exact: true })
  await waitFor(() => {
    expect(screen.getByRole('heading', { name: '登录', exact: true })).toBeTruthy()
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
