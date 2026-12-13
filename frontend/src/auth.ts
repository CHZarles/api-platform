import { fetchOnce, HttpTransportError, readJson, requireExpectedStatus, requireJsonMedia } from './lib/httpClient'

export type Identity = {
  user: { id: string; username: string; role: 'ADMIN' | 'USER' }
  expiresAt: string
  mustChangePassword: boolean
}

export type Token = { headerName: string; token: string }
export type Account = Identity['user'] & { enabled: boolean }
type Problem = { code: string; message: string; request_id?: string; errors?: { field: string; code?: string; message: string }[] }

export class AuthError extends Error {
  constructor(readonly problem: Problem, readonly status?: number) {
    super(problem.message)
  }
}

// Compatibility adapter: keep existing AuthError and call signatures. The shared
// transport never interprets a problem, retries or controls session recovery.
function record(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isProblem(value: unknown): value is Problem {
  return record(value) && Object.keys(value).every(key => ['code', 'message', 'request_id', 'errors'].includes(key))
    && typeof value.code === 'string' && typeof value.message === 'string'
    && (value.request_id === undefined || (typeof value.request_id === 'string' && /\P{White_Space}/u.test(value.request_id)))
    && (value.errors === undefined || (Array.isArray(value.errors) && value.errors.every(item => record(item)
      && Object.keys(item).every(key => ['field', 'code', 'message'].includes(key))
      && typeof item.field === 'string' && typeof item.message === 'string'
      && (item.code === undefined || typeof item.code === 'string'))))
}

export type RejectionPair = readonly [status: number, code: string]

export async function apiRequest<T>(
  path: string, options?: RequestInit, expectedStatus?: number, knownRejections?: readonly RejectionPair[],
): Promise<T> {
  const response = await fetchOnce(path, options)
  if (!response.ok) {
    requireJsonMedia(response)
    const problem = await readJson(response)
    const requestId = response.headers.get('X-Request-ID')
    if (!isProblem(problem) || (requestId !== null && requestId !== problem.request_id)
      || (knownRejections !== undefined && !knownRejections.some(([status, code]) => status === response.status && code === problem.code))) {
      // Do not attach the body or treat an unverified write rejection as rollback.
      throw new HttpTransportError('unverified-rejection', response.status)
    }
    throw new AuthError(problem, response.status)
  }
  requireExpectedStatus(response, expectedStatus)
  if (response.status === 204) return undefined as T
  requireJsonMedia(response)
  // Existing domain validators remain responsible for the success DTO.
  return await readJson(response) as T
}

// Identity HTTP contract: classify only the pairs valid for this operation.
// Keep the legacy public AuthError interface for already validated rejections.
const sessionRejections: readonly RejectionPair[] = [
  [401, 'AUTHENTICATION_REQUIRED'], [401, 'SESSION_EXPIRED'],
  [503, 'SESSION_READ_FAILED'], [503, 'ACCOUNT_STATUS_READ_FAILED'],
]
const writeRejections: readonly RejectionPair[] = [...sessionRejections, [403, 'CSRF_TOKEN_INVALID']]
const adminRejections: readonly RejectionPair[] = [
  [403, 'ADMIN_REQUIRED'], [403, 'PASSWORD_CHANGE_REQUIRED'],
]
const inputRejections: readonly RejectionPair[] = [
  [400, 'INVALID_REQUEST'], [415, 'UNSUPPORTED_MEDIA_TYPE'],
]
const targetRejections: readonly RejectionPair[] = [[400, 'INVALID_USER_ID'], [404, 'USER_NOT_FOUND']]
const identityRejections = {
  current: sessionRejections,
  csrf: [...sessionRejections, [503, 'CSRF_TOKEN_UNAVAILABLE']],
  login: [...writeRejections, ...inputRejections, [400, 'VALIDATION_FAILED'],
    [401, 'INVALID_CREDENTIALS'], [403, 'PASSWORD_CHANGE_REQUIRED'], [503, 'CREDENTIAL_READ_FAILED'],
    [503, 'CREDENTIAL_UPDATE_FAILED'], [503, 'SESSION_SAVE_FAILED']],
  logout: [...writeRejections, [503, 'SESSION_REVOCATION_FAILED']],
  create: [...writeRejections, ...adminRejections, ...inputRejections, [400, 'VALIDATION_FAILED'],
    [409, 'USERNAME_ALREADY_EXISTS'], [503, 'ACCOUNT_CREATE_FAILED'], [503, 'ACCOUNT_CREATE_OUTCOME_UNKNOWN']],
  list: [...sessionRejections, ...adminRejections],
  status: [...writeRejections, ...adminRejections, ...inputRejections, ...targetRejections,
    [409, 'SELF_DISABLE_FORBIDDEN'], [503, 'ACCOUNT_STATUS_UPDATE_FAILED'], [503, 'ACCOUNT_STATUS_OUTCOME_UNKNOWN']],
  role: [...writeRejections, ...adminRejections, ...inputRejections, ...targetRejections,
    [409, 'SELF_ROLE_CHANGE_FORBIDDEN'], [503, 'ROLE_UPDATE_FAILED'], [503, 'ROLE_UPDATE_OUTCOME_UNKNOWN']],
  reset: [...writeRejections, ...adminRejections, ...inputRejections, ...targetRejections,
    [400, 'VALIDATION_FAILED'], [409, 'SELF_RESET_FORBIDDEN'], [503, 'PASSWORD_RESET_FAILED'], [503, 'PASSWORD_RESET_OUTCOME_UNKNOWN']],
  password: [...writeRejections, ...inputRejections, [400, 'VALIDATION_FAILED'],
    [403, 'PASSWORD_CHANGE_NOT_REQUIRED'], [503, 'PASSWORD_CHANGE_FAILED'], [503, 'PASSWORD_CHANGE_OUTCOME_UNKNOWN']],
} satisfies Record<string, readonly RejectionPair[]>


// 身份成功响应先在网络边界验证，缺失改密状态不能获得目录资格。
function parseIdentity(value: unknown): Identity {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) throw new Error('Invalid identity')
  const identity = value as Record<string, unknown>
  if (typeof identity.user !== 'object' || identity.user === null || Array.isArray(identity.user)
    || typeof identity.mustChangePassword !== 'boolean' || typeof identity.expiresAt !== 'string') throw new Error('Invalid identity')
  const user = identity.user as Record<string, unknown>
  if (typeof user.id !== 'string' || typeof user.username !== 'string' || (user.role !== 'ADMIN' && user.role !== 'USER')) throw new Error('Invalid identity')
  return value as Identity
}

