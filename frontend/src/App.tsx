import { useEffect, useState, type FormEvent } from 'react'
import { AuthError, csrfToken, currentIdentity, signIn, signOut, type Identity, type Token } from './auth'
import { Button } from './components/ui/button'
import { Input } from './components/ui/input'

function errorCode(error: unknown) {
  return error instanceof AuthError ? error.problem.code : undefined
}

function errorMessage(error: unknown, fallback: string) {
  return error instanceof AuthError ? error.message : fallback
}

export default function App() {
  const [identity, setIdentity] = useState<Identity | null>(null)
  const [checking, setChecking] = useState(true)
  const [checkFailed, setCheckFailed] = useState(false)
  const [csrf, setCsrf] = useState<Token | null>(null)
  const [needsResubmit, setNeedsResubmit] = useState(false)
  const [busy, setBusy] = useState(false)
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({})
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  async function loadToken(signedIn: boolean, afterRefresh = false) {
    setCsrf(null)
    setNeedsResubmit(afterRefresh)
    try {
      setCsrf(await csrfToken())
      if (afterRefresh) setNotice('页面验证信息已更新，请重新提交')
    } catch (failure) {
      setError(errorMessage(failure, '未能获取页面验证信息，请检查连接后重试'))
      if (signedIn) setNotice('已登录，暂时无法提交操作，请重试获取验证信息。')
    }
  }

  async function restoreIdentity() {
    setChecking(true)
    setCheckFailed(false)
    setError('')
    setNotice('')
    try {
      setIdentity(await currentIdentity())
      await loadToken(true)
    } catch (failure) {
      if (errorCode(failure) === 'AUTHENTICATION_REQUIRED' || errorCode(failure) === 'SESSION_EXPIRED') {
        setIdentity(null)
        if (errorCode(failure) === 'SESSION_EXPIRED') setNotice('登录已过期，请重新登录')
        await loadToken(false)
      } else {
        setCheckFailed(true)
        setError(errorMessage(failure, '未能读取登录状态，请检查连接后重试。'))
      }
    } finally {
      setChecking(false)
    }
  }

  useEffect(() => { void restoreIdentity() }, [])

  async function login(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || busy) return
    setBusy(true)
    setError('')
    setNotice('')
    setFieldErrors({})
    try {
      setIdentity(await signIn(username, password, csrf))
      setUsername('')
      setPassword('')
      await loadToken(true)
    } catch (failure) {
      if (errorCode(failure) === 'CSRF_TOKEN_INVALID') {
        await loadToken(false, true)
      } else {
        setError(errorMessage(failure, '未能完成登录，请检查连接后重试。'))
        if (failure instanceof AuthError) {
          setFieldErrors(Object.fromEntries((failure.problem.errors ?? []).map(({ field, message }) => [field, message])))
        }
      }
    } finally {
      setBusy(false)
    }
  }

  async function returnToLogin(message = '') {
    setIdentity(null)
    setNotice(message)
    await loadToken(false)
  }

  async function logout() {
    if (!csrf || busy) return
    setBusy(true)
    setError('')
    setNotice('')
    try {
      await signOut(csrf)
      await returnToLogin()
    } catch (failure) {
      switch (errorCode(failure)) {
        case 'SESSION_EXPIRED': await returnToLogin('登录已过期，请重新登录'); break
        case 'AUTHENTICATION_REQUIRED': await returnToLogin('登录已失效，请重新登录'); break
        case 'CSRF_TOKEN_INVALID': await loadToken(true, true); break
        case 'SESSION_READ_FAILED': setError('本次操作尚未执行，请重试。'); break
        default: setError(errorMessage(failure, '暂时无法确认已退出，请重试。'))
      }
    } finally {
      setBusy(false)
    }
  }

  async function retryToken() {
    setBusy(true)
    setError('')
    setNotice('')
    try {
      await loadToken(identity !== null, needsResubmit)
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="mx-auto flex min-h-dvh max-w-md flex-col justify-center px-5 py-10">
      <p className="mb-4 text-sm font-semibold tracking-wide text-muted-foreground">API Platform</p>
      <section aria-labelledby="page-title" className="space-y-5 rounded-xl border border-input bg-white p-6 shadow-sm sm:p-8">
        <h1 id="page-title" className="text-2xl font-semibold">{identity ? '控制台' : '登录'}</h1>
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        {notice && <p role="status" className="text-sm text-muted-foreground">{notice}</p>}
        {checking ? <p role="status">正在读取登录状态…</p> : checkFailed ? (
          <Button type="button" onClick={() => void restoreIdentity()}>重试读取登录状态</Button>
        ) : (
          <>
            {identity ? (
              <div className="space-y-5">
                <dl className="space-y-2 text-sm">
                  <div className="flex justify-between gap-4"><dt>用户名</dt><dd className="break-all font-medium">{identity.user.username}</dd></div>
                  <div className="flex justify-between gap-4"><dt>角色</dt><dd>{identity.user.role === 'ADMIN' ? '管理员' : '普通用户'}</dd></div>
                </dl>
                <Button type="button" disabled={!csrf || busy} onClick={() => void logout()}>退出登录</Button>
              </div>
            ) : (
              <form className="space-y-4" onSubmit={login}>
                <div className="space-y-2">
                  <label className="text-sm font-medium" htmlFor="username">用户名</label>
                  <Input id="username" name="username" autoComplete="username" value={username} required
                    aria-invalid={!!fieldErrors.username} aria-describedby={fieldErrors.username ? 'username-error' : undefined}
                    onChange={event => setUsername(event.target.value)} />
                  {fieldErrors.username && <p id="username-error" className="text-sm text-destructive">{fieldErrors.username}</p>}
                </div>
                <div className="space-y-2">
                  <label className="text-sm font-medium" htmlFor="password">密码</label>
                  <Input id="password" name="password" type="password" autoComplete="current-password" value={password} required
                    aria-invalid={!!fieldErrors.password} aria-describedby={fieldErrors.password ? 'password-error' : undefined}
                    onChange={event => setPassword(event.target.value)} />
                  {fieldErrors.password && <p id="password-error" className="text-sm text-destructive">{fieldErrors.password}</p>}
                </div>
                <Button type="submit" disabled={!csrf || busy}>登录</Button>
              </form>
            )}
            {!csrf && !busy && <Button type="button" onClick={() => void retryToken()}>重试获取验证信息</Button>}
          </>
        )}
      </section>
    </main>
  )
}
