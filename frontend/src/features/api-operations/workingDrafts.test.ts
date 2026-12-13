import { afterEach, expect, test, vi } from 'vitest'
import { createWorkingDraft, getCurrentWorkingDraft, getWorkingDraft, isWorkingDraftRejection, saveWorkingDraft, WorkingDraftCsrfError } from './workingDrafts'
import type { WorkingDraft, WorkingConfiguration, WorkingConfigurationInput } from './workingDrafts'

const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const draftId = 'c7553ff1-950a-4649-88f9-c6ca58352157'
const sharedId = '8836246c-f58c-4c17-bd79-a3ab963c9383'
const csrf = { headerName: 'X-CSRF-TOKEN', token: 'fixture-csrf' }
const config: WorkingConfiguration = { name: '库存查询', method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:18082', upstreamPath: '/stock', inputFields: [], upstreamAuth: 'NONE', requestExample: '{ "sku": "A001" }' }
const value: WorkingDraft = { id: draftId, apiId, baseVersionNumber: 1, revision: 0, state: 'EDITABLE', configuration: config }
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

test('GET current and specified source are independent same-origin reads without CSRF', async () => {
  const frozen = { ...value, state: 'FROZEN', revision: 3 }
  const fetchMock = mock(response(value), response(frozen))
  expect(await getCurrentWorkingDraft(apiId)).toEqual(value)
  expect(await getWorkingDraft(apiId, draftId)).toEqual(frozen)
  expect(fetchMock.mock.calls.map(([path]) => path)).toEqual([
    '/api/admin/apis/' + apiId + '/working-draft',
    '/api/admin/apis/' + apiId + '/working-drafts/' + draftId,
  ])
  for (const [, options] of fetchMock.mock.calls) {
    expect(options).toMatchObject({ method: 'GET', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
    expect(new Headers(options.headers).get('Accept')).toBe('application/json')
    expect(new Headers(options.headers).has('X-CSRF-TOKEN')).toBe(false)
  }
})

test('accepts archived read-only working source without making it editable', async () => {
  const readOnly = { ...value, state: 'READ_ONLY', revision: 7 }
  mock(response(readOnly))
  expect((await getCurrentWorkingDraft(apiId)).state).toBe('READ_ONLY')
})

test.each(['', apiId.toUpperCase(), apiId + '?x=1', draftId.toUpperCase()])('rejects invalid API/source ids before network: %s', async id => {
  const fetchMock = mock()
  await expect(getWorkingDraft(id === draftId.toUpperCase() ? apiId : id, id === draftId.toUpperCase() ? id : draftId))
    .rejects.toMatchObject({ kind: 'invalid-input' })
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  { ...value, id: sharedId.toUpperCase() }, { ...value, apiId: draftId }, { ...value, baseVersionNumber: 0 },
  { ...value, baseVersionNumber: 1.5 }, { ...value, revision: -1 }, { ...value, revision: Number.MAX_SAFE_INTEGER + 1 },
  { ...value, state: 'PUBLISHED' }, { ...value, state: 'DRAFT' }, { ...value, configuration: { ...config, extra: true } },
  { ...value, configuration: { ...config, inputFields: [{ required: 'false' }] } },
  { ...value, configuration: { ...config, timeoutSeconds: 0 } },
])('rejects malformed working source: %j', async body => {
  const fetchMock = mock(response(body))
  await expect(getCurrentWorkingDraft(apiId)).rejects.toMatchObject({ kind: 'unverified-result' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('404 WORKING_DRAFT_NOT_FOUND is distinct from read failure', async () => {
  mock(response({ code: 'WORKING_DRAFT_NOT_FOUND', message: 'untrusted', request_id: 'fixture-request' }, 404))
  try { await getCurrentWorkingDraft(apiId); throw new Error('Expected rejection') }
  catch (failure) {
    expect(isWorkingDraftRejection(failure, 404, 'WORKING_DRAFT_NOT_FOUND')).toBe(true)
    expect(String(failure)).not.toContain('untrusted')
  }
})

test('create 201 validates request id, base version and exact Location', async () => {
  const fetchMock = mock(response(value, 201, { Location: '/api/admin/apis/' + apiId + '/working-drafts/' + draftId }))
  expect(await createWorkingDraft(apiId, draftId, 1, csrf)).toEqual(value)
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const [path, options] = fetchMock.mock.calls[0]
  expect(path).toBe('/api/admin/apis/' + apiId + '/working-drafts')
  expect(options).toMatchObject({ method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  expect(JSON.parse(options.body)).toEqual({ id: draftId, baseVersionNumber: 1 })
  const headers = new Headers(options.headers)
  expect(headers.get('Content-Type')).toBe('application/json')
  expect(headers.get('X-CSRF-TOKEN')).toBe('fixture-csrf')
})

test('create 200 adopts the actual shared source id, not the requested id', async () => {
  const existing = { ...value, id: sharedId, revision: 4 }
  const fetchMock = mock(response(existing, 200, { Location: '/api/admin/apis/' + apiId + '/working-drafts/' + sharedId }))
  expect(await createWorkingDraft(apiId, draftId, 1, csrf)).toEqual(existing)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  ['201 with another id', response({ ...value, id: sharedId }, 201, { Location: '/api/admin/apis/' + apiId + '/working-drafts/' + sharedId })],
  ['wrong Location', response(value, 201, { Location: '/api/admin/apis/' + apiId + '/working-drafts/' + sharedId })],
  ['mismatched base version', response({ ...value, baseVersionNumber: 2 }, 201, { Location: '/api/admin/apis/' + apiId + '/working-drafts/' + draftId })],
])('create treats %s as unknown and never retries', async (_label, reply) => {
  const fetchMock = mock(reply)
  await expect(createWorkingDraft(apiId, draftId, 1, csrf)).rejects.toMatchObject({ kind: 'outcome-unknown', command: 'create' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('create rejects malformed CSRF locally before network', async () => {
  const fetchMock = mock()
  await expect(createWorkingDraft(apiId, draftId, 1, { headerName: 'bad header', token: '' })).rejects.toBeInstanceOf(WorkingDraftCsrfError)
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  [409, 'DRAFT_ID_EXISTS'], [409, 'WORKING_DRAFT_ID_CONFLICT'], [409, 'WORKING_DRAFT_BASE_CONFLICT'],
  [409, 'API_ARCHIVED'], [503, 'WORKING_DRAFT_CREATE_FAILED'], [503, 'WORKING_DRAFT_CREATE_OUTCOME_UNKNOWN'],
] as const)('create classifies exact status/code pair %s %s', async (status, code) => {
  mock(response({ code, message: 'untrusted', request_id: 'fixture-request' }, status))
  try { await createWorkingDraft(apiId, draftId, 1, csrf); throw new Error('Expected rejection') }
  catch (failure) {
    expect(isWorkingDraftRejection(failure, status, code)).toBe(true)
    expect(String(failure)).not.toContain('untrusted')
  }
})

test('save sends one full-replacement PUT and preserves empty arrays, false and raw examples', async () => {
  const savedConfig: WorkingConfiguration = { ...config, inputFields: [{ location: 'QUERY', name: 'sku', type: 'STRING', required: false }], requestExample: ' { "count": 9007199254740993 } ' }
  const baseline = { ...value, revision: 3, configuration: config }
  const input: WorkingConfigurationInput = { ...savedConfig, description: null }
  const result = { ...baseline, revision: 4, configuration: savedConfig }
  const fetchMock = mock(response(result))
  expect(await saveWorkingDraft(baseline, input, csrf)).toEqual(result)
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const [path, options] = fetchMock.mock.calls[0]
  expect(path).toBe('/api/admin/apis/' + apiId + '/working-drafts/' + draftId)
  expect(options).toMatchObject({ method: 'PUT', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  expect(JSON.parse(options.body)).toEqual({ revision: 3, configuration: input })
  const headers = new Headers(options.headers)
  expect(headers.get('Content-Type')).toBe('application/json')
  expect(headers.get('X-CSRF-TOKEN')).toBe('fixture-csrf')
})

test.each(['FROZEN', 'READ_ONLY'] as const)('refuses local save for %s source before network', async state => {
  const fetchMock = mock()
  await expect(saveWorkingDraft({ ...value, state }, config, csrf)).rejects.toMatchObject({ kind: 'invalid-input' })
  expect(fetchMock).not.toHaveBeenCalled()
})

test('save treats mismatched revision or configuration as unknown and never retries', async () => {
  const fetchMock = mock(response({ ...value, revision: 1, configuration: { ...config, name: 'other' } }))
  await expect(saveWorkingDraft(value, config, csrf)).rejects.toMatchObject({ kind: 'outcome-unknown', command: 'save' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('save network loss is unknown and never retried', async () => {
  const fetchMock = vi.fn().mockRejectedValue(new Error('untrusted transport'))
  vi.stubGlobal('fetch', fetchMock)
  await expect(saveWorkingDraft(value, config, csrf)).rejects.toMatchObject({ kind: 'outcome-unknown', command: 'save' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  [409, 'DRAFT_ALREADY_PUBLISHED'], [409, 'DRAFT_REVISION_CONFLICT'], [409, 'DRAFT_REVISION_LIMIT'],
  [409, 'API_ARCHIVED'], [503, 'DRAFT_UPDATE_FAILED'], [503, 'DRAFT_UPDATE_OUTCOME_UNKNOWN'],
] as const)('save classifies exact status/code pair %s %s', async (status, code) => {
  mock(response({ code, message: 'untrusted', request_id: 'fixture-request' }, status))
  try { await saveWorkingDraft(value, config, csrf); throw new Error('Expected rejection') }
  catch (failure) {
    expect(isWorkingDraftRejection(failure, status, code)).toBe(true)
    expect(String(failure)).not.toContain('untrusted')
  }
})


test('specific-source GET rejects a valid DTO for a different source ID', async () => {
  mock(response({ ...value, id: '8f86a16c-4598-48bc-9762-28ec7fbd80e8' }))
  await expect(getWorkingDraft(apiId, draftId)).rejects.toMatchObject({ kind: 'unverified-result' })
})

test('save receipt comparison normalizes omitted nested input-field members like JSON serialization', async () => {
  const baseline = { ...value, revision: 2 }
  const input: WorkingConfigurationInput = {
    ...config,
    inputFields: [{ location: 'QUERY', name: 'sku', type: 'STRING', required: undefined }],
  }
  const saved: WorkingConfiguration = {
    ...config,
    inputFields: [{ location: 'QUERY', name: 'sku', type: 'STRING' }],
  }
  const result = { ...baseline, revision: 3, configuration: saved }
  const fetchMock = mock(response(result))
  expect(await saveWorkingDraft(baseline, input, csrf)).toEqual(result)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})
