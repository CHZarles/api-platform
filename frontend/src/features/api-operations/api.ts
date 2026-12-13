import { AuthError } from '../../auth'
import { fetchOnce, readJson, requireExpectedStatus, requireJsonMedia } from '../../lib/httpClient'

export type ManagedApi = {
  apiId: string
  invocationPath: string
  sourceDraftId: string
  sourceRevision: number
  versionNumber: number
  status: 'PUBLISHED' | 'UNPUBLISHED'
}

export class AdminApiReadError extends Error {
  constructor(readonly kind: 'invalid-input' | 'unverified-result') {
    super(kind === 'invalid-input' ? 'API 编号无效。' : '暂时无法读取 API 当前状态。')
  }
}

export class AdminApiRejection extends AuthError {}

export function isAdminApiRejection(failure: unknown, status: number, ...codes: string[]) {
  return failure instanceof AdminApiRejection && failure.status === status && codes.includes(failure.problem.code)
}

export function isManagedApiId(value: unknown): value is string {
  return typeof value === 'string' && value.length === 36
    && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)
}

function record(value: unknown, required: string[], optional: string[] = []): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    && required.every(key => Object.hasOwn(value, key))
    && Object.keys(value).every(key => required.includes(key) || optional.includes(key))
}

const readRejections: readonly (readonly [number, string, string])[] = [
  [400, 'INVALID_REQUEST', 'API 管理地址有误。'],
  [401, 'AUTHENTICATION_REQUIRED', '登录已失效，请重新登录。'],
  [401, 'SESSION_EXPIRED', '登录已过期，请重新登录。'],
  [403, 'PASSWORD_CHANGE_REQUIRED', '请先完成密码修改。'],
  [403, 'ADMIN_REQUIRED', '当前账号不能管理 API。'],
  [404, 'ADMIN_API_NOT_FOUND', '本次未查到此 API。'],
  [503, 'SESSION_READ_FAILED', '暂时无法读取登录状态。'],
  [503, 'ACCOUNT_STATUS_READ_FAILED', '暂时无法读取账号状态。'],
  [503, 'ADMIN_API_READ_FAILED', '暂时无法读取 API 当前状态。'],
]

function unverified(): never { throw new AdminApiReadError('unverified-result') }

function reject(status: number, body: unknown, requestId: string): never {
  if (!record(body, ['code', 'message', 'request_id'], ['errors'])
    || typeof body.code !== 'string' || typeof body.message !== 'string'
    || body.request_id !== requestId
    || (body.errors !== undefined && (!Array.isArray(body.errors) || !body.errors.every(error =>
      record(error, ['field', 'message'], ['code']) && typeof error.field === 'string'
      && typeof error.message === 'string' && (error.code === undefined || typeof error.code === 'string'))))) return unverified()
  const known = readRejections.find(([expectedStatus, code]) => expectedStatus === status && code === body.code)
  if (!known) return unverified()
  // Never retain arbitrary server text or unverified fields in feature errors.
  throw new AdminApiRejection({ code: known[1], message: known[2] }, known[0])
}

function statusValue(value: unknown, id: string): ManagedApi {
  if (!record(value, ['apiId', 'invocationPath', 'sourceDraftId', 'sourceRevision', 'versionNumber', 'status'])
    || value.apiId !== id || value.invocationPath !== '/api/invoke/' + id || !isManagedApiId(value.sourceDraftId)
    || typeof value.sourceRevision !== 'number' || !Number.isSafeInteger(value.sourceRevision) || value.sourceRevision < 0
    || typeof value.versionNumber !== 'number' || !Number.isInteger(value.versionNumber)
    || value.versionNumber < 1 || value.versionNumber > 2147483647
    || (value.status !== 'PUBLISHED' && value.status !== 'UNPUBLISHED')) return unverified()
  return {
    apiId: id, invocationPath: value.invocationPath, sourceDraftId: value.sourceDraftId,
    sourceRevision: value.sourceRevision, versionNumber: value.versionNumber, status: value.status,
  }
}

// Read the current server pointer, not an immutable source receipt. No CSRF,
// write, redirect, persistence, automatic retry or upstream invocation.
export async function getManagedApi(id: string, signal?: AbortSignal): Promise<ManagedApi> {
  if (!isManagedApiId(id)) throw new AdminApiReadError('invalid-input')
  let response: Response
  let body: unknown
  let requestId: string
  try {
    response = await fetchOnce('/api/admin/apis/' + id, {
      method: 'GET', headers: { Accept: 'application/json' }, credentials: 'same-origin',
      cache: 'no-store', redirect: 'error', signal,
    })
    const header = response.headers.get('X-Request-ID')
    if (response.redirected || !header || !header.trim()
      || !response.headers.get('Cache-Control')?.split(',').some(part => part.trim().toLowerCase() === 'no-store')) return unverified()
    requestId = header
    requireJsonMedia(response)
    if (response.ok) requireExpectedStatus(response, 200)
    body = await readJson(response)
  } catch { return unverified() }
  if (!response.ok) return reject(response.status, body, requestId)
  return statusValue(body, id)
}
