import { useEffect, useState, type FormEvent } from 'react'
import { AuthError, changePassword, createAccount, csrfToken, currentIdentity, signIn, signOut, type Identity, type Token } from './auth'
import { Button } from './components/ui/button'
import { Input } from './components/ui/input'
import { UserManagement } from './UserManagement'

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
  const [managementBlocked, setManagementBlocked] = useState(false)
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [newPassword, setNewPassword] = useState('')
  const [passwordNeedsCheck, setPasswordNeedsCheck] = useState(false)
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({})
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [uncertainUsernames, setUncertainUsernames] = useState<string[]>([])
  const restricted = identity?.mustChangePassword === true
  const admin = identity?.user.role === 'ADMIN' && !restricted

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

  async function submitCredentials(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || busy || (admin && managementBlocked)) return
    setBusy(true)
    setError('')
    setNotice('')
    setFieldErrors({})
    try {
      if (admin) {
        const account = await createAccount(username, password, csrf)
        setUncertainUsernames(names => names.filter(name => name !== username))
        setNotice(`已创建普通用户 ${account.username}。`)
        setUsername('')
        setPassword('')
      } else {
        const signedIn = await signIn(username, password, csrf)
        setUsername('')
        setPassword('')
        setIdentity(signedIn)
        await loadToken(true)
      }
    } catch (failure) {
      if (errorCode(failure) === 'CSRF_TOKEN_INVALID') {
        await loadToken(admin, true)
      } else if (!admin && errorCode(failure) === 'PASSWORD_CHANGE_REQUIRED') {
        // Cookie 可能已在上次登录保存；只读恢复真实身份，不自动重发凭证。
        setPassword('')
        await restoreIdentity()
      } else if (await recoverSession(failure)) {
        return
      } else if (admin && (!(failure instanceof AuthError) || failure.problem.code === 'ACCOUNT_CREATE_OUTCOME_UNKNOWN')) {
        setUncertainUsernames(names => names.includes(username) ? names : [...names, username])
        setError(errorMessage(failure, '未收到开户结果，请先核对原账号。'))
      } else if (admin && errorCode(failure) === 'USERNAME_ALREADY_EXISTS' && uncertainUsernames.includes(username)) {
        setError('该用户名已存在，请先核对原账号。')
      } else if (admin && errorCode(failure) === 'SESSION_READ_FAILED') {
        setError('本次操作尚未执行，请重试。')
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
    setUsername('')
    setPassword('')
    setNewPassword('')
    setPasswordNeedsCheck(false)
    setFieldErrors({})
    setUncertainUsernames([])
    setNotice(message)
    await loadToken(false)
  }

  async function recoverSession(failure: unknown) {
    switch (errorCode(failure)) {
      case 'SESSION_EXPIRED': await returnToLogin('登录已过期，请重新登录'); return true
      case 'AUTHENTICATION_REQUIRED': await returnToLogin('登录已失效，请重新登录'); return true
      default: return false
    }
  }

  // 结果未知时只读身份核对，单独一次 401 不能证明改密成功。
  async function checkPasswordOutcome() {
    setBusy(true)
    setError('')
    try {
      const current = await currentIdentity()
      if (current.mustChangePassword) {
        setIdentity(current)
        setPasswordNeedsCheck(false)
        setNotice('暂时无法确认上次改密结果。当前仍需设置新密码，可手动重新提交。')
      } else {
        await returnToLogin('改密结果尚未确认，请用预期新密码登录核对。')
      }
    } catch (failure) {
      if (errorCode(failure) === 'AUTHENTICATION_REQUIRED' || errorCode(failure) === 'SESSION_EXPIRED') {
        await returnToLogin('改密结果尚未确认，请用预期新密码登录核对。')
      } else {
        setError(errorMessage(failure, '暂时无法核对改密结果，请重试读取。'))
      }
    } finally {
      setBusy(false)
    }
  }

  // 密码只保存在当前表单内存；CSRF 恢复后等待手动重提，未知结果禁止自动写重试。
  async function submitNewPassword(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || busy || passwordNeedsCheck) return
    setBusy(true)
    setError('')
    setNotice('')
    setFieldErrors({})
    try {
      await changePassword(newPassword, csrf)
      await returnToLogin('密码已更新，请用新密码重新登录。')
    } catch (failure) {
      if (await recoverSession(failure)) return
      if (errorCode(failure) === 'CSRF_TOKEN_INVALID') {
        await loadToken(true, true)
      } else if (!(failure instanceof AuthError) || errorCode(failure) === 'PASSWORD_CHANGE_OUTCOME_UNKNOWN') {
        setNewPassword('')
        setPasswordNeedsCheck(true)
        setNotice('暂时无法确认改密结果，请先核对。')
        await checkPasswordOutcome()
      } else {
        setError(errorMessage(failure, '本次操作未完成，请稍后重试。'))
        if (failure instanceof AuthError) {
          setFieldErrors(Object.fromEntries((failure.problem.errors ?? []).map(({ field, message }) => [field, message])))
        }
      }
    } finally {
      setBusy(false)
    }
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
      if (await recoverSession(failure)) return
      switch (errorCode(failure)) {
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

  // 状态操作重新提交时清除上次令牌恢复的提示，避免成功后仍要求重提。
  function clearManagementNotice() {
    setNotice('')
  }

  return (
    <main className={`mx-auto flex min-h-dvh ${admin ? 'max-w-3xl' : 'max-w-md'} flex-col justify-center px-5 py-10`}>
      <p className="mb-4 text-sm font-semibold tracking-wide text-muted-foreground">API Platform</p>
      <section aria-labelledby="page-title" className="space-y-5 rounded-xl border border-input bg-white p-6 shadow-sm sm:p-8">
        <h1 id="page-title" className="text-2xl font-semibold">{restricted ? '设置新密码' : identity ? '控制台' : '登录'}</h1>
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        {notice && <p role="status" className="text-sm text-muted-foreground">{notice}</p>}
        {checking ? <p role="status">正在读取登录状态…</p> : checkFailed ? (
          <Button type="button" onClick={() => void restoreIdentity()}>重试读取登录状态</Button>
        ) : (
          <>
            {identity && (
              <div className="space-y-5">
                <dl aria-label="当前身份" className="space-y-2 text-sm">
                  <div className="flex justify-between gap-4"><dt>用户名</dt><dd className="break-all font-medium">{identity.user.username}</dd></div>
                  <div className="flex justify-between gap-4"><dt>角色</dt><dd>{identity.user.role === 'ADMIN' ? '管理员' : '普通用户'}</dd></div>
                </dl>
                <Button type="button" disabled={!csrf || busy || passwordNeedsCheck} onClick={() => void logout()}>退出登录</Button>
              </div>
            )}
            {(!identity || admin) && (
              <form className={`space-y-4${admin ? ' border-t border-input pt-5' : ''}`}
                aria-labelledby={admin ? 'account-title' : 'page-title'} onSubmit={submitCredentials}>
                {admin && <h2 id="account-title" className="text-lg font-semibold">创建普通用户</h2>}
                <div className="space-y-2">
                  <label className="text-sm font-medium" htmlFor="username">用户名</label>
                  <Input id="username" name="username" autoComplete={admin ? 'section-colleague username' : 'username'}
                    value={username} required disabled={busy || (admin && managementBlocked)}
                    aria-invalid={!!fieldErrors.username} aria-describedby={fieldErrors.username ? 'username-error' : undefined}
                    onChange={event => setUsername(event.target.value)} />
                  {fieldErrors.username && <p id="username-error" className="text-sm text-destructive">{fieldErrors.username}</p>}
                </div>
                <div className="space-y-2">
                  <label className="text-sm font-medium" htmlFor="password">密码</label>
                  <Input id="password" name="password" type="password"
                    autoComplete={admin ? 'section-colleague new-password' : 'current-password'}
                    value={password} required disabled={busy || (admin && managementBlocked)}
                    aria-invalid={!!fieldErrors.password} aria-describedby={fieldErrors.password ? 'password-error' : undefined}
                    onChange={event => setPassword(event.target.value)} />
                  {fieldErrors.password && <p id="password-error" className="text-sm text-destructive">{fieldErrors.password}</p>}
                </div>
                <Button type="submit" disabled={!csrf || busy || (admin && managementBlocked)}>{admin ? '创建账号' : '登录'}</Button>
              </form>
            )}
            {restricted && (
              <form aria-labelledby="page-title" className="space-y-4" onSubmit={submitNewPassword}>
                <p className="text-sm text-muted-foreground">请设置与临时密码不同的新密码，完成后重新登录。</p>
                <div className="space-y-2">
                  <label htmlFor="new-password" className="text-sm font-medium">新密码</label>
                  <Input id="new-password" type="password" autoComplete="new-password" required value={newPassword}
                    disabled={busy || passwordNeedsCheck} onChange={event => setNewPassword(event.target.value)}
                    aria-invalid={!!fieldErrors.newPassword} aria-describedby={fieldErrors.newPassword ? 'new-password-error' : undefined} />
                  {fieldErrors.newPassword && <p id="new-password-error" className="text-sm text-destructive">{fieldErrors.newPassword}</p>}
                </div>
                <Button type="submit" disabled={!csrf || busy || passwordNeedsCheck}>设置新密码</Button>
                {passwordNeedsCheck && <Button type="button" disabled={busy}
                  onClick={() => void checkPasswordOutcome()}>重试核对改密结果</Button>}
              </form>
            )}
            {!csrf && !busy && <Button type="button" onClick={() => void retryToken()}>重试获取验证信息</Button>}
            {admin && <UserManagement currentUserId={identity.user.id} csrf={csrf}
              externalBusy={busy} onWriteBlockedChange={setManagementBlocked}
              recoverSession={recoverSession} refreshToken={() => loadToken(true, true)} clearNotice={clearManagementNotice} />}
          </>
        )}
      </section>
    </main>
  )
}