// 只有完整的实际 200 身份响应可以恢复当前会话。
export const currentIdentity = async () => parseIdentity(await apiRequest<unknown>('/api/auth/me', undefined, 200, identityRejections.current))
export const csrfToken = () => apiRequest<Token>('/api/auth/csrf', undefined, 200, identityRejections.csrf)

// 登录成功与身份恢复采用同一数据约束，防止无效成功响应进入页面。
export async function signIn(username: string, password: string, csrf: Token) {
  return parseIdentity(await apiRequest<unknown>('/api/auth/login', {
    method: 'POST',
    headers: { [csrf.headerName]: csrf.token },
    body: new URLSearchParams({ username, password }),
  }, 200, identityRejections.login))
}

export function signOut(csrf: Token) {
  return apiRequest<void>('/api/auth/logout', { method: 'POST', headers: { [csrf.headerName]: csrf.token } }, 204, identityRejections.logout)
}

export function createAccount(username: string, password: string, csrf: Token) {
  return apiRequest<Identity['user']>('/api/admin/users', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ username, password }),
  }, 201, identityRejections.create)
}

// 读取管理员可见的当前账号状态，供列表展示与结果未知时核对。
export function listAccounts() {
  return apiRequest<{ users: Account[] }>('/api/admin/users', undefined, 200, identityRejections.list)
}

// 以明确的目标状态更新账号，调用方决定何时手动重试。
export function changeAccountStatus(id: string, enabled: boolean, csrf: Token) {
  return apiRequest<Account>(`/api/admin/users/${id}/enabled`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ enabled }),
  }, 200, identityRejections.status)
}

// 发送已确认的目标角色；角色变化后目标用户必须重新登录。
export function changeAccountRole(id: string, role: Account['role'], csrf: Token) {
  return apiRequest<Account>(`/api/admin/users/${id}/role`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ role }),
  }, 200, identityRejections.role)
}

// 管理员指定临时密码，服务端同时撤销目标全部旧会话。
export function resetPassword(id: string, temporaryPassword: string, csrf: Token) {
  return apiRequest<void>(`/api/admin/users/${id}/reset-password`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ temporaryPassword }),
  }, 204, identityRejections.reset)
}

// 待改密身份设置自己的新密码，成功后必须重新登录。
export function changePassword(newPassword: string, csrf: Token) {
  return apiRequest<void>('/api/auth/change-password', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ newPassword }),
  }, 204, identityRejections.password)
}
