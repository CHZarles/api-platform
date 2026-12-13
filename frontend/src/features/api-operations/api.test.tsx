import { afterEach, expect, test, vi } from 'vitest'
import { getManagedApi, isAdminApiRejection } from './api'

const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const sourceDraftId = 'c7553ff1-950a-4649-88f9-c6ca58352157'
const value = { apiId, invocationPath: '/api/invoke/' + apiId, sourceDraftId, sourceRevision: 0, versionNumber: 1, status: 'PUBLISHED' }
const headers = { 'Cache-Control': 'no-store', 'X-Request-ID': 'fixture-request' }

function response(body: unknown, status = 200, extra: Record<string, string> = {}) {
  return Response.json(body, { status, headers: { ...headers, ...extra } })
}
function mock(...responses: Response[]) {
  const fetchMock = vi.fn()
  for (const item of responses) fetchMock.mockResolvedValueOnce(item)
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}
afterEach(() => vi.unstubAllGlobals())

test('reads current published/unpublished version with one same-origin GET and no CSRF or body', async () => {
  const next = { ...value, status: 'UNPUBLISHED', versionNumber: 2147483647, sourceRevision: Number.MAX_SAFE_INTEGER }
  const fetchMock = mock(response(value), response(next))
  const signal = new AbortController().signal
  expect(await getManagedApi(apiId, signal)).toEqual(value)
  expect(await getManagedApi(apiId)).toEqual(next)
  expect(fetchMock).toHaveBeenCalledTimes(2)
  for (const [path, options] of fetchMock.mock.calls) {
    expect(path).toBe('/api/admin/apis/' + apiId)
    expect(options).toMatchObject({ method: 'GET', cache: 'no-store', credentials: 'same-origin', redirect: 'error' })
    expect(options.body).toBeUndefined()
    expect(new Headers(options.headers).has('X-CSRF-TOKEN')).toBe(false)
    expect(new Headers(options.headers).get('Accept')).toBe('application/json')
  }
  expect(fetchMock.mock.calls[0][1].signal).toBe(signal)
})

test.each(['', apiId.toUpperCase(), apiId + '\n', apiId + '?x=1', apiId.replace('-48bc-', '-18bc-')])('rejects invalid input %j without fetch', async id => {
  const fetchMock = mock()
  await expect(getManagedApi(id)).rejects.toMatchObject({ kind: 'invalid-input' })
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  { ...value, apiId: sourceDraftId }, { ...value, invocationPath: '/api/invoke/' + sourceDraftId },
  { ...value, sourceDraftId: sourceDraftId.toUpperCase() }, { ...value, sourceDraftId: sourceDraftId + '\n' },
  { ...value, sourceRevision: -1 }, { ...value, sourceRevision: 0.5 }, { ...value, sourceRevision: Number.MAX_SAFE_INTEGER + 1 },
  { ...value, versionNumber: 0 }, { ...value, versionNumber: 1.1 }, { ...value, versionNumber: 2147483648 },
  { ...value, status: 'DRAFT' }, { ...value, status: 'ARCHIVED' }, { ...value, configuration: {} },
  { ...value, sourceDraftId: undefined }, null,
])('rejects malformed current state: %j', async body => {
  const fetchMock = mock(response(body))
  await expect(getManagedApi(apiId)).rejects.toMatchObject({ kind: 'unverified-result' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  [401, 'SESSION_EXPIRED'], [401, 'AUTHENTICATION_REQUIRED'], [403, 'ADMIN_REQUIRED'],
  [403, 'PASSWORD_CHANGE_REQUIRED'], [404, 'ADMIN_API_NOT_FOUND'], [503, 'ADMIN_API_READ_FAILED'],
  [503, 'SESSION_READ_FAILED'], [503, 'ACCOUNT_STATUS_READ_FAILED'], [400, 'INVALID_REQUEST'],
] as const)('recognizes actual contract pair %s %s without retaining arbitrary server text', async (status, code) => {
  mock(response({ code, message: 'untrusted server text', request_id: 'fixture-request' }, status))
  try { await getManagedApi(apiId); throw new Error('Expected rejection') }
  catch (failure) {
    expect(isAdminApiRejection(failure, status, code)).toBe(true)
    expect(String(failure)).not.toContain('untrusted server text')
  }
})

test.each([
  () => response(value, 201),
  () => response(value, 200, { 'Cache-Control': 'private' }),
  () => response(value, 200, { 'X-Request-ID': '' }),
  () => response(value, 200, { 'Content-Type': 'text/plain' }),
  () => new Response('not json', { status: 200, headers: { ...headers, 'Content-Type': 'application/json' } }),
  () => response({ code: 'SESSION_EXPIRED', message: 'fake', request_id: 'fixture-request' }, 500),
  () => response({ code: 'ADMIN_API_NOT_FOUND', message: 'fake', request_id: 'other' }, 404),
  () => response({ code: 'ADMIN_API_NOT_FOUND', message: 'fake' }, 404),
])('rejects unverified response instead of asserting state or identity', async make => {
  const fetchMock = mock(make())
  await expect(getManagedApi(apiId)).rejects.toMatchObject({ kind: 'unverified-result' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('transport failure is sanitized, never retried', async () => {
  const fetchMock = vi.fn().mockRejectedValue(new Error('untrusted network message'))
  vi.stubGlobal('fetch', fetchMock)
  await expect(getManagedApi(apiId)).rejects.toMatchObject({ kind: 'unverified-result', message: '暂时无法读取 API 当前状态。' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})
