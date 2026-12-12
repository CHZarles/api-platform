import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react'
import { AuthError, changeAccountRole, changeAccountStatus, listAccounts, resetPassword, type Account, type Token } from './auth'
import { PageHeader } from './components/PageHeader'
import {
  Badge,
  Button,
  Callout,
  Card,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Empty,
  EmptyDescription,
  EmptyTitle,
  Input,
  Label,
  Skeleton,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeaderCell,
  TableRoot,
  TableRow,
} from './components/ui'

// 没有 matchMedia 的环境（例如单元测试的 DOM）按宽屏处理。
function narrowViewport() {
  return typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 639px)').matches
}

type Props = {
  currentUserId: string
  csrf: Token | null
  recoverSession: (failure: unknown) => Promise<boolean>
  refreshToken: () => Promise<void>
  clearNotice: () => void
  externalBusy: boolean
  onWriteBlockedChange: (blocked: boolean) => void
  headerAction?: ReactNode
  // 外层开户成功后递增，页面据此自行重读列表。
  revision?: number
}

// 管理账号列表与状态操作，复用外层的登录失效和令牌恢复流程。
export function UserManagement({ currentUserId, csrf, recoverSession, refreshToken, clearNotice, externalBusy, onWriteBlockedChange, headerAction, revision }: Props) {
  const [users, setUsers] = useState<Account[]>([])
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [needsCheck, setNeedsCheck] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [resetTarget, setResetTarget] = useState<Account | null>(null)
  const [temporaryPassword, setTemporaryPassword] = useState('')
  const [passwordError, setPasswordError] = useState('')
  const [roleTarget, setRoleTarget] = useState<{ account: Account; role: Account['role'] } | null>(null)
  const [query, setQuery] = useState('')
  const [narrow, setNarrow] = useState(narrowViewport)
  const generation = useRef(0)
  const roleTrigger = useRef<HTMLButtonElement>(null)
  const resetTrigger = useRef<HTMLButtonElement>(null)
  const searchInput = useRef<HTMLInputElement>(null)

  // 卸载和 StrictMode 重挂载都使旧请求失效，避免旧响应修改新登录身份。
  useEffect(() => {
    generation.current += 1
    return () => { generation.current += 1 }
  }, [])

  // 窄屏换成卡片列表：横向滚动的表格会把操作按钮藏到屏幕外。
  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return
    const media = window.matchMedia('(max-width: 639px)')
    const update = () => setNarrow(media.matches)
    media.addEventListener('change', update)
    return () => media.removeEventListener('change', update)
  }, [])

  // 结果尚未核对时，开户表单也不能继续管理写入。
  useEffect(() => {
    onWriteBlockedChange(busy || needsCheck)
    return () => onWriteBlockedChange(false)
  }, [busy, needsCheck, onWriteBlockedChange])

  // 首次加载、手动刷新和未知结果核对都只读取列表，不重发写请求。
  async function loadUsers() {
    const startedGeneration = generation.current
    setLoading(true)
    setError('')
    try {
      const listed = await listAccounts()
      if (generation.current !== startedGeneration) return
      setUsers(listed.users)
      setNeedsCheck(false)
      setRoleTarget(null)
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      const recovered = await recoverSession(failure)
      if (generation.current !== startedGeneration) return
      if (!recovered) {
        setError(failure instanceof AuthError ? failure.message : '未能读取用户列表，请检查连接后重试。')
      }
    } finally {
      if (generation.current === startedGeneration) setLoading(false)
    }
  }

  useEffect(() => { void loadUsers() }, [])

  // 开户成功后列表自动重读；挂载那一次已由上面的效果处理，这里跳过。
  const seenRevision = useRef(revision)
  useEffect(() => {
    if (seenRevision.current === revision) return
    seenRevision.current = revision
    void loadUsers()
  }, [revision])

  // 成功后更新当前行；结果未知先读列表，CSRF 恢复后等待用户重新提交。
  async function changeStatus(account: Account) {
    if (!csrf || busy || externalBusy || loading || needsCheck) return
    const startedGeneration = generation.current
    setRoleTarget(null)
    setBusy(true)
    clearNotice()
    setError('')
    setNotice('')
    try {
      const updated = await changeAccountStatus(account.id, !account.enabled, csrf)
      if (generation.current !== startedGeneration) return
      setUsers(current => current.map(user => user.id === updated.id ? updated : user))
      setNotice(`已${updated.enabled ? '重新启用' : '禁用'}用户 ${updated.username}。`)
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      if (await recoverSession(failure) || generation.current !== startedGeneration) return
      if (failure instanceof AuthError && failure.problem.code === 'CSRF_TOKEN_INVALID') {
        await refreshToken()
      } else if (!(failure instanceof AuthError) || failure.problem.code === 'ACCOUNT_STATUS_OUTCOME_UNKNOWN') {
        setNeedsCheck(true)
        setNotice('暂时无法确认操作结果，请先核对账号状态。列表只反映读取时的当前状态。')
        await loadUsers()
      } else {
        setError(failure.message)
      }
    } finally {
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  // 切换或关闭目标时清空敏感输入，不能把上一人的密码带到下一人。
  function selectResetTarget(account: Account | null) {
    setRoleTarget(null)
    setResetTarget(account)
    setTemporaryPassword('')
    setPasswordError('')
    setError('')
    setNotice('')
    clearNotice()
  }

  // 重置结果未知只能读列表，列表布尔值不能证明密码已更新。
  async function submitReset(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || !resetTarget || busy || externalBusy || loading || needsCheck) return
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    setNotice('')
    setPasswordError('')
    clearNotice()
    try {
      await resetPassword(resetTarget.id, temporaryPassword, csrf)
      if (generation.current !== startedGeneration) return
      setTemporaryPassword('')
      setNotice(`已重置用户 ${resetTarget.username} 的密码，请通知用户用临时密码登录并设置新密码。`)
      setResetTarget(null)
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      if (await recoverSession(failure) || generation.current !== startedGeneration) return
      if (failure instanceof AuthError && failure.problem.code === 'CSRF_TOKEN_INVALID') {
        await refreshToken()
      } else if (!(failure instanceof AuthError) || failure.problem.code === 'PASSWORD_RESET_OUTCOME_UNKNOWN') {
        setTemporaryPassword('')
        setNeedsCheck(true)
        setNotice('暂时无法确认重置结果。列表不能确认密码是否更新，请用户在独立会话手动登录核对；需要再次重置时请重新输入临时密码并确认。')
        setResetTarget(null)
        await loadUsers()
      } else {
        setError(failure.message)
        setPasswordError(failure.problem.errors?.find(item => item.field === 'temporaryPassword')?.message ?? '')
      }
    } finally {
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  // 选择时固定拟设角色，刷新或结果未知后必须重新选择并确认。
  function selectRoleTarget(account: Account) {
    selectResetTarget(null)
    setRoleTarget({ account, role: account.role === 'ADMIN' ? 'USER' : 'ADMIN' })
  }

  // 只提交一次已确认的意图；确认丢失时仅重新读取列表。
  async function submitRole(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!csrf || !roleTarget || busy || externalBusy || loading || needsCheck) return
    const startedGeneration = generation.current
    setBusy(true)
    setError('')
    setNotice('')
    clearNotice()
    try {
      const updated = await changeAccountRole(roleTarget.account.id, roleTarget.role, csrf)
      if (generation.current !== startedGeneration) return
      setUsers(current => current.map(account => account.id === updated.id ? updated : account))
      setRoleTarget(null)
      setNotice(`已修改用户 ${updated.username} 的角色为${updated.role === 'ADMIN' ? '管理员' : '普通用户'}，请该用户重新登录。`)
    } catch (failure) {
      if (generation.current !== startedGeneration) return
      if (await recoverSession(failure) || generation.current !== startedGeneration) return
      if (failure instanceof AuthError && failure.problem.code === 'CSRF_TOKEN_INVALID') {
        await refreshToken()
      } else if (!(failure instanceof AuthError) || failure.problem.code === 'ROLE_UPDATE_OUTCOME_UNKNOWN') {
        setRoleTarget(null)
        setNeedsCheck(true)
        setNotice('暂时无法确认角色修改结果。列表只反映当前角色，不能确认本次修改是否成功；请核对后重新选择并确认操作。')
        await loadUsers()
      } else {
        setError(failure.message)
      }
    } finally {
      if (generation.current === startedGeneration) setBusy(false)
    }
  }

  const blocked = !csrf || busy || externalBusy || loading || needsCheck
  const adminCount = users.filter(account => account.role === 'ADMIN').length
  const keyword = query.trim().toLowerCase()
  const visible = keyword ? users.filter(account => account.username.toLowerCase().includes(keyword)) : users

  // 行内按钮在受控弹窗外；原按钮已被替换或禁用时，返回仍可用的搜索框。
  function restoreDialogFocus(event: Event, trigger: HTMLButtonElement | null) {
    event.preventDefault()
    const target = trigger?.isConnected && !trigger.disabled ? trigger : searchInput.current
    target?.focus()
  }

  // 行内操作在表格和窄屏卡片里共用，避免两套禁用条件走样。
  function rowActions(account: Account) {
    return <>
      {account.enabled
        ? <Button variant="ghost" size="xs" className="text-destructive hover:bg-destructive/10 hover:text-destructive"
          disabled={blocked || account.id === currentUserId} onClick={() => void changeStatus(account)}>禁用</Button>
        : <Button variant="ghost" size="xs" disabled={blocked || account.id === currentUserId}
          onClick={() => void changeStatus(account)}>重新启用</Button>}
      <Button variant="ghost" size="xs" disabled={blocked || account.id === currentUserId}
        onClick={event => { resetTrigger.current = event.currentTarget; selectResetTarget(account) }}>重置密码</Button>
      <Button variant="ghost" size="xs" disabled={blocked || account.id === currentUserId}
        onClick={event => { roleTrigger.current = event.currentTarget; selectRoleTarget(account) }}>
        {account.role === 'ADMIN' ? '撤销管理员' : '授予管理员'}
      </Button>
    </>
  }

  // 页面进入时轻微上滑淡入，降低页面切换的生硬感。
  return (
    <section aria-labelledby="users-title" className="animate-slide-up-and-fade space-y-5">
      <PageHeader label="用户管理" titleId="users-title"
        description="禁用会使该用户的全部旧会话失效。重新启用后需要重新登录。"
        actions={headerAction} />

      {/* 列表读不到时才需要手动重读，正常浏览没有任何刷新按钮。 */}
      {error && <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl bg-destructive/8 px-4 py-2.5 ring-1 ring-destructive/25">
        <p role="alert" className="text-sm text-destructive">{error}</p>
        <Button type="button" variant="outline" size="sm" disabled={loading || busy} onClick={() => void loadUsers()}>重新读取</Button>
      </div>}
      {notice && <Callout variant="neutral" role="status" title={notice} />}

      <Card className="gap-0 overflow-hidden p-0">
        <div className="flex flex-wrap items-center gap-3 border-b border-border px-4 py-2.5">
          <p className="text-sm font-medium text-foreground">
            全部账号
            <span className="ml-2 text-xs font-normal text-muted-foreground tabular-nums">
              {keyword ? `${visible.length} / ${users.length}` : `${users.length} 个`}
            </span>
          </p>
          <p className="hidden text-xs text-muted-foreground tabular-nums sm:block">{adminCount} 名管理员</p>
          <div className="ml-auto w-full sm:w-56">
            <Input ref={searchInput} type="search" value={query} onChange={event => setQuery(event.target.value)}
              placeholder="搜索用户名" aria-label="搜索用户名" className="[&_input]:h-8 [&_input]:text-[0.8125rem]" />
          </div>
        </div>
        {narrow ? <ul aria-label="账号列表" className="divide-y divide-border/60">
          {loading && users.length === 0 && <li aria-hidden="true" className="space-y-2 px-4 py-3">
            <Skeleton className="h-4 w-40" />
            <Skeleton className="h-8 w-full" />
          </li>}
          {visible.map(account => <li key={account.id} className="space-y-2.5 px-4 py-3">
            <div className="flex items-start justify-between gap-3">
              <div className="min-w-0">
                <p className="text-sm font-medium break-all text-foreground">{account.username}</p>
                {account.id === currentUserId && <p className="text-xs text-muted-foreground">当前账号</p>}
              </div>
              <Badge variant={account.enabled ? 'success' : 'error'} className="shrink-0">
                <span aria-hidden="true" className={`size-1.5 rounded-full ${account.enabled ? 'bg-emerald-500' : 'bg-destructive'}`} />
                {account.enabled ? '已启用' : '已禁用'}
              </Badge>
            </div>
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Badge variant={account.role === 'ADMIN' ? 'default' : 'neutral'}>{account.role === 'ADMIN' ? '管理员' : '普通用户'}</Badge>
              <div className="flex flex-wrap items-center justify-end gap-1">{rowActions(account)}</div>
            </div>
          </li>)}
        </ul> : <TableRoot>
          <Table aria-labelledby="users-title" className="min-w-[44rem]">
            <TableHead className="bg-muted/40">
              <TableRow className="hover:bg-transparent">
                <TableHeaderCell scope="col" className="w-[40%] min-w-36">用户名</TableHeaderCell>
                <TableHeaderCell scope="col" className="w-28">角色</TableHeaderCell>
                <TableHeaderCell scope="col" className="w-24">状态</TableHeaderCell>
                <TableHeaderCell scope="col" className="text-right">操作</TableHeaderCell>
              </TableRow>
            </TableHead>
            <TableBody>
              {loading && users.length === 0 && (
                <TableRow className="hover:bg-transparent">
                  <TableCell colSpan={4} className="py-0">
                    <p role="status" className="sr-only">正在读取用户列表…</p>
                    <div className="flex flex-col gap-2 py-3" aria-hidden="true">
                      <Skeleton className="h-9 w-full" />
                      <Skeleton className="h-9 w-full" />
                      <Skeleton className="h-9 w-2/3" />
                    </div>
                  </TableCell>
                </TableRow>
              )}
              {visible.map(account => (
                <TableRow key={account.id}>
                  <th scope="row" className="px-3 py-2.5 text-left align-middle text-sm font-medium break-all text-foreground">
                    {account.username}
                    {account.id === currentUserId && <span className="block text-xs font-normal text-muted-foreground">当前账号</span>}
                  </th>
                  <TableCell>
                    <Badge variant={account.role === 'ADMIN' ? 'default' : 'neutral'}>{account.role === 'ADMIN' ? '管理员' : '普通用户'}</Badge>
                  </TableCell>
                  <TableCell>
                    <Badge variant={account.enabled ? 'success' : 'error'}>
                      <span aria-hidden="true" className={`size-1.5 rounded-full ${account.enabled ? 'bg-emerald-500' : 'bg-destructive'}`} />
                      {account.enabled ? '已启用' : '已禁用'}
                    </Badge>
                  </TableCell>
                  <TableCell>
                    <div className="flex items-center justify-end gap-1">{rowActions(account)}</div>
                  </TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </TableRoot>}
        {!loading && !error && (visible.length === 0) && (
          <div className="p-4">
            <Empty>
              <EmptyTitle>{keyword ? '没有匹配的账号。' : '暂无用户。'}</EmptyTitle>
              <EmptyDescription>{keyword ? '换个关键词，或清空搜索查看全部账号。' : '创建账号后即可在此管理角色与状态。'}</EmptyDescription>
            </Empty>
          </div>
        )}
      </Card>

      <Dialog open={roleTarget !== null} onOpenChange={open => { if (!open) setRoleTarget(null) }}>
        {roleTarget && (
          <DialogContent aria-labelledby="role-title" onCloseAutoFocus={event => restoreDialogFocus(event, roleTrigger.current)}>
            <DialogHeader>
              <DialogTitle id="role-title">修改 {roleTarget.account.username} 的角色</DialogTitle>
              <DialogDescription>角色变化后该用户的全部旧会话失效，需重新登录。</DialogDescription>
            </DialogHeader>
            <form aria-labelledby="role-title" onSubmit={submitRole} className="space-y-4">
              <p className="rounded-lg bg-muted/60 px-3 py-3 text-center text-sm font-medium text-foreground">
                {roleTarget.account.role === 'ADMIN' ? '管理员' : '普通用户'} → {roleTarget.role === 'ADMIN' ? '管理员' : '普通用户'}
              </p>
              <DialogFooter>
                <Button type="submit" disabled={blocked}>确认修改角色</Button>
                <Button type="button" variant="outline" disabled={busy || externalBusy} onClick={() => setRoleTarget(null)}>取消</Button>
              </DialogFooter>
            </form>
          </DialogContent>
        )}
      </Dialog>

      <Dialog open={resetTarget !== null} onOpenChange={open => { if (!open) selectResetTarget(null) }}>
        {resetTarget && (
          <DialogContent aria-labelledby="reset-title" onCloseAutoFocus={event => restoreDialogFocus(event, resetTrigger.current)}>
            <DialogHeader>
              <DialogTitle id="reset-title">重置 {resetTarget.username} 的密码</DialogTitle>
              <DialogDescription>确认后该用户的旧密码和全部会话失效。</DialogDescription>
            </DialogHeader>
            <form aria-labelledby="reset-title" onSubmit={submitReset} className="space-y-4">
              <div className="space-y-1.5">
                <Label htmlFor="temporary-password">临时密码</Label>
                <Input id="temporary-password" type="password" autoComplete="new-password" value={temporaryPassword} required
                  disabled={busy || externalBusy || loading || needsCheck} onChange={event => setTemporaryPassword(event.target.value)}
                  hasError={!!passwordError}
                  aria-invalid={!!passwordError} aria-describedby={passwordError ? 'temporary-password-error' : undefined} />
                {passwordError && <p id="temporary-password-error" className="text-xs text-destructive">{passwordError}</p>}
              </div>
              <DialogFooter>
                <Button type="submit" disabled={blocked}>确认重置密码</Button>
                <Button type="button" variant="outline" disabled={busy || needsCheck} onClick={() => selectResetTarget(null)}>取消</Button>
              </DialogFooter>
            </form>
          </DialogContent>
        )}
      </Dialog>
    </section>
  )
}
