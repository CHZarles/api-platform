import { afterEach, expect, test, vi } from 'vitest'
import {
  AuthError, changeAccountRole, changeAccountStatus, changePassword, createAccount,
  currentIdentity, resetPassword, signOut,
} from './auth'
import { createDraft, getDraft, updateDraft } from './apiDrafts'
import { HttpTransportError } from './lib/httpClient'

const token = { headerName: 'X-CSRF-TOKEN', token: 'fixture-token' }
const accountId = '42'
const draftId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const message = 'synthetic private response diagnostic'
const requestId = 'fixture-request'
const json = (body: unknown, status = 200) => Response.json(body, { status })
const problem = (code: string, status: number) => json({ code, message, request_id: requestId }, status)

function stub(response: Response) {
  const fetchMock = vi.fn().mockResolvedValue(response)
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

afterEach(() => vi.unstubAllGlobals())

const invalidPairs = [
  ['account create CSRF status mismatch', () => createAccount('fixture', 'fixture password', token), 'CSRF_TOKEN_INVALID', 500],
  ['account create wrong operation rollback', () => createAccount('fixture', 'fixture password', token), 'ROLE_UPDATE_FAILED', 503],
  ['status mismatch', () => changeAccountStatus(accountId, false, token), 'ACCOUNT_STATUS_UPDATE_FAILED', 409],
  ['role wrong operation', () => changeAccountRole(accountId, 'USER', token), 'ACCOUNT_STATUS_UPDATE_FAILED', 503],
  ['password reset mismatch', () => resetPassword(accountId, 'fixture password', token), 'CSRF_TOKEN_INVALID', 500],
  ['change password unknown code', () => changePassword('fixture password', token), 'UNRECOGNIZED_FAILURE', 503],
  ['identity status mismatch', () => currentIdentity(), 'SESSION_EXPIRED', 500],
  ['draft create mismatch', () => createDraft({ id: draftId, name: 'fixture' }, token), 'DRAFT_CREATE_FAILED', 500],
  ['draft update wrong operation', () => updateDraft(draftId, { revision: 0, name: 'fixture' }, token), 'DRAFT_CREATE_FAILED', 503],
  ['draft update conflict mismatch', () => updateDraft(draftId, { revision: 0, name: 'fixture' }, token), 'DRAFT_REVISION_CONFLICT', 503],
  ['draft read not-found mismatch', () => getDraft(draftId), 'DRAFT_NOT_FOUND', 503],
] as const

test.each(invalidPairs)('%s is not a known rejection or rollback', async (_label, call, code, status) => {
  const fetchMock = stub(problem(code, status))
  const result = call()
  await expect(result).rejects.toBeInstanceOf(HttpTransportError)
  await expect(result).rejects.not.toBeInstanceOf(AuthError)
  await expect(result).rejects.toMatchObject({ kind: 'unverified-rejection', status })
  try { await result } catch (error) {
    expect(error).not.toHaveProperty('problem')
    expect(error).not.toHaveProperty('cause')
    expect(JSON.stringify(error)).not.toContain(message)
  }
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  ['identity CSRF', () => createAccount('fixture', 'fixture password', token), 'CSRF_TOKEN_INVALID', 403],
  ['role confirmed rollback', () => changeAccountRole(accountId, 'USER', token), 'ROLE_UPDATE_FAILED', 503],
  ['draft create rollback', () => createDraft({ id: draftId, name: 'fixture' }, token), 'DRAFT_CREATE_FAILED', 503],
  ['draft update unknown', () => updateDraft(draftId, { revision: 0, name: 'fixture' }, token), 'DRAFT_UPDATE_OUTCOME_UNKNOWN', 503],
] as const)('%s retains the contract status and code', async (_label, call, code, status) => {
  const fetchMock = stub(problem(code, status))
  await expect(call()).rejects.toMatchObject({ status, problem: { code, message, request_id: requestId } })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('JSON-looking text error is unverified and not interpreted as a CSRF rejection', async () => {
  const fetchMock = stub(new Response(JSON.stringify({ code: 'CSRF_TOKEN_INVALID', message }), {
    status: 403, headers: { 'Content-Type': 'text/plain' },
  }))
  await expect(createAccount('fixture', 'fixture password', token)).rejects.toMatchObject({ kind: 'invalid-media', status: 403 })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('mismatching response request ID cannot confirm a rejection', async () => {
  const fetchMock = stub(Response.json({ code: 'CSRF_TOKEN_INVALID', message, request_id: requestId }, {
    status: 403, headers: { 'X-Request-ID': 'different-request' },
  }))
  await expect(createAccount('fixture', 'fixture password', token)).rejects.toMatchObject({ kind: 'unverified-rejection', status: 403 })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('malformed field errors cannot confirm a rejection', async () => {
  const fetchMock = stub(json({ code: 'VALIDATION_FAILED', message, errors: [{ field: 'password', message: 123 }] }, 400))
  await expect(createAccount('fixture', 'fixture password', token)).rejects.toMatchObject({ kind: 'unverified-rejection', status: 400 })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each([
  ['create account', () => createAccount('fixture', 'fixture password', token), 200],
  ['logout', () => signOut(token), 200],
  ['reset password', () => resetPassword(accountId, 'fixture password', token), 200],
  ['status update', () => changeAccountStatus(accountId, false, token), 201],
] as const)('%s requires its documented success status', async (_label, call, status) => {
  const fetchMock = stub(json({ id: accountId, username: 'fixture', role: 'USER' }, status))
  await expect(call()).rejects.toMatchObject({ kind: 'unexpected-status', status })
  expect(fetchMock).toHaveBeenCalledTimes(1)
})
