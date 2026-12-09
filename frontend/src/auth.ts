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

export async function apiRequest<T>(path: string, options?: RequestInit, expectedStatus?: number): Promise<T> {
  const response = await fetch(path, options)
  if (!response.ok) throw new AuthError(await response.json(), response.status)
  if (expectedStatus !== undefined && response.status !== expectedStatus) throw new Error('Unexpected response status')
  return response.status === 204 ? undefined as T : await response.json()
}

export const currentIdentity = () => apiRequest<Identity>('/api/auth/me')
export const csrfToken = () => apiRequest<Token>('/api/auth/csrf')

export function signIn(username: string, password: string, csrf: Token) {
  return apiRequest<Identity>('/api/auth/login', {
    method: 'POST',
    headers: { [csrf.headerName]: csrf.token },
    body: new URLSearchParams({ username, password }),
  })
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
