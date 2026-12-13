import { useEffect, useRef, useState } from 'react'
import { PageHeader } from '../../components/PageHeader'
import { Badge, Button, Callout, Card } from '../../components/ui'
import { getManagedApi, isAdminApiRejection, isManagedApiId, type ManagedApi } from './api'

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

type Props = {
  address: string
  isCurrentIdentity: () => boolean
  recoverSession: (failure: unknown) => Promise<boolean>
  reloadIdentity: () => Promise<void>
}

function CurrentStatus({ value }: { value: ManagedApi }) {
  const online = value.status === 'PUBLISHED'
  const fields = [
    ['API 编号', value.apiId],
    ['当前发布来源编号', value.sourceDraftId],
    ['来源修订', String(value.sourceRevision)],
  ]
  return <div className="space-y-5">
    <div className="grid min-w-0 gap-4 sm:grid-cols-2">
      <Card className="min-w-0 space-y-2">
        <h3 className="text-sm font-medium text-muted-foreground">当前服务状态</h3>
        <p className="text-xl font-semibold text-foreground">{online ? '提供中' : '已下架'}</p>
        <Badge variant="neutral">{value.status}</Badge>
        <p className="text-xs leading-5 text-muted-foreground">
          {online ? '服务端当前显示为已发布，不代表上游健康或调用成功。' : '不再接受新的调用，原调用路径保留用于核对。'}
        </p>
      </Card>
      <Card className="min-w-0 space-y-2">
        <h3 className="text-sm font-medium text-muted-foreground">当前发布版本</h3>
        <p className="text-xl font-semibold tabular-nums text-foreground">V{value.versionNumber}</p>
        <p className="text-xs leading-5 text-muted-foreground">管理接口返回的当前版本，不是首次发布回执的推断。</p>
      </Card>
    </div>
    <Card className="min-w-0 space-y-3">
      <h3 className="text-sm font-semibold">平台调用路径</h3>
      <code className="block min-w-0 break-all rounded-lg border border-border bg-muted/40 p-3 font-mono text-xs leading-relaxed">{value.invocationPath}</code>
      <p className="text-xs text-muted-foreground">此页面只读取管理状态，不发起 API 调用。</p>
      {online && <Button asChild variant="secondary" size="sm"><a href={'#/catalog/' + value.apiId}>查看调用文档</a></Button>}
    </Card>
    <Card className="min-w-0 space-y-3">
      <h3 className="text-sm font-semibold">发布来源</h3>
      <dl className="divide-y divide-border/60">{fields.map(([label, field]) => <div key={label} className="grid gap-1 py-2.5 sm:grid-cols-[9rem_minmax(0,1fr)]">
        <dt className="text-xs text-muted-foreground">{label}</dt>
        <dd className="min-w-0 break-all font-mono text-xs leading-5 text-foreground">{field}</dd>
      </div>)}</dl>
      {value.versionNumber === 1
        ? <Button asChild variant="secondary" size="sm"><a href={'#/drafts/' + value.sourceDraftId + '/publication'}>查看首次发布回执</a></Button>
        : <p className="text-xs leading-5 text-muted-foreground">首次发布回执仍属于历史 V1，不代表当前版本的配置。</p>}
    </Card>
  </div>
}

// App keys this view by exact address and live session scope. Also guard the
// current hash synchronously, including the interval before a hashchange event.
export function ApiManagement({ address, isCurrentIdentity, recoverSession, reloadIdentity }: Props) {
  const apiId = apiIdFromAddress(address)
  const [view, setView] = useState<View>(() => ({ kind: apiId ? 'loading' : 'invalid' }))
  const sequence = useRef(0)
  const active = useRef<AbortController | null>(null)

  function current(started: number) {
    return sequence.current === started && window.location.hash === address && isCurrentIdentity()
  }

  async function read() {
    if (!apiId || window.location.hash !== address || !isCurrentIdentity()) return
    const started = ++sequence.current
    active.current?.abort()
    const controller = new AbortController()
    active.current = controller
    setView({ kind: 'loading' })
    try {
      const value = await getManagedApi(apiId, controller.signal)
      if (current(started)) setView({ kind: 'ready', value })
    } catch (failure) {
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
  }

  useEffect(() => {
    void read()
    return () => { sequence.current += 1; active.current?.abort() }
  }, [])

  return <section aria-label="API 管理详情" className="mx-auto min-w-0 max-w-4xl space-y-5 animate-slide-up-and-fade">
    <PageHeader label="API 管理详情" description="查看服务端确认的当前状态、版本与发布来源。"
      actions={<>
        {apiId && view.kind !== 'denied' && view.kind !== 'recovering' && <Button type="button" variant="secondary" size="sm" onClick={() => void read()}>重新读取状态</Button>}
        <Button asChild variant="ghost" size="sm"><a href="#/drafts">返回草稿列表</a></Button>
      </>} />
    {view.kind === 'loading' && <p role="status" className="text-sm text-muted-foreground">正在读取 API 当前状态…</p>}
    {view.kind === 'invalid' && <Callout role="alert" variant="error" title="API 管理地址有误，请返回草稿列表。" />}
    {view.kind === 'notFound' && <Callout role="status" variant="neutral" title="本次未查到此 API。">可重新读取原编号；不能将来源草稿编号当作 API 编号。</Callout>}
    {view.kind === 'failed' && <Callout role="alert" variant="error" title="暂时无法读取 API 当前状态，请重试。" />}
    {view.kind === 'recovering' && <p role="status" className="text-sm text-muted-foreground">正在恢复登录状态…</p>}
    {view.kind === 'denied' && <Callout role="alert" variant="error" title="当前账号不能管理 API。">
      <Button type="button" variant="secondary" size="sm" className="mt-2" onClick={() => { if (current(sequence.current)) void reloadIdentity() }}>重新读取登录状态</Button>
    </Callout>}
    {view.kind === 'ready' && <CurrentStatus value={view.value} />}
  </section>
}
