import { useLayoutEffect, useRef, useState } from 'react'
import { RiKey2Line, RiArrowRightSLine, RiAddLine } from '@remixicon/react'
import type { Token } from '../../auth'
import { PageHeader } from '../../components/PageHeader'
import { Badge, Button, Callout, Card, Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '../../components/ui'
import { createKey, getKey, isKeyId, isKeyRejection, KeyBoundaryError, KeyRejection, listKeys, revokeKey, type KeyMetadata, type KeyPage } from './api'

type Route = { kind: 'list'; after?: string } | { kind: 'detail'; id: string } | { kind: 'invalid' }
type Result = { kind: 'loading' | 'pending' | 'failed' | 'missing' | 'denied' | 'revoked' }
  | { kind: 'list'; page: KeyPage } | { kind: 'detail'; key: KeyMetadata }
type View = { route: Route; result: Result }
type Confirmation = { kind: 'create' } | { kind: 'revoke'; id: string }
type Operation = { generation: number; address: string; signal: AbortSignal }
type Props = {
  csrf: Token | null
  isCurrentIdentity: () => boolean
  recoverSession: (failure: unknown) => Promise<boolean>
  reloadIdentity: () => Promise<void>
  refreshToken: () => Promise<void>
  clearNotice: () => void
}

export function isKeyAddress(hash: string) {
  return hash === '#/keys' || hash.startsWith('#/keys/') || hash.startsWith('#/keys?')
}
function route(): Route {
  const hash = window.location.hash
  if (hash === '#/keys') return { kind: 'list' }
  const cursor = /^#\/keys\?after=([^?&#/]+)$/.exec(hash)
  if (cursor && isKeyId(cursor[1])) return { kind: 'list', after: cursor[1] }
  const detail = /^#\/keys\/([^?&#/]+)$/.exec(hash)
  if (detail && isKeyId(detail[1])) return { kind: 'detail', id: detail[1] }
  return { kind: 'invalid' }
}

function MetadataStatus({ value }: { value: KeyMetadata }) {
  return <Badge variant={value.revokedAt === null ? 'success' : 'neutral'}>{value.revokedAt === null ? '有效' : '已撤销'}</Badge>
}
function Metadata({ value }: { value: KeyMetadata }) {
  return <Card className="space-y-4">
    <div className="flex items-center justify-between gap-2"><h3 className="font-semibold">密钥信息</h3><MetadataStatus value={value}/></div>
    <dl className="divide-y divide-border/70 text-sm">
      {[['Key 编号', value.id], ['创建时间 (UTC)', value.createdAt], ['撤销时间 (UTC)', value.revokedAt ?? '尚未撤销']].map(([label, text]) =>
        <div key={label} className="grid min-w-0 gap-1 py-3 sm:grid-cols-[8rem_minmax(0,1fr)]">
          <dt className="text-xs text-muted-foreground">{label}</dt><dd className="min-w-0 break-all font-mono text-xs leading-5">{text}</dd>
        </div>)}
    </dl>
  </Card>
}
function KeyList({ page, after }: { page: KeyPage; after?: string }) {
  return <div className="space-y-3">
    <div className="flex flex-wrap items-center justify-between gap-2 text-sm"><h3 className="font-medium">我的密钥</h3><span className="text-xs text-muted-foreground">当前页 {page.items.length} 项</span></div>
    {page.items.length === 0 ? <Card className="space-y-2 px-5 py-10 text-center">
      <RiKey2Line aria-hidden="true" className="mx-auto size-7 text-muted-foreground"/>
      <p className="text-sm font-medium">{after ? '本页没有 Key' : '暂无 API Key'}</p>
      <p className="text-xs text-muted-foreground">{after ? '返回第一页查看当前清单。' : '创建个人密钥后，在你的应用中安全调用已发布的 API。'}</p>
    </Card> : <Card className="divide-y divide-border/70 overflow-hidden p-0">
      {page.items.map(value => <a key={value.id} href={'#/keys/'+value.id} aria-label={'查看 Key '+value.id}
        className="flex min-w-0 flex-wrap items-center gap-3 px-4 py-3.5 hover:bg-muted/50 focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring">
        <span className="grid size-9 shrink-0 place-items-center rounded-lg bg-muted text-muted-foreground"><RiKey2Line aria-hidden="true" className="size-5"/></span>
        <span className="min-w-0 flex-[1_1_10rem]"><span className="block break-all font-mono text-xs font-medium">{value.id}</span>
          <span className="mt-1 block break-all text-xs text-muted-foreground">创建于 {value.createdAt}</span></span>
        <MetadataStatus value={value}/><RiArrowRightSLine aria-hidden="true" className="size-4 shrink-0 text-muted-foreground"/>
      </a>)}
    </Card>}
    <div className="flex flex-wrap justify-end gap-2">
      {after && <Button asChild variant="secondary" size="sm"><a href="#/keys">回到第一页</a></Button>}
      {page.nextAfter && <Button asChild variant="secondary" size="sm"><a href={'#/keys?after='+page.nextAfter}>下一页</a></Button>}
    </div>
  </div>
}

// Secret is kept only in the current result's ref and dedicated DOM text node,
// not React state, history, storage, a shared cache or any diagnostic.
export function ApiKeys(props: Props) {
  const latest = useRef(props)
  latest.current = props
  const [view, setView] = useState<View>(() => ({ route: route(), result: { kind: 'loading' } }))
  const [notice, setNotice] = useState('')
  const [confirmation, setConfirmation] = useState<Confirmation | null>(null)
  const [showSecret, setShowSecret] = useState(false)
  const [copyState, setCopyState] = useState<'idle' | 'pending' | 'success' | 'failed'>('idle')
  const secret = useRef<string | null>(null)
  const secretNode = useRef<HTMLElement | null>(null)
  const generation = useRef(0)
  const controller = useRef<AbortController | null>(null)
  const hidden = useRef(false)
  const writing = useRef(false)
  const copying = useRef(false)
  const ownNavigation = useRef<Event | null>(null)
  const focusOrigin = useRef<HTMLButtonElement | null>(null)
  const section = useRef<HTMLElement | null>(null)

  function eraseSecret() {
    secret.current = null
    if (secretNode.current) secretNode.current.textContent = ''
    copying.current = false
  }
  function clearSecret() {
    eraseSecret(); setShowSecret(false); setCopyState('idle')
  }
  function invalidate() {
    generation.current += 1
    controller.current?.abort()
    controller.current = null
    writing.current = false
    eraseSecret()
  }
  function active(operation: Operation) {
    return !hidden.current && !operation.signal.aborted && generation.current === operation.generation
      && window.location.hash === operation.address && latest.current.isCurrentIdentity()
  }
  function begin(): Operation {
    invalidate(); clearSecret(); setConfirmation(null)
    const next = new AbortController()
    controller.current = next
    return { generation: generation.current, address: window.location.hash, signal: next.signal }
  }
  async function identityFailure(failure: unknown, operation: Operation, target: Route) {
    if (!active(operation)) return true
    if (isKeyRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
      clearSecret(); setNotice(''); setView({ route: target, result: { kind: 'revoked' } })
      await latest.current.recoverSession(failure)
      return true
    }
    if (isKeyRejection(failure, 403, 'PASSWORD_CHANGE_REQUIRED')) {
      clearSecret(); setNotice(''); setView({ route: target, result: { kind: 'revoked' } })
      await latest.current.reloadIdentity()
      return true
    }
    if (isKeyRejection(failure, 403, 'FORBIDDEN')) {
      clearSecret(); setNotice(''); setView({ route: target, result: { kind: 'denied' } })
      return true
    }
    return false
  }
  async function read(message = '') {
    if (hidden.current || !latest.current.isCurrentIdentity()) return
    const operation = begin()
    const target = route()
    setNotice(message); setView({ route: target, result: { kind: 'loading' } })
    if (target.kind === 'invalid') return
    try {
      const result: Result = target.kind === 'list'
        ? { kind: 'list', page: await listKeys(target.after, operation.signal) }
        : { kind: 'detail', key: await getKey(target.id, operation.signal) }
      if (active(operation)) setView({ route: target, result })
    } catch (failure) {
      if (await identityFailure(failure, operation, target) || !active(operation)) return
      const kind = target.kind === 'detail' && isKeyRejection(failure, 404, 'KEY_NOT_FOUND') ? 'missing' : 'failed'
      setView({ route: target, result: { kind } })
    }
  }
  useLayoutEffect(() => {
    hidden.current = false
    function changed(event: Event) {
      if (event !== ownNavigation.current) void read()
    }
    function hide() {
      hidden.current = true
      invalidate(); clearSecret(); setConfirmation(null); setNotice('')
      setView({ route: route(), result: { kind: 'loading' } })
    }
    function restored(event: PageTransitionEvent) {
      if (!event.persisted && !hidden.current) return
      hidden.current = false
      void read()
    }
    window.addEventListener('hashchange', changed)
    window.addEventListener('pagehide', hide)
    window.addEventListener('pageshow', restored)
    void read()
    return () => {
      hidden.current = true; invalidate()
      window.removeEventListener('hashchange', changed)
      window.removeEventListener('pagehide', hide)
      window.removeEventListener('pageshow', restored)
    }
  }, [])
  useLayoutEffect(() => {
    if (secretNode.current) secretNode.current.textContent = showSecret ? secret.current ?? '' : ''
  }, [showSecret])

  async function copySecret() {
    const material = secret.current
    const running = controller.current
    if (!material || !running || copying.current || hidden.current || !latest.current.isCurrentIdentity()) return
    const operation = { generation: generation.current, address: window.location.hash, signal: running.signal }
    if (view.route.kind !== 'detail' || operation.address !== '#/keys/'+view.route.id) return
    copying.current = true; setCopyState('pending')
    let outcome: 'success' | 'failed'
    try { await navigator.clipboard.writeText(material); outcome = 'success' }
    catch { outcome = 'failed' }
    if (active(operation) && secret.current === material) {
      copying.current = false; setCopyState(outcome)
    }
  }
  async function mutate(target: Confirmation) {
    const current = latest.current
    if (!current.csrf || writing.current || hidden.current || !current.isCurrentIdentity()) return
    const currentRoute = route()
    if (target.kind === 'create' && (currentRoute.kind !== 'list' || view.route.kind !== 'list'
      || currentRoute.after !== view.route.after || view.result.kind !== 'list')) return
    if (target.kind === 'revoke' && (currentRoute.kind !== 'detail' || currentRoute.id !== target.id
      || view.result.kind !== 'detail' || view.result.key.id !== target.id || view.result.key.revokedAt !== null)) return
    let id: string
    if (target.kind === 'create') {
      try {
        id = crypto.randomUUID()
        if (!isKeyId(id)) throw new Error('invalid public identifier')
        const oldURL = window.location.href
        // Establish public recovery address before sending any write.
        window.history.pushState(null, '', '#/keys/'+id)
        const event = new HashChangeEvent('hashchange', { oldURL, newURL: window.location.href })
        ownNavigation.current = event
        window.dispatchEvent(event)
        ownNavigation.current = null
      } catch {
        ownNavigation.current = null; setConfirmation(null)
        setNotice('暂时无法建立创建核对地址，本次未发送创建请求。')
        return
      }
    } else id = target.id
    const detailRoute: Route = { kind: 'detail', id }
    const operation = begin()
    writing.current = true; current.clearNotice(); setNotice('')
    setView({ route: detailRoute, result: { kind: 'pending' } })
    try {
      if (target.kind === 'create') {
        const created = await createKey(id, current.csrf, operation.signal)
        if (!active(operation)) return
        secret.current = created.secret; setShowSecret(true)
        setView({ route: detailRoute, result: { kind: 'detail', key: created.key } })
      } else {
        const value = await revokeKey(id, current.csrf, operation.signal)
        if (!active(operation)) return
        setNotice('服务端已确认 Key 撤销。')
        setView({ route: detailRoute, result: { kind: 'detail', key: value } })
      }
    } catch (failure) {
      if (await identityFailure(failure, operation, detailRoute) || !active(operation)) return
      let message = target.kind === 'create' ? '暂时无法确认此次创建，请按原编号核对。' : '暂时无法确认此次撤销，请按原编号核对。'
      if (isKeyRejection(failure, 403, 'CSRF_TOKEN_INVALID')) {
        message = '本次写入未执行，更新验证信息后请主动操作。'
        await latest.current.refreshToken()
        if (!active(operation)) return
      } else if (failure instanceof KeyRejection || failure instanceof KeyBoundaryError && failure.kind === 'invalid-input') {
        message = failure.message
      }
      // Never replay POST, even after CSRF refresh or a missing receipt.
      await read(message)
    } finally {
      if (active(operation)) writing.current = false
    }
  }

  const target = view.route, result = view.result
  const pending = result.kind === 'pending', loading = result.kind === 'loading', isDetail = target.kind === 'detail'
  const canWrite = !!props.csrf && !pending && !loading && !showSecret
  return <section ref={section} tabIndex={-1} aria-label="API Keys" className={'min-w-0 space-y-5 '+(isDetail ? 'mx-auto max-w-4xl' : '')}>
    <PageHeader label={isDetail ? 'Key 详情' : 'API Keys'}
      description={isDetail ? '查看个人密钥状态与核对结果。' : '创建和管理访问平台 API 的个人密钥。'}
      actions={<>
        {isDetail && <Button asChild variant="ghost"><a href="#/keys">返回 Key 列表</a></Button>}
        {target.kind !== 'invalid' && <Button variant="secondary" disabled={pending || loading} onClick={() => void read(notice)}>{isDetail ? '重新核对 Key' : '重新读取 Key 列表'}</Button>}
        {result.kind === 'list' && <Button disabled={!canWrite} onClick={event => { focusOrigin.current=event.currentTarget; setConfirmation({kind:'create'}) }}><RiAddLine aria-hidden="true"/>创建 API Key</Button>}
      </>}/>
    {target.kind === 'invalid' ? <Callout title="Key 地址有误，请返回列表。" role="alert" variant="error"><a className="underline" href="#/keys">返回 Key 列表</a></Callout> : <>
      {notice && <Callout title={notice} role="status" variant="neutral"/>}
      {loading && <p role="status" className="text-sm text-muted-foreground">正在读取 API Key…</p>}
      {pending && <Callout title="正在确认 Key 操作结果…" role="status">请勿重复提交。离开后可按原编号读取核对。</Callout>}
      {result.kind === 'revoked' && <p role="status">正在恢复登录状态…</p>}
      {result.kind === 'denied' && <Callout title="当前账号不能管理个人 API Key。" variant="error" role="alert"/>}
      {result.kind === 'failed' && <Callout title="暂时无法读取 API Key，请重试。" variant="error" role="alert"/>}
      {result.kind === 'missing' && <Callout title="本次未查到 Key，不代表原操作最终失败。" variant="warning" role="status">请按原编号手动重新核对。</Callout>}
      {result.kind === 'list' && <>
        <Callout title="完整密钥仅在创建成功时显示一次。" variant="neutral">请自行安全保存；撤销后不能恢复。</Callout>
        <KeyList page={result.page} after={target.kind === 'list' ? target.after : undefined}/>
      </>}
      {result.kind === 'detail' && <>
        {showSecret ? <Card className="min-w-0 space-y-3">
          <Callout title="Key 已创建，请立即安全保存。" variant="success" role="status">完整值仅在本次结果中显示；离开、刷新或重新核对后不会再次展示。</Callout>
          <code ref={secretNode} aria-label="一次性完整密钥" className="block select-all break-all rounded-lg border border-border bg-muted/40 p-3 font-mono text-sm leading-6"/>
          <div className="flex flex-wrap gap-2">
            <Button variant="secondary" disabled={copyState === 'pending'} onClick={() => void copySecret()}>复制密钥</Button>
            <Button onClick={clearSecret}>我已安全保存</Button>
          </div>
          <p role="status" className="text-xs text-muted-foreground">{copyState === 'success' ? '密钥已复制，请妥善保存剪贴板内容。' : copyState === 'failed' ? '复制失败，请手动选择完整值复制。' : copyState === 'pending' ? '正在复制…' : ''}</p>
        </Card> : <Callout title="完整密钥不会再次显示。" variant="neutral">如果没有安全保存完整值，可撤销该 Key 并主动创建新的密钥。</Callout>}
        <Metadata value={result.key}/>
        {result.key.revokedAt === null && !showSecret && <div className="flex flex-wrap justify-end">
          <Button variant="destructive" disabled={!canWrite} onClick={event => { focusOrigin.current=event.currentTarget; setConfirmation({kind:'revoke',id:result.key.id}) }}>撤销 Key</Button>
        </div>}
      </>}
    </>}
    <Dialog open={confirmation !== null} onOpenChange={open => { if (!open) setConfirmation(null) }}>
      <DialogContent onCloseAutoFocus={event => {
        event.preventDefault()
        const origin = focusOrigin.current
        if (origin?.isConnected && !origin.disabled) origin.focus()
        else section.current?.focus()
      }}>
        <DialogHeader>
          <DialogTitle>{confirmation?.kind === 'revoke' ? '撤销 API Key？' : '创建 API Key'}</DialogTitle>
          <DialogDescription>{confirmation?.kind === 'revoke' ? '撤销后该密钥不能发起新的 API 调用，此操作不可恢复。' : '创建成功后，请立即复制并安全保存完整值。它不会再次显示。'}</DialogDescription>
        </DialogHeader>
        {confirmation?.kind === 'revoke' && <p className="break-all font-mono text-xs text-muted-foreground">{confirmation.id}</p>}
        <DialogFooter>
          <Button variant="secondary" onClick={() => setConfirmation(null)}>取消</Button>
          <Button variant={confirmation?.kind === 'revoke' ? 'destructive' : 'primary'} disabled={!canWrite} onClick={() => { if (confirmation) void mutate(confirmation) }}>{confirmation?.kind === 'revoke' ? '确认撤销' : '确认创建'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  </section>
}
