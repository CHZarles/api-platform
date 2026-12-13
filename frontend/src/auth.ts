import { fetchOnce, readJson, requireExpectedStatus } from './lib/httpClient'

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
    && (value.request_id === undefined || typeof value.request_id === 'string')
    && (value.errors === undefined || (Array.isArray(value.errors) && value.errors.every(item => record(item)
      && Object.keys(item).every(key => ['field', 'code', 'message'].includes(key))
      && typeof item.field === 'string' && typeof item.message === 'string'
      && (item.code === undefined || typeof item.code === 'string'))))
}

export async function apiRequest<T>(path: string, options?: RequestInit, expectedStatus?: number): Promise<T> {
  const response = await fetchOnce(path, options)
  if (!response.ok) {
    const problem = await readJson(response)
    if (!isProblem(problem)) throw new Error('Invalid HTTP problem')
    // Domain callers continue to decide which status/code combinations are known.
    throw new AuthError(problem, response.status)
  }
  requireExpectedStatus(response, expectedStatus)
  // Historical callers retain their signatures; domain-specific validators are
  // responsible for the shape of successful data.
  return response.status === 204 ? undefined as T : await readJson(response) as T
}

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
export const currentIdentity = async () => parseIdentity(await apiRequest<unknown>('/api/auth/me', undefined, 200))
export const csrfToken = () => apiRequest<Token>('/api/auth/csrf')

// 登录成功与身份恢复采用同一数据约束，防止无效成功响应进入页面。
export async function signIn(username: string, password: string, csrf: Token) {
  return parseIdentity(await apiRequest<unknown>('/api/auth/login', {
    method: 'POST',
    headers: { [csrf.headerName]: csrf.token },
    body: new URLSearchParams({ username, password }),
  }, 200))
}

export function signOut(csrf: Token) {
  return apiRequest<void>('/api/auth/logout', { method: 'POST', headers: { [csrf.headerName]: csrf.token } })
}

export function createAccount(username: string, password: string, csrf: Token) {
  return apiRequest<Identity['user']>('/api/admin/users', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ username, password }),
  })
}

// 读取管理员可见的当前账号状态，供列表展示与结果未知时核对。
export function listAccounts() {
  return apiRequest<{ users: Account[] }>('/api/admin/users')
}

// 以明确的目标状态更新账号，调用方决定何时手动重试。
export function changeAccountStatus(id: string, enabled: boolean, csrf: Token) {
  return apiRequest<Account>(`/api/admin/users/${id}/enabled`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ enabled }),
  })
}

// 发送已确认的目标角色；角色变化后目标用户必须重新登录。
export function changeAccountRole(id: string, role: Account['role'], csrf: Token) {
  return apiRequest<Account>(`/api/admin/users/${id}/role`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ role }),
  })
}

// 管理员指定临时密码，服务端同时撤销目标全部旧会话。
export function resetPassword(id: string, temporaryPassword: string, csrf: Token) {
  return apiRequest<void>(`/api/admin/users/${id}/reset-password`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ temporaryPassword }),
  })
}

// 待改密身份设置自己的新密码，成功后必须重新登录。
export function changePassword(newPassword: string, csrf: Token) {
  return apiRequest<void>('/api/auth/change-password', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ newPassword }),
  })
}
