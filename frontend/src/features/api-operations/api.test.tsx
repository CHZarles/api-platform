import { afterEach, expect, test, vi } from 'vitest'
import { AdminApiArchiveError, AdminApiCsrfError, archiveManagedApi, getManagedApi, hasValidCsrfToken, isAdminApiRejection, unpublishManagedApi } from './api'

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
  const archived = { ...next, status: 'ARCHIVED' }
  const fetchMock = mock(response(value), response(next), response(archived))
  const signal = new AbortController().signal
  expect(await getManagedApi(apiId, signal)).toEqual(value)
  expect(await getManagedApi(apiId)).toEqual(next)
  expect(await getManagedApi(apiId)).toEqual(archived)
  expect(fetchMock).toHaveBeenCalledTimes(3)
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
  { ...value, status: 'DRAFT' }, { ...value, configuration: {} },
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


const csrf = { headerName: 'X-CSRF-TOKEN', token: 'fixture-csrf' }

test('unpublish sends one explicit empty-body POST with CSRF and validates the confirmed 200 DTO', async () => {
  const result = { ...value, status: 'UNPUBLISHED' }
  const fetchMock = mock(response(result))
  expect(await unpublishManagedApi(apiId, csrf)).toEqual(result)
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const [path, options] = fetchMock.mock.calls[0]
  expect(path).toBe('/api/admin/apis/' + apiId + '/unpublish')
  expect(options).toMatchObject({ method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  expect(options.body).toBeUndefined()
  const headers = new Headers(options.headers)
  expect(headers.get('Accept')).toBe('application/json')
  expect(headers.get(csrf.headerName)).toBe(csrf.token)
  expect(headers.has('Content-Type')).toBe(false)
})

test('invalid API ID never sends the unpublish command', async () => {
  const fetchMock = mock()
  await expect(unpublishManagedApi(apiId.toUpperCase(), csrf)).rejects.toMatchObject({ kind: 'invalid-input' })
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  ['other API ID', { ...value, apiId: sourceDraftId, status: 'UNPUBLISHED' }],
  ['wrong invocation path', { ...value, invocationPath: '/api/invoke/' + sourceDraftId, status: 'UNPUBLISHED' }],
  ['wrong status', { ...value, status: 'PUBLISHED' }],
  ['extra response member', { ...value, status: 'UNPUBLISHED', extra: true }],
  ['missing source ID', { ...value, sourceDraftId: undefined, status: 'UNPUBLISHED' }],
])('unpublish treats %s as an unknown write result', async (_label, body) => {
  mock(response(body))
  await expect(unpublishManagedApi(apiId, csrf)).rejects.toMatchObject({ kind: 'outcome-unknown' })
})

test.each([
  () => response({ ...value, status: 'UNPUBLISHED' }, 201),
  () => response({ ...value, status: 'UNPUBLISHED' }, 200, { 'Cache-Control': 'private' }),
  () => response({ ...value, status: 'UNPUBLISHED' }, 200, { 'X-Request-ID': '' }),
  () => response({ ...value, status: 'UNPUBLISHED' }, 200, { 'Content-Type': 'text/plain' }),
  () => new Response('not json', { status: 200, headers }),
  () => response({ code: 'API_UNPUBLISH_OUTCOME_UNKNOWN', message: 'x', request_id: 'other' }, 503),
  () => response({ code: 'SESSION_EXPIRED', message: 'x', request_id: 'fixture-request' }, 500),
])('unpublish never interprets an unverified response as success or failure', async make => {
  const fetchMock = mock(make())
  await expect(unpublishManagedApi(apiId, csrf)).rejects.toMatchObject({ kind: 'outcome-unknown' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  [503, 'ADMIN_API_READ_FAILED'],
  [503, 'API_UNPUBLISH_FAILED'],
  [503, 'API_UNPUBLISH_OUTCOME_UNKNOWN'],
  [403, 'CSRF_TOKEN_INVALID'],
  [401, 'SESSION_EXPIRED'],
  [403, 'ADMIN_REQUIRED'],
  [404, 'ADMIN_API_NOT_FOUND'],
  [409, 'API_ARCHIVED'],
] as const)('unpublish classifies exact rejection pair %s %s', async (status, code) => {
  mock(response({ code, message: 'untrusted server message', request_id: 'fixture-request' }, status))
  try { await unpublishManagedApi(apiId, csrf); throw new Error('Expected rejection') }
  catch (failure) {
    expect(isAdminApiRejection(failure, status, code)).toBe(true)
    expect(String(failure)).not.toContain('untrusted server message')
  }
})

test('network failure is an unknown outcome and is never retried', async () => {
  const fetchMock = vi.fn().mockRejectedValue(new Error('untrusted network error'))
  vi.stubGlobal('fetch', fetchMock)
  await expect(unpublishManagedApi(apiId, csrf)).rejects.toMatchObject({ kind: 'outcome-unknown' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})


test.each([null, {}, { headerName: '', token: 'secret' }, { headerName: 'X-CSRF-TOKEN', token: '' },
  { headerName: 'bad header', token: 'secret' }, { headerName: 'X-CSRF-TOKEN', token: 'bad\nvalue' },
  { headerName: 'X-CSRF-TOKEN', token: 'secret', extra: true }])('rejects malformed CSRF token without sending a write', async token => {
  const fetchMock = mock()
  expect(hasValidCsrfToken(token)).toBe(false)
  await expect(unpublishManagedApi(apiId, token as never)).rejects.toBeInstanceOf(AdminApiCsrfError)
  expect(fetchMock).not.toHaveBeenCalled()
})


test('archive sends one explicit empty-body POST with CSRF and validates the confirmed 200 ARCHIVED DTO', async () => {
  const result = { ...value, status: 'ARCHIVED' }
  const fetchMock = mock(response(result))
  expect(await archiveManagedApi(apiId, csrf)).toEqual(result)
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const [path, options] = fetchMock.mock.calls[0]
  expect(path).toBe('/api/admin/apis/' + apiId + '/archive')
  expect(options).toMatchObject({ method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  expect(options.body).toBeUndefined()
  const headers = new Headers(options.headers)
  expect(headers.get('Accept')).toBe('application/json')
  expect(headers.get(csrf.headerName)).toBe(csrf.token)
  expect(headers.has('Content-Type')).toBe(false)
})

test('invalid API ID or CSRF token never sends the archive command', async () => {
  const fetchMock = mock()
  await expect(archiveManagedApi(apiId.toUpperCase(), csrf)).rejects.toMatchObject({ kind: 'invalid-input' })
  await expect(archiveManagedApi(apiId, {} as never)).rejects.toBeInstanceOf(AdminApiCsrfError)
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  ['wrong status', { ...value, status: 'UNPUBLISHED' }],
  ['wrong API ID', { ...value, apiId: sourceDraftId, status: 'ARCHIVED' }],
  ['wrong path', { ...value, invocationPath: '/api/invoke/' + sourceDraftId, status: 'ARCHIVED' }],
  ['extra member', { ...value, status: 'ARCHIVED', extra: true }],
])('archive treats %s as an unknown write result', async (_label, body) => {
  const fetchMock = mock(response(body))
  await expect(archiveManagedApi(apiId, csrf)).rejects.toBeInstanceOf(AdminApiArchiveError)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  () => response({ ...value, status: 'ARCHIVED' }, 201),
  () => response({ ...value, status: 'ARCHIVED' }, 200, { 'Cache-Control': 'private' }),
  () => response({ ...value, status: 'ARCHIVED' }, 200, { 'X-Request-ID': '' }),
  () => response({ ...value, status: 'ARCHIVED' }, 200, { 'Content-Type': 'text/plain' }),
  () => new Response('not json', { status: 200, headers }),
  () => response({ code: 'API_ARCHIVE_OUTCOME_UNKNOWN', message: 'x', request_id: 'other' }, 503),
  () => response({ code: 'SESSION_EXPIRED', message: 'x', request_id: 'fixture-request' }, 500),
])('archive never interprets an unverified response as success or failure', async make => {
  const fetchMock = mock(make())
  await expect(archiveManagedApi(apiId, csrf)).rejects.toBeInstanceOf(AdminApiArchiveError)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  [409, 'API_NOT_UNPUBLISHED'],
  [503, 'API_ARCHIVE_FAILED'],
  [503, 'API_ARCHIVE_OUTCOME_UNKNOWN'],
  [503, 'ADMIN_API_READ_FAILED'],
  [403, 'CSRF_TOKEN_INVALID'],
  [401, 'SESSION_EXPIRED'],
  [403, 'ADMIN_REQUIRED'],
  [404, 'ADMIN_API_NOT_FOUND'],
] as const)('archive classifies exact rejection pair %s %s', async (status, code) => {
  mock(response({ code, message: 'untrusted server message', request_id: 'fixture-request' }, status))
  try { await archiveManagedApi(apiId, csrf); throw new Error('Expected rejection') }
  catch (failure) {
    expect(isAdminApiRejection(failure, status, code)).toBe(true)
    expect(String(failure)).not.toContain('untrusted server message')
  }
})

test('archive network failure is an unknown outcome and is never retried', async () => {
  const fetchMock = vi.fn().mockRejectedValue(new Error('untrusted network error'))
  vi.stubGlobal('fetch', fetchMock)
  await expect(archiveManagedApi(apiId, csrf)).rejects.toBeInstanceOf(AdminApiArchiveError)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})
