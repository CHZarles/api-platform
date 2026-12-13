import { AuthError, type Token } from '../../auth'
import { fetchOnce, readJson, requireExpectedStatus, requireJsonMedia } from '../../lib/httpClient'

export type ManagedApi = {
  apiId: string
  invocationPath: string
  sourceDraftId: string
  sourceRevision: number
  versionNumber: number
  status: 'PUBLISHED' | 'UNPUBLISHED' | 'ARCHIVED'
}

export class AdminApiReadError extends Error {
  constructor(readonly kind: 'invalid-input' | 'unverified-result') {
    super(kind === 'invalid-input' ? 'API 编号无效。' : '暂时无法读取 API 当前状态。')
  }
}

export class AdminApiCsrfError extends Error {
  constructor() { super('当前验证信息不可用，请重新获取。') }
}

export class AdminApiWriteError extends Error {
  readonly kind = 'outcome-unknown' as const
  constructor() { super('暂时无法确认下架结果。') }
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

export function hasValidCsrfToken(value: unknown): value is Token {
  return record(value, ['headerName', 'token'])
    && typeof value.headerName === 'string' && /^[A-Za-z0-9-]+$/.test(value.headerName)
    && typeof value.token === 'string' && /^[\x21-\x7E]+$/.test(value.token)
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

const archiveRejections: readonly (readonly [number, string, string])[] = [
  [400, 'INVALID_REQUEST', 'API 管理地址有误。'],
  [401, 'AUTHENTICATION_REQUIRED', '登录已失效，请重新登录。'],
  [401, 'SESSION_EXPIRED', '登录已过期，请重新登录。'],
  [403, 'CSRF_TOKEN_INVALID', '页面验证信息已过期，请重新获取后重新确认。'],
  [403, 'PASSWORD_CHANGE_REQUIRED', '请先完成密码修改。'],
  [403, 'ADMIN_REQUIRED', '当前账号不能管理 API。'],
  [404, 'ADMIN_API_NOT_FOUND', '本次未查到此 API。'],
  [409, 'API_NOT_UNPUBLISHED', '请先下架 API，再进行归档。'],
  [503, 'SESSION_READ_FAILED', '暂时无法读取登录状态。'],
  [503, 'ACCOUNT_STATUS_READ_FAILED', '暂时无法读取账号状态。'],
  [503, 'ADMIN_API_READ_FAILED', '暂时无法读取 API 当前状态。'],
  [503, 'API_ARCHIVE_FAILED', '服务端已确认本次归档未完成。'],
  [503, 'API_ARCHIVE_OUTCOME_UNKNOWN', '暂时无法确认归档结果。'],
]

const writeRejections: readonly (readonly [number, string, string])[] = [
  [400, 'INVALID_REQUEST', 'API 管理地址有误。'],
  [401, 'AUTHENTICATION_REQUIRED', '登录已失效，请重新登录。'],
  [401, 'SESSION_EXPIRED', '登录已过期，请重新登录。'],
  [403, 'CSRF_TOKEN_INVALID', '页面验证信息已过期，请重新获取后重新确认。'],
  [403, 'PASSWORD_CHANGE_REQUIRED', '请先完成密码修改。'],
  [403, 'ADMIN_REQUIRED', '当前账号不能管理 API。'],
  [404, 'ADMIN_API_NOT_FOUND', '本次未查到此 API。'],
  [409, 'API_ARCHIVED', '此 API 已归档。'],
  [503, 'SESSION_READ_FAILED', '暂时无法读取登录状态。'],
  [503, 'ACCOUNT_STATUS_READ_FAILED', '暂时无法读取账号状态。'],
  [503, 'ADMIN_API_READ_FAILED', '暂时无法读取 API 当前状态。'],
  [503, 'API_UNPUBLISH_FAILED', '服务端已确认本次下架未完成。'],
  [503, 'API_UNPUBLISH_OUTCOME_UNKNOWN', '暂时无法确认下架结果。'],
]

function unverified(): never { throw new AdminApiReadError('unverified-result') }
function unknownWrite(): never { throw new AdminApiWriteError() }

function problemFailure(status: number, body: unknown, requestId: string,
  table: readonly (readonly [number, string, string])[], fallback: () => never): never {
  if (!record(body, ['code', 'message', 'request_id'], ['errors'])
    || typeof body.code !== 'string' || typeof body.message !== 'string'
    || body.request_id !== requestId
    || (body.errors !== undefined && (!Array.isArray(body.errors) || !body.errors.every(error =>
      record(error, ['field', 'message'], ['code']) && typeof error.field === 'string'
      && typeof error.message === 'string' && (error.code === undefined || typeof error.code === 'string'))))) return fallback()
  const known = table.find(([expectedStatus, code]) => expectedStatus === status && code === body.code)
  if (!known) return fallback()
  throw new AdminApiRejection({ code: known[1], message: known[2] }, known[0])
}

function statusValue(value: unknown, id: string, fallback: () => never = unverified): ManagedApi {
  if (!record(value, ['apiId', 'invocationPath', 'sourceDraftId', 'sourceRevision', 'versionNumber', 'status'])
    || value.apiId !== id || value.invocationPath !== '/api/invoke/' + id || !isManagedApiId(value.sourceDraftId)
    || typeof value.sourceRevision !== 'number' || !Number.isSafeInteger(value.sourceRevision) || value.sourceRevision < 0
    || typeof value.versionNumber !== 'number' || !Number.isInteger(value.versionNumber)
    || value.versionNumber < 1 || value.versionNumber > 2147483647
    || (value.status !== 'PUBLISHED' && value.status !== 'UNPUBLISHED' && value.status !== 'ARCHIVED')) return fallback()
  return {
    apiId: id, invocationPath: value.invocationPath, sourceDraftId: value.sourceDraftId,
    sourceRevision: value.sourceRevision, versionNumber: value.versionNumber, status: value.status,
  }
}

function responseMetadata(response: Response): string {
  const requestId = response.headers.get('X-Request-ID')
  if (response.redirected || !requestId || !requestId.trim()
    || !response.headers.get('Cache-Control')?.split(',').some(part => part.trim().toLowerCase() === 'no-store')) return ''
  return requestId
}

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
    requestId = responseMetadata(response)
    if (!requestId) return unverified()
    requireJsonMedia(response)
    if (response.ok) requireExpectedStatus(response, 200)
    body = await readJson(response)
  } catch { return unverified() }
  if (!response.ok) return problemFailure(response.status, body, requestId, readRejections, unverified)
  return statusValue(body, id)
}

