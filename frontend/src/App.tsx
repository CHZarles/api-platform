import { useEffect, useRef, useState, type FormEvent } from 'react'
import { AuthError, changePassword, createAccount, csrfToken, currentIdentity, signIn, signOut, type Identity, type Token } from './auth'
import { UserManagement } from './UserManagement'
import { ApiDraftManagement } from './ApiDraftManagement'
import { ApiCatalog } from './ApiCatalog'
import { ApiKeys, isKeyAddress } from './features/api-keys/ApiKeys'
import { isCatalogRejection } from './apiCatalogs'
import { AppShell } from './components/AppShell'
import { AuthLayout } from './components/AuthLayout'
import { Button, Callout, Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle, DialogTrigger, Input, Label } from './components/ui'

function errorCode(error: unknown) {
  return error instanceof AuthError ? error.problem.code : undefined
}

function errorMessage(error: unknown, fallback: string) {
  return error instanceof AuthError ? error.message : fallback
}

export default function App() {
  const generation = useRef(0)
  const keyScope = useRef(0)
  const [hash, setHash] = useState(() => window.location.hash)
  const [identity, setIdentity] = useState<Identity | null>(null)
  const [checking, setChecking] = useState(true)
  const [checkFailed, setCheckFailed] = useState(false)
  const [csrf, setCsrf] = useState<Token | null>(null)
  const [needsResubmit, setNeedsResubmit] = useState(false)
  const [busy, setBusy] = useState(false)
  const [managementBlocked, setManagementBlocked] = useState(false)
  const [accountDialogOpen, setAccountDialogOpen] = useState(false)
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [newPassword, setNewPassword] = useState('')
  const [passwordNeedsCheck, setPasswordNeedsCheck] = useState(false)
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({})
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [uncertainUsernames, setUncertainUsernames] = useState<string[]>([])
  // 开户成功后让列表自己重读，页面不再需要一个“刷新”按钮。
  const [accountsRevision, setAccountsRevision] = useState(0)
  const restricted = identity?.mustChangePassword === true
  const admin = identity?.user.role === 'ADMIN' && !restricted
  const keyAddress = isKeyAddress(hash)
  const keysOpen = identity?.user.role === 'USER' && !restricted && keyAddress
  const catalogOpen = identity !== null && !restricted && !keyAddress && (!admin || hash.startsWith('#/catalog'))
  const usersOpen = admin && !keyAddress && !hash.startsWith('#/drafts') && !hash.startsWith('#/catalog')
  const renderedGeneration = generation.current
  const renderedKeyScope = keyScope.current

  async function loadToken(signedIn: boolean, afterRefresh = false, startedGeneration = generation.current) {
    if (generation.current !== startedGeneration) return
    setCsrf(null)
    setNeedsResubmit(afterRefresh)
    try {
      const token = await csrfToken()
      if (generation.current !== startedGeneration) return
      setCsrf(token)
      if (afterRefresh) setNotice('页面验证信息已更新，请重新提交')
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      setError(errorMessage(failure, '未能获取页面验证信息，请检查连接后重试'))
      if (signedIn) setNotice('已登录，暂时无法提交操作，请重试获取验证信息。')
    }
  }

  async function restoreIdentity() {
    const startedGeneration = ++generation.current
    setIdentity(null)
    setCsrf(null)
    setBusy(false)
    setChecking(true)
    setCheckFailed(false)
    setError('')
    setNotice('')
    try {
      const restored = await currentIdentity()
      if (generation.current !== startedGeneration) return
      setIdentity(restored)
      setChecking(false)
      void loadToken(true, false, startedGeneration)
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      if (isCatalogRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
        setIdentity(null)
        if (errorCode(failure) === 'SESSION_EXPIRED') setNotice('登录已过期，请重新登录')
        void loadToken(false, false, startedGeneration)
      } else {
        setCheckFailed(true)
        setError(errorMessage(failure, '未能读取登录状态，请检查连接后重试。'))
      }
    } finally {
      if (generation.current === startedGeneration) setChecking(false)
    }
  }

  useEffect(() => {
    void restoreIdentity()
    return () => { generation.current += 1 }
  }, [])

  useEffect(() => {
    const changed = () => setHash(window.location.hash)
    window.addEventListener('hashchange', changed)
    return () => window.removeEventListener('hashchange', changed)
  }, [])

  async function submitCredentials(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || busy || (admin && managementBlocked)) return
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    setNotice('')
    setFieldErrors({})
    try {
      if (admin) {
        const account = await createAccount(username, password, csrf)
        if (generation.current !== startedGeneration) return
        setUncertainUsernames(names => names.filter(name => name !== username))
        setNotice(`已创建普通用户 ${account.username}。`)
        setUsername('')
        setPassword('')
        setAccountDialogOpen(false)
        setAccountsRevision(value => value + 1)
      } else {
        const signedIn = await signIn(username, password, csrf)
        if (generation.current !== startedGeneration) return
        generation.current += 1
        setUsername('')
        setPassword('')
        setIdentity(signedIn)
        setBusy(false)
        await loadToken(true)
      }
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      if (errorCode(failure) === 'CSRF_TOKEN_INVALID') {
        await loadToken(admin, true, startedGeneration)
      } else if (!admin && errorCode(failure) === 'PASSWORD_CHANGE_REQUIRED') {
        // Cookie 可能已在上次登录保存；只读恢复真实身份，不自动重发凭证。
        setPassword('')
        await restoreIdentity()
      } else if (await recoverSession(failure, startedGeneration)) {
        return
      } else if (generation.current !== startedGeneration) {
        return
      } else if (admin && (!(failure instanceof AuthError) || failure.problem.code === 'ACCOUNT_CREATE_OUTCOME_UNKNOWN')) {
        setUncertainUsernames(names => names.includes(username) ? names : [...names, username])
        setError(errorMessage(failure, '未收到开户结果，请先核对原账号。'))
        // 结果未知时重读列表，让用户先看见账号是否已经创建。
        setAccountsRevision(value => value + 1)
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
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  async function returnToLogin(message = '') {
    generation.current += 1
    setIdentity(null)
    setUsername('')
    setPassword('')
    setNewPassword('')
    setPasswordNeedsCheck(false)
    setFieldErrors({})
    setUncertainUsernames([])
    setBusy(false)
    setManagementBlocked(false)
    setAccountDialogOpen(false)
    setNotice(message)
    await loadToken(false)
  }

  async function recoverSession(failure: unknown, startedGeneration = generation.current) {
    if (generation.current !== startedGeneration) return true
    switch (errorCode(failure)) {
      case 'SESSION_EXPIRED': await returnToLogin('登录已过期，请重新登录'); return true
      case 'AUTHENTICATION_REQUIRED': await returnToLogin('登录已失效，请重新登录'); return true
      default: return false
    }
  }

  // 结果未知时只读身份核对，单独一次 401 不能证明改密成功。
  async function checkPasswordOutcome() {
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    try {
      const current = await currentIdentity()
      if (generation.current !== startedGeneration) return
      if (current.mustChangePassword) {
        setIdentity(current)
        setPasswordNeedsCheck(false)
        setNotice('暂时无法确认上次改密结果。当前仍需设置新密码，可手动重新提交。')
      } else {
        await returnToLogin('改密结果尚未确认，请用预期新密码登录核对。')
      }
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      if (errorCode(failure) === 'AUTHENTICATION_REQUIRED' || errorCode(failure) === 'SESSION_EXPIRED') {
        await returnToLogin('改密结果尚未确认，请用预期新密码登录核对。')
      } else {
        setError(errorMessage(failure, '暂时无法核对改密结果，请重试读取。'))
      }
    } finally {
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  // 密码只保存在当前表单内存；CSRF 恢复后等待手动重提，未知结果禁止自动写重试。
  async function submitNewPassword(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || busy || passwordNeedsCheck) return
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    setNotice('')
    setFieldErrors({})
    try {
      await changePassword(newPassword, csrf)
      if (generation.current !== startedGeneration) return
      await returnToLogin('密码已更新，请用新密码重新登录。')
    } catch (failure) {
      if (generation.current !== startedGeneration || await recoverSession(failure, startedGeneration) || generation.current !== startedGeneration) return
      if (errorCode(failure) === 'CSRF_TOKEN_INVALID') {
        await loadToken(true, true, startedGeneration)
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
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  async function logout() {
    if (!csrf || busy) return
    // Invalidate Key callbacks at logout initiation, even when the server outcome is unknown.
    keyScope.current += 1
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    setNotice('')
    try {
      await signOut(csrf)
      if (generation.current !== startedGeneration) return
      await returnToLogin()
    } catch (failure) {
      if (generation.current !== startedGeneration || await recoverSession(failure, startedGeneration) || generation.current !== startedGeneration) return
      switch (errorCode(failure)) {
        case 'CSRF_TOKEN_INVALID': await loadToken(true, true, startedGeneration); break
        case 'SESSION_READ_FAILED': setError('本次操作尚未执行，请重试。'); break
        default: setError(errorMessage(failure, '暂时无法确认已退出，请重试。'))
      }
    } finally {
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  async function retryToken() {
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    setNotice('')
    try {
      await loadToken(identity !== null, needsResubmit)
    } finally {
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  // 管理操作重新提交时清除上次令牌恢复的提示，避免成功后仍要求重提。
  function clearManagementNotice() {
    setNotice('')
  }

  // 反馈条：错误用红、通知用中性灰，与 Tremor Callout 对齐；弹窗打开期间只在弹窗内渲染一份。
  const feedback = <>
    {error && <Callout variant="error" role="alert" className="animate-slide-down-and-fade" title={error} />}
    {notice && <Callout variant="neutral" role="status" className="animate-slide-down-and-fade" title={notice} />}
  </>

  // 登录与开户共用一组字段；密码输入按 Tremor Input 自带显示/隐藏切换。
  function credentialFields(forAdmin: boolean) {
    const disabled = busy || (forAdmin && managementBlocked)
    return <>
      <div className="space-y-2">
        <Label htmlFor="username">用户名</Label>
        <Input id="username" name="username" autoComplete={forAdmin ? 'section-colleague username' : 'username'}
          value={username} required disabled={disabled} hasError={!!fieldErrors.username}
          aria-invalid={!!fieldErrors.username} aria-describedby={fieldErrors.username ? 'username-error' : undefined}
          onChange={event => setUsername(event.target.value)} />
        {fieldErrors.username && <p id="username-error" className="text-sm text-destructive">{fieldErrors.username}</p>}
      </div>
      <div className="space-y-2">
        <Label htmlFor="password">密码</Label>
        <Input id="password" name="password" type="password" autoComplete={forAdmin ? 'section-colleague new-password' : 'current-password'}
          value={password} required disabled={disabled} hasError={!!fieldErrors.password}
          aria-invalid={!!fieldErrors.password} aria-describedby={fieldErrors.password ? 'password-error' : undefined}
          onChange={event => setPassword(event.target.value)} />
        {fieldErrors.password && <p id="password-error" className="text-sm text-destructive">{fieldErrors.password}</p>}
      </div>
    </>
  }

  const loginForm = <form className="space-y-5" aria-labelledby="page-title" onSubmit={submitCredentials}>
    {credentialFields(false)}
    <Button className="w-full" type="submit" disabled={!csrf || busy}>登录</Button>
  </form>

  const accountForm = <form className="space-y-5" aria-labelledby="account-title" onSubmit={submitCredentials}>
    {credentialFields(true)}
    <Button className="w-full" type="submit" disabled={!csrf || busy || managementBlocked}>创建账号</Button>
  </form>

  // 开户改为 Tremor Dialog：用户管理页不再常驻开户表单，需要时点“创建用户”弹出。
  const createAccountDialog = admin && (
    <Dialog open={accountDialogOpen} onOpenChange={setAccountDialogOpen}>
      <DialogTrigger asChild>
        <Button>创建用户</Button>
      </DialogTrigger>
      <DialogContent aria-labelledby="account-title">
        <DialogHeader>
          <DialogTitle id="account-title">创建普通用户</DialogTitle>
          <DialogDescription>为团队成员创建账号，加入 API 工作空间。</DialogDescription>
        </DialogHeader>
        {feedback}
        <div className="mt-4">{accountForm}</div>
      </DialogContent>
    </Dialog>
  )

  if (identity && !restricted && !checking) return <AppShell identity={identity}
    activeSection={keysOpen ? 'keys' : catalogOpen || keyAddress ? 'catalog' : usersOpen ? 'users' : 'drafts'}
    logoutDisabled={!csrf || busy || passwordNeedsCheck} onLogout={() => void logout()}>
    <div className="space-y-6">
      {accountDialogOpen ? null : feedback}
      {!csrf && !busy && <Button variant="secondary" onClick={() => void retryToken()}>重试获取验证信息</Button>}
      {usersOpen && <UserManagement key={`users-${renderedGeneration}`} currentUserId={identity.user.id} csrf={csrf} revision={accountsRevision}
        externalBusy={busy} onWriteBlockedChange={setManagementBlocked}
        recoverSession={failure => recoverSession(failure, renderedGeneration)} refreshToken={() => loadToken(true, true, renderedGeneration)} clearNotice={clearManagementNotice}
        headerAction={createAccountDialog} />}
      {catalogOpen && <ApiCatalog key={`catalog-${renderedGeneration}-${identity.user.id}`} canManageKeys={identity.user.role === 'USER'}
        recoverSession={failure => recoverSession(failure, renderedGeneration)}
        reloadIdentity={async () => { if (generation.current === renderedGeneration) await restoreIdentity() }} />}
      {admin && keyAddress && <Callout title="当前账号不能管理个人 API Key。" role="alert" variant="error">
        <a className="underline" href="#/catalog">返回 API 目录</a>
      </Callout>}
      {keysOpen && busy && <p role="status" className="text-sm text-muted-foreground">正在处理账户操作…</p>}
      {keysOpen && !busy && <ApiKeys key={`keys-${renderedGeneration}-${identity.user.id}-${renderedKeyScope}`} csrf={csrf}
        isCurrentIdentity={() => generation.current === renderedGeneration && keyScope.current === renderedKeyScope}
        recoverSession={failure => recoverSession(failure, renderedGeneration)}
        reloadIdentity={async () => { if (generation.current === renderedGeneration) await restoreIdentity() }}
        refreshToken={() => loadToken(true, true, renderedGeneration)} clearNotice={clearManagementNotice} />}
      {admin && hash.startsWith('#/drafts') && <ApiDraftManagement key={`drafts-${renderedGeneration}`} csrf={csrf} externalBusy={busy}
        recoverSession={failure => recoverSession(failure, renderedGeneration)}
        reloadIdentity={async () => { if (generation.current === renderedGeneration) await restoreIdentity() }}
        refreshToken={() => loadToken(true, true, renderedGeneration)} clearNotice={clearManagementNotice} />}
    </div>
  </AppShell>

  return <AuthLayout>
    <section aria-labelledby="page-title" className="w-full space-y-7">
      <div className="space-y-2">
        <h1 id="page-title" className="text-2xl font-semibold tracking-tight">{restricted ? '设置新密码' : '登录'}</h1>
        {!restricted && <p className="text-sm leading-6 text-muted-foreground">使用团队账号，进入你的 API 工作空间。</p>}
      </div>
      {feedback}
      {checking ? <p role="status" className="text-sm text-muted-foreground">正在读取登录状态…</p> : checkFailed ? (
        <Button variant="secondary" className="w-full" onClick={() => void restoreIdentity()}>重试读取登录状态</Button>
      ) : <>
        {identity && <div className="space-y-3 rounded-lg border bg-muted/40 p-4">
          <dl aria-label="当前身份" className="space-y-2 text-sm">
            <div className="flex justify-between gap-4"><dt>用户名</dt><dd className="break-all font-medium">{identity.user.username}</dd></div>
            <div className="flex justify-between gap-4"><dt>角色</dt><dd>{identity.user.role === 'ADMIN' ? '管理员' : '普通用户'}</dd></div>
          </dl>
          <Button variant="secondary" className="w-full" disabled={!csrf || busy || passwordNeedsCheck} onClick={() => void logout()}>退出登录</Button>
        </div>}
        {!identity && loginForm}
        {restricted && <form aria-labelledby="page-title" className="space-y-5" onSubmit={submitNewPassword}>
          <p className="text-sm leading-6 text-muted-foreground">请设置与临时密码不同的新密码，完成后重新登录。</p>
          <div className="space-y-2">
            <Label htmlFor="new-password">新密码</Label>
            <Input id="new-password" type="password" autoComplete="new-password" required value={newPassword}
              disabled={busy || passwordNeedsCheck} onChange={event => setNewPassword(event.target.value)} hasError={!!fieldErrors.newPassword}
              aria-invalid={!!fieldErrors.newPassword} aria-describedby={fieldErrors.newPassword ? 'new-password-error' : undefined} />
            {fieldErrors.newPassword && <p id="new-password-error" className="text-sm text-destructive">{fieldErrors.newPassword}</p>}
          </div>
          <Button className="w-full" type="submit" disabled={!csrf || busy || passwordNeedsCheck}>设置新密码</Button>
          {passwordNeedsCheck && <Button className="w-full" variant="secondary" disabled={busy}
            onClick={() => void checkPasswordOutcome()}>重试核对改密结果</Button>}
        </form>}
        {!csrf && !busy && <Button variant="secondary" className="w-full" onClick={() => void retryToken()}>重试获取验证信息</Button>}
      </>}
    </section>
  </AuthLayout>
}
