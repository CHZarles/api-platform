import { useEffect, useRef, useState } from 'react'
import type { Token } from '../../auth'
import { PageHeader } from '../../components/PageHeader'
import { Badge, Button, Callout, Card, Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '../../components/ui'
import { AdminApiArchiveError, AdminApiCsrfError, AdminApiWriteError, archiveManagedApi, getManagedApi, hasValidCsrfToken, isAdminApiRejection, isManagedApiId, unpublishManagedApi, type ManagedApi } from './api'
import { WorkingDraftPanel, type PendingCreate } from './WorkingDraftPanel'

export function isApiManagementAddress(address: string) {
  return /^#\/apis(?:[/?#]|$)/.test(address)
}

function apiIdFromAddress(address: string) {
  const id = address.slice('#/apis/'.length)
  return address === '#/apis/' + id && isManagedApiId(id) ? id : null
}

type View =
  | { kind: 'loading' | 'failed' | 'invalid' | 'notFound' | 'denied' | 'recovering' }
  | { kind: 'ready'; value: ManagedApi }

type Action = { kind: 'idle' | 'submitting' | 'checking' | 'failed' | 'unknown-published' | 'unknown-unpublished' | 'unknown-archived' | 'unknown-unreadable' | 'csrf-required' }
type ArchiveAction = 'idle' | 'submitting' | 'checking' | 'failed' | 'csrf-required' | 'rejected-not-unpublished' | 'rejected-unreadable' | 'unknown-published' | 'unknown-unpublished' | 'unknown-archived' | 'unknown-unreadable'

type Props = {
  address: string
  csrf: Token | null
  isCurrentIdentity: () => boolean
  recoverSession: (failure: unknown) => Promise<boolean>
  reloadIdentity: () => Promise<void>
  refreshToken: () => Promise<void>
  clearNotice: () => void
}

function CurrentStatus({ value }: { value: ManagedApi }) {
  const online = value.status === 'PUBLISHED'
  const statusLabel = online ? '提供中' : value.status === 'UNPUBLISHED' ? '已下架' : '已归档'
  const fields = [
    ['API 编号', value.apiId],
    ['当前发布来源编号', value.sourceDraftId],
    ['来源修订', String(value.sourceRevision)],
  ]
  return <div className="space-y-5">
    <div className="grid min-w-0 gap-4 sm:grid-cols-2">
      <Card className="min-w-0 space-y-2">
        <h3 className="text-sm font-medium text-muted-foreground">当前服务状态</h3>
        <p className="text-xl font-semibold text-foreground">{statusLabel}</p>
        <Badge variant="neutral">{value.status}</Badge>
        <p className="text-xs leading-5 text-muted-foreground">
          {online ? '服务端当前显示为已发布，不代表上游健康或调用成功。' : value.status === 'UNPUBLISHED' ? '不再接受新的调用，原调用路径保留用于核对。' : 'API 已归档，目录与新调用均不可用；历史发布结果仍可查阅。'}
        </p>
      </Card>
      <Card className="min-w-0 space-y-2">
        <h3 className="text-sm font-medium text-muted-foreground">当前发布版本</h3>
        <p className="text-xl font-semibold tabular-nums text-foreground">V{value.versionNumber}</p>
        <p className="text-xs leading-5 text-muted-foreground">管理接口返回的当前版本，不是根据首次发布结果推断。</p>
      </Card>
    </div>
    <Card className="min-w-0 space-y-3">
      <h3 className="text-sm font-semibold">平台调用路径</h3>
      <code className="block min-w-0 break-all rounded-lg border border-border bg-muted/40 p-3 font-mono text-xs leading-relaxed">{value.invocationPath}</code>
      <p className="text-xs text-muted-foreground">此页面不发起 API 调用。</p>
      {online && <Button asChild variant="secondary" size="sm"><a href={'#/catalog/' + value.apiId}>查看调用文档</a></Button>}
    </Card>
    <Card className="min-w-0 space-y-3">
      <h3 className="text-sm font-semibold">发布来源</h3>
      <dl className="divide-y divide-border/60">{fields.map(([label, field]) => <div key={label} className="grid gap-1 py-2.5 sm:grid-cols-[9rem_minmax(0,1fr)]">
        <dt className="text-xs text-muted-foreground">{label}</dt>
        <dd className="min-w-0 break-all font-mono text-xs leading-5 text-foreground">{field}</dd>
      </div>)}</dl>
      {value.versionNumber === 1
        ? <Button asChild variant="secondary" size="sm"><a href={'#/drafts/' + value.sourceDraftId + '/publication'}>查看首次发布结果</a></Button>
        : <p className="text-xs leading-5 text-muted-foreground">首次发布结果对应历史 V1，不代表当前版本的配置。</p>}
    </Card>
  </div>
}

export function ApiManagement({ address, csrf, isCurrentIdentity, recoverSession, reloadIdentity, refreshToken, clearNotice }: Props) {
  const apiId = apiIdFromAddress(address)
  const [view, setView] = useState<View>(() => ({ kind: apiId ? 'loading' : 'invalid' }))
  // The management route outlives the conditionally mounted working-draft panel.
  const [pendingCreate, setPendingCreate] = useState<PendingCreate | null>(null)
  const [action, setAction] = useState<Action>({ kind: 'idle' })
  const [confirmOpen, setConfirmOpen] = useState(false)
  const [archiveConfirmOpen, setArchiveConfirmOpen] = useState(false)
  const [archiveAction, setArchiveAction] = useState<ArchiveAction>('idle')
  const sequence = useRef(0)
  const active = useRef<AbortController | null>(null)

  function current(started: number) {
    return sequence.current === started && window.location.hash === address && isCurrentIdentity()
  }

  async function handleReadFailure(failure: unknown, started: number) {
    if (!current(started)) return
    if (isAdminApiRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
      setView({ kind: 'recovering' })
      await recoverSession(failure)
    } else if (isAdminApiRejection(failure, 403, 'PASSWORD_CHANGE_REQUIRED')) {
      setView({ kind: 'recovering' })
      await reloadIdentity()
    } else if (isAdminApiRejection(failure, 403, 'ADMIN_REQUIRED')) {
      setView({ kind: 'denied' })
    } else if (isAdminApiRejection(failure, 404, 'ADMIN_API_NOT_FOUND')) {
      setView({ kind: 'notFound' })
    } else if (isAdminApiRejection(failure, 400, 'INVALID_REQUEST')) {
      setView({ kind: 'invalid' })
    } else setView({ kind: 'failed' })
  }

  async function read(reconcile = false) {
    if (!apiId || window.location.hash !== address || !isCurrentIdentity()) return
    const started = ++sequence.current
    active.current?.abort()
    const controller = new AbortController()
    active.current = controller
    if (!reconcile) setAction({ kind: 'idle' })
    setView({ kind: 'loading' })
    try {
      const value = await getManagedApi(apiId, controller.signal)
      if (!current(started)) return
      setView({ kind: 'ready', value })
      if (reconcile) setAction({ kind: value.status === 'UNPUBLISHED' ? 'unknown-unpublished' : value.status === 'ARCHIVED' ? 'unknown-archived' : 'unknown-published' })
    } catch (failure) {
      if (!current(started)) return
      await handleReadFailure(failure, started)
      if (reconcile && current(started)) setAction({ kind: 'unknown-unreadable' })
    }
  }

  async function reconcileUnknown(started: number) {
    if (!current(started) || !apiId) return
    setAction({ kind: 'checking' })
    try {
      const value = await getManagedApi(apiId)
      if (!current(started)) return
      setView({ kind: 'ready', value })
      setAction({ kind: value.status === 'UNPUBLISHED' ? 'unknown-unpublished' : value.status === 'ARCHIVED' ? 'unknown-archived' : 'unknown-published' })
    } catch (failure) {
      if (!current(started)) return
      await handleReadFailure(failure, started)
      if (current(started)) setAction({ kind: 'unknown-unreadable' })
    }
  }

  async function reconcileArchive(started: number, rejected = false) {
    if (!current(started) || !apiId) return
    setArchiveAction('checking')
    setView({ kind: 'loading' })
    try {
      const value = await getManagedApi(apiId)
      if (!current(started)) return
      setView({ kind: 'ready', value })
      if (rejected) setArchiveAction('rejected-not-unpublished')
      else setArchiveAction(value.status === 'ARCHIVED' ? 'unknown-archived'
        : value.status === 'UNPUBLISHED' ? 'unknown-unpublished' : 'unknown-published')
    } catch (failure) {
      if (!current(started)) return
      await handleReadFailure(failure, started)
      if (current(started)) setArchiveAction(rejected ? 'rejected-unreadable' : 'unknown-unreadable')
    }
  }

  async function unpublish() {
    if (!apiId || !hasValidCsrfToken(csrf) || action.kind === 'submitting' || action.kind === 'checking'
      || view.kind !== 'ready' || view.value.status !== 'PUBLISHED' || !current(sequence.current)) return
    const started = sequence.current
    setAction({ kind: 'submitting' })
    clearNotice()
    try {
      const value = await unpublishManagedApi(apiId, csrf)
      if (!current(started)) return
      setView({ kind: 'ready', value })
      setAction({ kind: 'idle' })
      setArchiveAction('idle')
      setConfirmOpen(false)
    } catch (failure) {
      if (!current(started)) return
      setConfirmOpen(false)
      if (failure instanceof AdminApiCsrfError) {
        setAction({ kind: 'csrf-required' })
      } else if (isAdminApiRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
        setView({ kind: 'recovering' })
        await recoverSession(failure)
      } else if (isAdminApiRejection(failure, 403, 'PASSWORD_CHANGE_REQUIRED')) {
        setView({ kind: 'recovering' })
        await reloadIdentity()
      } else if (isAdminApiRejection(failure, 403, 'ADMIN_REQUIRED')) {
        setView({ kind: 'denied' })
      } else if (isAdminApiRejection(failure, 404, 'ADMIN_API_NOT_FOUND')) {
        setView({ kind: 'notFound' })
      } else if (isAdminApiRejection(failure, 400, 'INVALID_REQUEST')) {
        setView({ kind: 'invalid' })
      } else if (isAdminApiRejection(failure, 403, 'CSRF_TOKEN_INVALID')) {
        setAction({ kind: 'csrf-required' })
        await refreshToken()
      } else if (isAdminApiRejection(failure, 409, 'API_ARCHIVED')) {
        await reconcileUnknown(started)
      } else if (isAdminApiRejection(failure, 503, 'API_UNPUBLISH_FAILED')) {
        setAction({ kind: 'failed' })
      } else {
        await reconcileUnknown(started)
      }
    }
  }

  async function archive() {
    if (!apiId || !hasValidCsrfToken(csrf) || archiveAction === 'submitting' || archiveAction === 'checking'
      || view.kind !== 'ready' || view.value.status !== 'UNPUBLISHED' || !current(sequence.current)) return
    const started = sequence.current
    setArchiveAction('submitting')
    clearNotice()
    try {
      const value = await archiveManagedApi(apiId, csrf)
      if (!current(started)) return
      setView({ kind: 'ready', value })
      setAction({ kind: 'idle' })
      setArchiveAction('idle')
      setArchiveConfirmOpen(false)
    } catch (failure) {
      if (!current(started)) return
      setArchiveConfirmOpen(false)
      if (failure instanceof AdminApiCsrfError) {
        setArchiveAction('csrf-required')
      } else if (isAdminApiRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
        setView({ kind: 'recovering' })
        await recoverSession(failure)
      } else if (isAdminApiRejection(failure, 403, 'PASSWORD_CHANGE_REQUIRED')) {
        setView({ kind: 'recovering' })
        await reloadIdentity()
      } else if (isAdminApiRejection(failure, 403, 'ADMIN_REQUIRED')) {
        setView({ kind: 'denied' })
      } else if (isAdminApiRejection(failure, 404, 'ADMIN_API_NOT_FOUND')) {
        setView({ kind: 'notFound' })
      } else if (isAdminApiRejection(failure, 400, 'INVALID_REQUEST')) {
        setView({ kind: 'invalid' })
      } else if (isAdminApiRejection(failure, 403, 'CSRF_TOKEN_INVALID')) {
        setArchiveAction('csrf-required')
        await refreshToken()
      } else if (isAdminApiRejection(failure, 409, 'API_NOT_UNPUBLISHED')) {
        await reconcileArchive(started, true)
      } else if (isAdminApiRejection(failure, 503, 'API_ARCHIVE_FAILED')) {
        setArchiveAction('failed')
      } else if (isAdminApiRejection(failure, 503, 'API_ARCHIVE_OUTCOME_UNKNOWN')
        || failure instanceof AdminApiArchiveError) {
        await reconcileArchive(started)
      } else {
        await reconcileArchive(started)
      }
    }
  }

  useEffect(() => {
    void read()
    return () => { sequence.current += 1; active.current?.abort() }
  }, [])

  const writing = action.kind === 'submitting' || action.kind === 'checking'
    || archiveAction === 'submitting' || archiveAction === 'checking'
  const showUnpublish = view.kind === 'ready' && view.value.status === 'PUBLISHED'
  const showArchive = view.kind === 'ready' && view.value.status === 'UNPUBLISHED'
  const csrfReady = hasValidCsrfToken(csrf)

  return <section aria-label="API 管理详情" className="mx-auto min-w-0 max-w-4xl space-y-5 animate-slide-up-and-fade">
    <PageHeader label="API 管理详情" description="查看服务端确认的当前状态、版本与发布来源。"
      actions={<>
        {apiId && view.kind !== 'denied' && view.kind !== 'recovering' && <Button type="button" variant="secondary" size="sm" disabled={writing} onClick={() => {
          if (archiveAction.startsWith('unknown')) void reconcileArchive(sequence.current)
          else { setArchiveAction('idle'); void read(action.kind.startsWith('unknown')) }
        }}>重新读取状态</Button>}
        <Button asChild variant="ghost" size="sm"><a href="#/drafts">返回草稿列表</a></Button>
      </>} />
    {view.kind === 'loading' && <p role="status" className="text-sm text-muted-foreground">{archiveAction === 'checking' ? '正在核对归档结果…' : '正在读取 API 当前状态…'}</p>}
    {view.kind === 'invalid' && <Callout role="alert" variant="error" title="API 管理地址有误，请返回草稿列表。" />}
    {view.kind === 'notFound' && <Callout role="status" variant="neutral" title="本次未查到此 API。">可重新读取原编号；不能将来源草稿编号当作 API 编号。</Callout>}
    {view.kind === 'failed' && <Callout role="alert" variant="error" title="暂时无法读取 API 当前状态，请重试。" />}
    {view.kind === 'recovering' && <p role="status" className="text-sm text-muted-foreground">正在恢复登录状态…</p>}
    {view.kind === 'denied' && <Callout role="alert" variant="error" title="当前账号不能管理 API。">
      <Button type="button" variant="secondary" size="sm" className="mt-2" onClick={() => { if (current(sequence.current)) void reloadIdentity() }}>重新读取登录状态</Button>
    </Callout>}
    {view.kind === 'ready' && <>
      <CurrentStatus value={view.value} />
      <WorkingDraftPanel address={address} apiId={view.value.apiId} apiStatus={view.value.status}
        versionNumber={view.value.versionNumber} sourceDraftId={view.value.sourceDraftId} csrf={csrf}
        isCurrentIdentity={isCurrentIdentity} recoverSession={recoverSession} reloadIdentity={reloadIdentity}
        refreshToken={refreshToken} refreshManagement={() => read()} clearNotice={clearNotice}
        pendingCreate={pendingCreate} setPendingCreate={setPendingCreate} />
      {action.kind === 'failed' && <Callout variant="error" role="alert" title="本次下架未完成。">服务端已确认本次操作回滚。请重新读取当前状态；如仍需下架，必须重新确认。</Callout>}
      {action.kind === 'csrf-required' && <Callout variant="warning" role="status" title="验证信息已过期。">本次没有自动重提。请重新确认下架操作。</Callout>}
      {archiveAction === 'failed' && <Callout variant="error" role="alert" title="本次归档未完成。">服务端已确认本次归档回滚。请重新读取当前状态；如仍需归档，必须重新确认。</Callout>}
      {archiveAction === 'csrf-required' && <Callout variant="warning" role="status" title="验证信息已过期。">本次没有自动重提。请重新确认归档操作。</Callout>}
      {archiveAction === 'checking' && <Callout variant="neutral" role="status" title="正在核对归档结果。">只读取当前管理状态，不会再次提交归档请求。</Callout>}
      {archiveAction === 'rejected-not-unpublished' && <Callout variant="warning" role="status" title="服务端拒绝了归档请求。">请求处理时 API 尚未处于已下架状态。当前状态已重新读取；请根据最新状态重新操作。</Callout>}
      {archiveAction === 'unknown-archived' && <Callout variant="warning" role="status" title="当前状态已核对为已归档。">无法确认是否由本次操作完成；没有重复提交。</Callout>}
      {archiveAction === 'unknown-unpublished' && <Callout variant="warning" role="status" title="当前状态仍为已下架。">归档结果未知，没有重复提交。如仍需归档，请重新确认后手动提交。</Callout>}
      {archiveAction === 'unknown-published' && <Callout variant="warning" role="status" title="当前状态仍为提供中。">归档结果未知；请先完成下架，再重新读取状态。</Callout>}

      {action.kind === 'checking' && <Callout variant="neutral" role="status" title="正在核对下架结果。">只读取当前管理状态，不会再次提交下架请求。</Callout>}
      {action.kind === 'unknown-archived' && <Callout variant="warning" role="status" title="当前状态已核对为已归档。">下架请求没有恢复或改变归档状态；未重复提交。</Callout>}
      {action.kind === 'unknown-unpublished' && <Callout variant="warning" role="status" title="当前状态已核对为已下架。">无法确认是否由本次操作完成；没有重复提交。</Callout>}
      {action.kind === 'unknown-published' && <Callout variant="warning" role="status" title="当前状态仍为提供中。">本次下架结果未知，没有重复提交。如仍需下架，请重新确认后手动提交。</Callout>}
      {!csrfReady && <Callout variant="warning" role="status" title="当前验证信息不可用。">
        <p>获取有效验证信息后才能执行下架或归档；不会发送写入请求。</p>
        <Button type="button" variant="secondary" size="sm" className="mt-2" disabled={writing} onClick={() => void refreshToken()}>重新获取验证信息</Button>
      </Callout>}
      {showUnpublish && <div className="flex justify-end border-t border-border/60 pt-4">
        <Button type="button" variant="destructive" disabled={!csrfReady || writing} onClick={() => setConfirmOpen(true)}>下架 API</Button>
      </div>}
      {showArchive && <div className="flex justify-end border-t border-border/60 pt-4">
        <Button type="button" variant="destructive" disabled={!csrfReady || writing} onClick={() => setArchiveConfirmOpen(true)}>归档 API</Button>
      </div>}
    </>}
    {action.kind === 'unknown-unreadable' && <Callout variant="error" role="alert" title="暂时无法确认下架结果。">已保留 API 编号且没有重复提交。请重新读取状态，确认前不要再次提交。</Callout>}
    {archiveAction === 'unknown-unreadable' && <Callout variant="error" role="alert" title="暂时无法确认归档结果。">已保留 API 编号且没有重复提交。请重新读取状态，确认前不要再次提交。</Callout>}
    {archiveAction === 'rejected-unreadable' && <Callout variant="error" role="alert" title="归档请求已被服务端拒绝，但当前状态读取失败。">请重新读取管理状态后再决定下一步操作。</Callout>}
    <Dialog open={confirmOpen} onOpenChange={open => { if (!writing) setConfirmOpen(open) }}>
      <DialogContent aria-labelledby="unpublish-title">
        <DialogHeader>
          <DialogTitle id="unpublish-title">确认下架 API</DialogTitle>
          <DialogDescription>下架后，普通用户目录将不再显示此 API，新调用会被拒绝；已经受理的调用仍按原规则完成。</DialogDescription>
        </DialogHeader>
        <div className="rounded-lg border border-border bg-muted/40 p-3">
          <p className="text-xs text-muted-foreground">API 编号</p>
          <code className="mt-1 block break-all font-mono text-xs">{apiId}</code>
        </div>
        {!csrfReady && <Callout variant="warning" role="status" title="当前验证信息不可用。">请先重新获取验证信息，再回来确认下架。</Callout>}
        <DialogFooter>
          <Button type="button" variant="outline" disabled={writing} onClick={() => setConfirmOpen(false)}>取消</Button>
          <Button type="button" variant="destructive" disabled={!csrfReady || writing} onClick={() => void unpublish()}>
            {writing ? '正在提交…' : '确认下架 API'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <Dialog open={archiveConfirmOpen} onOpenChange={open => { if (!writing) setArchiveConfirmOpen(open) }}>
      <DialogContent aria-labelledby="archive-title">
        <DialogHeader>
          <DialogTitle id="archive-title">确认归档 API</DialogTitle>
          <DialogDescription>归档仅适用于已下架 API。归档后不会恢复服务，也不能在当前版本恢复或删除；API 编号、调用地址、历史版本和发布结果将保留供管理员查阅。</DialogDescription>
        </DialogHeader>
        <div className="rounded-lg border border-border bg-muted/40 p-3">
          <p className="text-xs text-muted-foreground">API 编号</p>
          <code className="mt-1 block break-all font-mono text-xs">{apiId}</code>
        </div>
        {!csrfReady && <Callout variant="warning" role="status" title="当前验证信息不可用。">请先重新获取验证信息，再回来确认归档。</Callout>}
        <DialogFooter>
          <Button type="button" variant="outline" disabled={writing} onClick={() => setArchiveConfirmOpen(false)}>取消</Button>
          <Button type="button" variant="destructive" disabled={!csrfReady || writing} onClick={() => void archive()}>
            {writing ? '正在提交…' : '确认归档 API'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  </section>
}