// One explicit user confirmation produces exactly one POST. Any transport,
// malformed-success or unrecognized result is unknown and must be reconciled by
// GET only; this function never retries, refreshes CSRF or calls the upstream.
export async function unpublishManagedApi(id: string, csrf: Token): Promise<ManagedApi> {
  if (!isManagedApiId(id)) throw new AdminApiReadError('invalid-input')
  if (!hasValidCsrfToken(csrf)) throw new AdminApiCsrfError()
  let response: Response
  let body: unknown
  let requestId: string
  try {
    response = await fetchOnce('/api/admin/apis/' + id + '/unpublish', {
      method: 'POST',
      headers: { Accept: 'application/json', [csrf.headerName]: csrf.token },
      credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    })
    requestId = responseMetadata(response)
    if (!requestId) return unknownWrite()
    requireJsonMedia(response)
    if (response.ok) requireExpectedStatus(response, 200)
    body = await readJson(response)
  } catch { return unknownWrite() }
  if (!response.ok) return problemFailure(response.status, body, requestId, writeRejections, unknownWrite)
  const value = statusValue(body, id, unknownWrite)
  if (value.status !== 'UNPUBLISHED') return unknownWrite()
  return value
}


export class AdminApiArchiveError extends Error {
  readonly kind = 'outcome-unknown' as const
  constructor() { super('暂时无法确认归档结果。') }
}

function unknownArchive(): never { throw new AdminApiArchiveError() }

// Archiving is a distinct lifecycle command. It is available only after a
// current management GET reports UNPUBLISHED; this adapter never retries.
export async function archiveManagedApi(id: string, csrf: Token): Promise<ManagedApi> {
  if (!isManagedApiId(id)) throw new AdminApiReadError('invalid-input')
  if (!hasValidCsrfToken(csrf)) throw new AdminApiCsrfError()
  let response: Response
  let body: unknown
  let requestId: string
  try {
    response = await fetchOnce('/api/admin/apis/' + id + '/archive', {
      method: 'POST',
      headers: { Accept: 'application/json', [csrf.headerName]: csrf.token },
      credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    })
    requestId = responseMetadata(response)
    if (!requestId) return unknownArchive()
    requireJsonMedia(response)
    if (response.ok) requireExpectedStatus(response, 200)
    body = await readJson(response)
  } catch { return unknownArchive() }
  if (!response.ok) return problemFailure(response.status, body, requestId, archiveRejections, unknownArchive)
  const value = statusValue(body, id, unknownArchive)
  if (value.status !== 'ARCHIVED') return unknownArchive()
  return value
}
