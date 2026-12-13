import { afterEach, expect, test, vi } from 'vitest'
import {
  apiRequest, AuthError, changeAccountRole, changeAccountStatus, changePassword,
  createAccount, csrfToken, currentIdentity, listAccounts, resetPassword, signIn, signOut,
} from './auth'

const id = '42'
const token = { headerName: 'X-CSRF-TOKEN', token: 'fixture-token' }
const identity = {
  user: { id, username: 'fixture user', role: 'USER' },
  expiresAt: '2026-12-31T00:00:00Z',
  mustChangePassword: false,
}
const account = { ...identity.user, enabled: true }
const json = (body: unknown, status = 200) => Response.json(body, {
  status, headers: { 'Cache-Control': 'no-store' },
})

function stub(...responses: Response[]) {
  const fetchMock = vi.fn()
  for (const response of responses) fetchMock.mockResolvedValueOnce(response)
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

afterEach(() => vi.unstubAllGlobals())

// Characterize callers before transport extraction. All inputs are synthetic.
test('identity and account reads retain exact paths and need no CSRF token', async () => {
  const fetchMock = stub(json(identity), json(token), json({ users: [account] }))
  expect(await currentIdentity()).toEqual(identity)
  expect(await csrfToken()).toEqual(token)
  expect(await listAccounts()).toEqual({ users: [account] })
  expect(fetchMock.mock.calls).toEqual([
    ['/api/auth/me', undefined], ['/api/auth/csrf', undefined], ['/api/admin/users', undefined],
  ])
})

test('login uses form encoding and preserves the original password and username', async () => {
  const fetchMock = stub(json(identity))
  const username = 'fixture user'
  const password = ' fixture+&= password '
  expect(await signIn(username, password, token)).toEqual(identity)
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const [path, init] = fetchMock.mock.calls[0]
  expect(path).toBe('/api/auth/login')
  expect(init.method).toBe('POST')
  expect(init.headers).toEqual({ [token.headerName]: token.token })
  expect(init.body).toBeInstanceOf(URLSearchParams)
  expect(Array.from(init.body.entries())).toEqual([['username', username], ['password', password]])
})

test('account and password writes retain explicit CSRF, payloads, and 204 handling', async () => {
  const fetchMock = stub(
    json(identity.user, 201), json(account), json(account),
    new Response(null, { status: 204 }), new Response(null, { status: 204 }),
    new Response(null, { status: 204 }),
  )
  expect(await createAccount('fixture user', ' fixture password ', token)).toEqual(identity.user)
  expect(await changeAccountStatus(id, true, token)).toEqual(account)
  expect(await changeAccountRole(id, 'USER', token)).toEqual(account)
  expect(await resetPassword(id, ' fixture temporary ', token)).toBeUndefined()
  expect(await changePassword(' fixture new password ', token)).toBeUndefined()
  expect(await signOut(token)).toBeUndefined()
  const headers = { 'Content-Type': 'application/json', [token.headerName]: token.token }
  expect(fetchMock.mock.calls).toEqual([
    ['/api/admin/users', { method: 'POST', headers, body: JSON.stringify({ username: 'fixture user', password: ' fixture password ' }) }],
    ['/api/admin/users/42/enabled', { method: 'PUT', headers, body: JSON.stringify({ enabled: true }) }],
    ['/api/admin/users/42/role', { method: 'PUT', headers, body: JSON.stringify({ role: 'USER' }) }],
    ['/api/admin/users/42/reset-password', { method: 'POST', headers, body: JSON.stringify({ temporaryPassword: ' fixture temporary ' }) }],
    ['/api/auth/change-password', { method: 'POST', headers, body: JSON.stringify({ newPassword: ' fixture new password ' }) }],
    ['/api/auth/logout', { method: 'POST', headers: { [token.headerName]: token.token } }],
  ])
})

test('valid HTTP problem preserves actual status, request ID and contract field errors', async () => {
  const problem = {
    code: 'VALIDATION_FAILED', message: 'Please check the supplied fields.',
    request_id: 'fixture-request',
    errors: [{ field: 'username', code: 'INVALID_FORMAT', message: 'Invalid username.' }],
  }
  const fetchMock = stub(json(problem, 400))
  const result = createAccount('fixture user', 'fixture password', token)
  await expect(result).rejects.toBeInstanceOf(AuthError)
  await expect(result).rejects.toMatchObject({ status: 400, problem })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  ['unexpected success status', () => json(identity, 201)],
  ['missing success body', () => new Response(null, { status: 204 })],
  ['invalid JSON', () => new Response('invalid JSON', { status: 200 })],
])('identity recovery rejects %s without retry', async (_label, reply) => {
  const fetchMock = stub(reply())
  await expect(currentIdentity()).rejects.toThrow()
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  ['HTML error', () => new Response('<html>failure</html>', { status: 503 })],
  ['empty error', () => new Response(null, { status: 503 })],
  ['unreadable success', () => new Response('invalid JSON', { status: 200 })],
])('unconfirmed write remains an error, not a confirmed rollback: %s', async (_label, reply) => {
  const fetchMock = stub(reply())
  const result = changeAccountStatus(id, false, token)
  await expect(result).rejects.toThrow()
  await expect(result).rejects.not.toBeInstanceOf(AuthError)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  new TypeError('fixture network failure'),
  new DOMException('fixture cancellation', 'AbortError'),
])('transport rejection never silently replays a write', async failure => {
  const fetchMock = vi.fn().mockRejectedValue(failure)
  vi.stubGlobal('fetch', fetchMock)
  const result = changeAccountStatus(id, false, token)
  await expect(result).rejects.toThrow()
  await expect(result).rejects.not.toBeInstanceOf(AuthError)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('expected 204 resolves without a JSON decode, unexpected 204 does not confirm a read', async () => {
  const empty = new Response(null, { status: 204 })
  const parse = vi.spyOn(empty, 'json')
  const fetchMock = stub(empty, new Response(null, { status: 204 }))
  expect(await apiRequest<void>('/api/auth/logout', { method: 'POST' }, 204)).toBeUndefined()
  expect(parse).not.toHaveBeenCalled()
  await expect(apiRequest<unknown>('/api/auth/me', undefined, 200)).rejects.toThrow()
  expect(fetchMock).toHaveBeenCalledTimes(2)
})
