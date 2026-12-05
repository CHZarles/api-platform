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

async function authRequest<T>(path: string, options?: RequestInit): Promise<T> {
  const response = await fetch(`/api/auth/${path}`, options)
  if (!response.ok) throw new AuthError(await response.json())
  return response.status === 204 ? undefined as T : await response.json()
}

export const currentIdentity = () => authRequest<Identity>('me')
export const csrfToken = () => authRequest<Token>('csrf')

export function signIn(username: string, password: string, csrf: Token) {
  return authRequest<Identity>('login', {
    method: 'POST',
    headers: { [csrf.headerName]: csrf.token },
    body: new URLSearchParams({ username, password }),
  })
}

export function signOut(csrf: Token) {
  return authRequest<void>('logout', { method: 'POST', headers: { [csrf.headerName]: csrf.token } })
}
