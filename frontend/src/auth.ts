export type Identity = {
  user: { id: string; username: string; role: 'ADMIN' | 'USER' }
  expiresAt: string
}

export type Token = { headerName: string; token: string }
type Field = 'username' | 'password'
type Problem = { code: string; message: string; errors?: { field: Field; message: string }[] }

export class AuthError extends Error {
  constructor(readonly problem: Problem) {
    super(problem.message)
  }
}

async function apiRequest<T>(path: string, options?: RequestInit): Promise<T> {
  const response = await fetch(path, options)
  if (!response.ok) throw new AuthError(await response.json())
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
