import { afterEach, expect, test, vi } from 'vitest'
import { fetchOnce, HttpTransportError, readJson, requireExpectedStatus } from './httpClient'

afterEach(() => vi.unstubAllGlobals())

test('native options and response metadata are preserved without changing caller policy', async () => {
  const response = Response.json({ fixture: true }, { status: 201, headers: {
    Location: '/api/keys/fixture', 'Cache-Control': 'no-store',
  } })
  const fetchMock = vi.fn().mockResolvedValue(response)
  vi.stubGlobal('fetch', fetchMock)
  const signal = new AbortController().signal
  const init: RequestInit = {
    method: 'POST', body: '{"id":"fixture"}', signal, credentials: 'same-origin',
    cache: 'no-store', redirect: 'error',
    headers: { 'X-CSRF-TOKEN': 'fixture-token', 'Content-Type': 'application/json' },
  }
  const actual = await fetchOnce('/api/keys', init)
  expect(actual).toBe(response)
  expect(fetchMock.mock.calls).toEqual([['/api/keys', init]])
  expect(actual.headers.get('Location')).toBe('/api/keys/fixture')
  expect(actual.headers.get('Cache-Control')).toBe('no-store')
  requireExpectedStatus(actual, 201)
  expect(await readJson(actual)).toEqual({ fixture: true })
})

test('read with no options does not acquire a body, token or new defaults', async () => {
  const fetchMock = vi.fn().mockResolvedValue(Response.json([]))
  vi.stubGlobal('fetch', fetchMock)
  expect(await readJson(await fetchOnce('/api/catalog'))).toEqual([])
  expect(fetchMock.mock.calls).toEqual([['/api/catalog', undefined]])
})

test.each([
  ['network', new TypeError('synthetic private diagnostic')],
  ['aborted', new DOMException('synthetic private diagnostic', 'AbortError')],
] as const)('failed %s write is attempted once and contains no raw failure cause', async (kind, failure) => {
  const fetchMock = vi.fn().mockRejectedValue(failure)
  vi.stubGlobal('fetch', fetchMock)
  const result = fetchOnce('/api/keys', { method: 'POST', body: 'synthetic private request' })
  await expect(result).rejects.toBeInstanceOf(HttpTransportError)
  await expect(result).rejects.toMatchObject({ kind, message: kind })
  try { await result } catch (error) {
    expect(error).not.toHaveProperty('cause')
    expect(String(error)).not.toContain('synthetic private')
    expect(JSON.stringify(error)).not.toContain('synthetic private')
  }
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([200, 503])('malformed JSON at actual HTTP %s retains only safe diagnostic information', async status => {
  const result = readJson(new Response('synthetic private response', { status }))
  await expect(result).rejects.toMatchObject({ kind: 'invalid-json', status })
  try { await result } catch (error) {
    expect(error).not.toHaveProperty('cause')
    expect(String(error)).not.toContain('synthetic private')
    expect(JSON.stringify(error)).not.toContain('synthetic private')
  }
})

test('HTTP rejection is not interpreted by the shared transport', async () => {
  const response = Response.json({ code: 'CSRF_TOKEN_INVALID' }, { status: 503 })
  const fetchMock = vi.fn().mockResolvedValue(response)
  vi.stubGlobal('fetch', fetchMock)
  const actual = await fetchOnce('/api/keys', { method: 'POST' })
  expect(actual.ok).toBe(false)
  expect(actual.status).toBe(503)
  expect(await readJson(actual)).toEqual({ code: 'CSRF_TOKEN_INVALID' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('expected status is explicit and 204 is not parsed by a status check', () => {
  const response = new Response(null, { status: 204 })
  const parse = vi.spyOn(response, 'json')
  expect(() => requireExpectedStatus(response, 204)).not.toThrow()
  expect(() => requireExpectedStatus(response)).not.toThrow()
  expect(() => requireExpectedStatus(response, 200)).toThrow(HttpTransportError)
  expect(parse).not.toHaveBeenCalled()
})
