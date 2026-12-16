import { useEffect, useRef, useState } from 'react'
import { RiArrowRightSLine, RiFileCodeLine } from '@remixicon/react'
import { getCatalogApi, isCatalogId, isCatalogRejection, listCatalog, type CatalogDetail, type CatalogPage } from './apiCatalogs'
import { PageHeader } from './components/PageHeader'
import { Badge, Button, Callout, Card, Table, TableBody, TableCell, TableHead, TableHeaderCell, TableRoot, TableRow } from './components/ui'

type Result<T> = { kind: 'loading' } | { kind: 'ready'; value: T } | { kind: 'failed' }
type CatalogView =
  | { kind: 'list'; after?: string; result: Result<CatalogPage> }
  | { kind: 'detail'; apiId: string; result: Result<CatalogDetail> | { kind: 'notFound' } }
  | { kind: 'invalid' }
  | { kind: 'revoked' }
type Props = { recoverSession: (failure: unknown) => Promise<boolean>; reloadIdentity: () => Promise<void>; canManageKeys?: boolean }

// 子路由只识别目录地址，错误地址不向管理端探测。
function route(): CatalogView {
  const hash = window.location.hash
  if (hash === '' || hash === '#/catalog') return { kind: 'list', result: { kind: 'loading' } }
  const page = /^#\/catalog\?after=([^?&#/]+)$/.exec(hash)
  if (page && isCatalogId(page[1])) return { kind: 'list', after: page[1], result: { kind: 'loading' } }
  const detail = /^#\/catalog\/([^?&#/]+)$/.exec(hash)
  if (detail && isCatalogId(detail[1])) return { kind: 'detail', apiId: detail[1], result: { kind: 'loading' } }
  return { kind: 'invalid' }
}

// 文档页先提供精确调用路径，再展示参数与原始示例；技术编号放到次级区域。
function Documentation({ detail, canManageKeys }: { detail: CatalogDetail; canManageKeys: boolean }) {
  const [copyState, setCopyState] = useState<'idle' | 'pending' | 'success' | 'failed'>('idle')
  const copyGeneration = useRef(0)
  const copying = useRef(false)
  useEffect(() => () => { copyGeneration.current += 1 }, [])

  async function copyPath() {
    const address = window.location.hash
    if (address !== `#/catalog/${detail.apiId}` || copying.current) return
    const started = ++copyGeneration.current
    copying.current = true
    setCopyState('pending')
    let result: 'success' | 'failed'
    try {
      await navigator.clipboard.writeText(detail.invocationPath)
      result = 'success'
    } catch {
      result = 'failed'
    }
    if (copyGeneration.current !== started) return
    copying.current = false
    if (window.location.hash === address) setCopyState(result)
  }

  const spec: [string, string][] = [['API 编号', detail.apiId], ['版本号', String(detail.versionNumber)]]
  const pathFields = detail.inputFields.filter(field => field.location === 'PATH')
  const requestShape = detail.method === 'GET' || detail.method === 'DELETE'
    ? 'QUERY 字段通过 URL 查询参数传入；DELETE 使用空正文。'
    : 'BODY 字段通过 JSON 请求正文传入；该方法不接受非空查询串。'
  const examples: [string, string | undefined][] = [['请求示例', detail.requestExample], ['响应示例', detail.responseExample]]
  return <div className="space-y-6">
    <Card className="min-w-0 space-y-3">
      <h3 className="text-sm font-semibold text-foreground">调用路径</h3>
      <div className="flex min-w-0 flex-col gap-3 rounded-lg border border-border bg-muted/40 p-3 sm:flex-row sm:items-center">
        <Badge variant="outline" className="font-mono">{detail.method}</Badge>
        <code className="block min-w-0 flex-1 break-all font-mono text-xs leading-relaxed text-foreground">{detail.invocationPath}</code>
        <Button type="button" variant="secondary" className="w-full sm:w-auto" aria-disabled={copyState === 'pending'} onClick={() => void copyPath()}>复制路径</Button>
      </div>
      <p role="status" className="text-xs leading-5 text-muted-foreground">{copyState === 'pending' ? '正在复制…'
        : copyState === 'success' ? '路径已复制。'
        : copyState === 'failed' ? '复制失败，请手动选择路径复制。' : ''}</p>
      <div className="space-y-1 border-t border-border/60 pt-3 text-xs leading-5 text-muted-foreground">
        <p>{requestShape}</p>
        {pathFields.length > 0 && <p>还需追加具名 PATH 参数：{pathFields.map(field => field.name).join('、')}。每个参数按“字段名/字段值”成对追加到基础路径，顺序不限。</p>}
      </div>
    </Card>
    <div className="grid min-w-0 gap-6 lg:grid-cols-[minmax(0,1fr)_15rem] lg:items-start">
      <div className="min-w-0 space-y-6">
      {detail.description !== undefined && <section className="space-y-1.5">
        <h3 className="text-sm font-semibold text-foreground">说明</h3>
        <p className="text-sm leading-6 break-all text-pretty text-foreground">{detail.description}</p>
      </section>}
      <section className="space-y-2">
        <div className="flex items-baseline justify-between gap-3">
          <h3 id="catalog-fields-title" className="text-sm font-semibold text-foreground">输入字段定义</h3>
          <span className="text-xs text-muted-foreground tabular-nums">{detail.inputFields.length} 项</span>
        </div>
        {detail.inputFields.length === 0
          ? <p className="rounded-lg border border-dashed border-input px-4 py-6 text-center text-sm text-muted-foreground">无输入字段</p>
          : <Card className="overflow-hidden p-0">
            <TableRoot className="whitespace-normal">
              <Table aria-labelledby="catalog-fields-title" className="min-w-[26rem]">
                <TableHead className="bg-muted/40">
                  <TableRow className="hover:bg-transparent">
                    <TableHeaderCell scope="col" className="w-10">#</TableHeaderCell>
                    <TableHeaderCell scope="col" className="w-20">位置</TableHeaderCell>
                    <TableHeaderCell scope="col">字段名称</TableHeaderCell>
                    <TableHeaderCell scope="col" className="w-24">类型</TableHeaderCell>
                    <TableHeaderCell scope="col" className="w-16">必填</TableHeaderCell>
                  </TableRow>
                </TableHead>
                <TableBody>
                  {detail.inputFields.map((field, index) => <TableRow key={index} className="transition-colors hover:bg-muted/30">
                    <TableCell className="text-xs text-muted-foreground tabular-nums">{index + 1}</TableCell>
                    <TableCell className="font-mono text-xs text-muted-foreground">{field.location}</TableCell>
                    <TableCell className="max-w-64 break-all whitespace-normal font-medium">{field.name}</TableCell>
                    <TableCell><Badge variant="neutral">{field.type}</Badge></TableCell>
                    <TableCell className="text-xs text-muted-foreground">{String(field.required)}</TableCell>
                  </TableRow>)}
                </TableBody>
              </Table>
            </TableRoot>
          </Card>}
      </section>
      {examples.map(([label, value]) => value !== undefined && <section key={label} className="space-y-1.5">
        <h3 className="text-sm font-semibold text-foreground">{label}</h3>
        <pre className="overflow-x-auto rounded-lg border border-border bg-muted/40 p-3 font-mono text-xs leading-relaxed whitespace-pre-wrap break-all">{value}</pre>
      </section>)}
      </div>
      <aside className="min-w-0 space-y-3">
        <Card className="p-0">
          <h3 className="border-b border-border/60 px-3.5 py-3 text-sm font-semibold">接口信息</h3>
          <dl className="divide-y divide-border/60">
            {spec.map(([label, value]) => <div key={label} className="px-3.5 py-2.5">
              <dt className="text-xs text-muted-foreground">{label}</dt>
              <dd className="mt-0.5 break-all font-mono text-[0.8125rem] text-foreground">{value}</dd>
            </div>)}
          </dl>
        </Card>
        {canManageKeys && <Card className="space-y-3">
          <h3 className="text-sm font-semibold">接入准备</h3>
          <p className="text-xs leading-5 text-muted-foreground">使用个人 API Key 进行身份认证，在你的应用中发起调用。</p>
          <Button asChild variant="secondary" className="w-full"><a href="#/keys">管理 API Keys</a></Button>
        </Card>}
        <p className="rounded-lg bg-muted/50 px-3.5 py-2.5 text-xs leading-5 text-muted-foreground">当前仅供查阅，本页面不直接发起 API 调用。</p>
      </aside>
    </div>
  </div>
}

// 每次读取独占一个代次，换页、重试及卸载立即废弃旧回调。
export function ApiCatalog({ recoverSession, reloadIdentity, canManageKeys = false }: Props) {
  const generation = useRef(0)
  const [view, setView] = useState<CatalogView>(route)
  const detail = view.kind === 'detail' && view.result.kind === 'ready' ? view.result.value : null

  // 先撤下上次结果，身份拒绝只在当前页面仍有效时交给 App。
  async function read() {
    const started = ++generation.current
    const address = window.location.hash
    const page = route()
    setView(page)
    if (page.kind !== 'list' && page.kind !== 'detail') return
    try {
      if (page.kind === 'list') {
        const value = await listCatalog(page.after)
        if (generation.current !== started || window.location.hash !== address) return
        setView({ ...page, result: { kind: 'ready', value } })
      } else {
        const value = await getCatalogApi(page.apiId)
        if (generation.current !== started || window.location.hash !== address) return
        setView({ ...page, result: { kind: 'ready', value } })
      }
    } catch (failure) {
      if (generation.current !== started || window.location.hash !== address) return
      if (isCatalogRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
        setView({ kind: 'revoked' })
        await recoverSession(failure)
        if (generation.current !== started || window.location.hash !== address) return
      } else if (isCatalogRejection(failure, 403, 'PASSWORD_CHANGE_REQUIRED')) {
        setView({ kind: 'revoked' })
        await reloadIdentity()
        if (generation.current !== started || window.location.hash !== address) return
      } else if (isCatalogRejection(failure, 400, 'INVALID_REQUEST')) {
        setView({ kind: 'invalid' })
      } else {
        if (page.kind === 'detail' && isCatalogRejection(failure, 404, 'CATALOG_API_NOT_FOUND')) {
          setView({ ...page, result: { kind: 'notFound' } })
        } else {
          setView({ ...page, result: { kind: 'failed' } })
        }
      }
    }
  }

  useEffect(() => {
    const changed = () => { void read() }
    window.addEventListener('hashchange', changed)
    changed()
    return () => { generation.current += 1; window.removeEventListener('hashchange', changed) }
  }, [])

  return <section aria-label="API 目录" className={`animate-slide-up-and-fade space-y-5 ${view.kind === 'detail' ? 'mx-auto max-w-5xl' : ''}`}>
    <PageHeader
      label={view.kind === 'detail' ? 'API 文档' : 'API 目录'}
      title={detail?.name}
      description={view.kind === 'list' ? '发现平台提供的 API，查看调用路径、参数与接入文档。' : undefined}
      actions={<>
        {(view.kind === 'list' || view.kind === 'detail') && <Button type="button" variant="secondary" size="sm" onClick={() => void read()}>{view.kind === 'detail' ? '重新读取 API 文档' : '重新读取目录'}</Button>}
        {view.kind !== 'list' && <Button asChild variant="ghost" size="sm"><a href="#/catalog">返回目录</a></Button>}
      </>}
    />
    {view.kind === 'invalid' ? <Callout variant="error" role="alert" title="目录地址有误，请返回目录。" />
      : view.kind === 'revoked' ? <p role="status" className="text-sm text-muted-foreground">正在恢复登录状态…</p>
      : <>
        {view.result.kind === 'loading' && <div className="space-y-2" role="status" aria-label="正在读取 API 目录…">
          <p className="text-sm text-muted-foreground">正在读取 API 目录…</p>
          <div className="h-12 w-full animate-pulse rounded-lg bg-muted" />
          <div className="h-12 w-full animate-pulse rounded-lg bg-muted" />
          <div className="h-12 w-2/3 animate-pulse rounded-lg bg-muted" />
        </div>}
        {view.result.kind === 'failed' && <Callout variant="error" role="alert" title="暂时无法读取 API 目录，请重试。" />}
        {view.kind === 'list' && view.result.kind === 'ready' && (view.result.value.items.length === 0
          ? <Card className="px-6 py-14 text-center">
            <p className="text-sm font-medium text-foreground">{view.after ? '本页没有可用 API' : '暂无已发布 API'}</p>
            <p className="mt-1 text-sm text-muted-foreground">{view.after ? '目录可能已经更新，请返回第一页继续浏览。' : '管理员发布配置版本后，文档会出现在这里。'}</p>
            {view.after && <Button asChild variant="secondary" size="sm" className="mx-auto mt-4"><a href="#/catalog">回到第一页</a></Button>}
          </Card>
          : <Card className="overflow-hidden p-0">
            {/* 整行进入详情，链接可访问名称保持“名称 · 编号”；编号在窄屏仍留在同一行内换行。 */}
            <ul className="divide-y divide-border/60">{view.result.value.items.map(item => <li key={item.apiId}>
              <a href={`#/catalog/${item.apiId}`} aria-label={`${item.name} · ${item.apiId}`}
                className="group flex items-center gap-3 px-4 py-3.5 transition-colors hover:bg-muted/50 focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring focus-visible:outline-none">
                <span className="grid size-9 shrink-0 place-items-center rounded-lg bg-muted text-muted-foreground">
                  <RiFileCodeLine aria-hidden="true" className="size-5" />
                </span>
                <span className="min-w-0 flex-1">
                  <span className="block break-words text-sm font-medium text-foreground">{item.name}</span>
                  <span className="mt-1 block break-all font-mono text-xs text-muted-foreground">{item.apiId}</span>
                </span>
                <RiArrowRightSLine aria-hidden="true" className="size-4 shrink-0 text-muted-foreground/60 transition-transform group-hover:translate-x-0.5" />
              </a>
            </li>)}</ul>
            {/* 游标分页没有总页数，只提示本页条数，不虚构统计。 */}
            <div className="flex items-center justify-between gap-3 border-t border-border/60 px-4 py-2">
              <p className="text-xs text-muted-foreground tabular-nums">本页 {view.result.value.items.length} 条</p>
              {view.result.value.nextAfter && <Button asChild variant="ghost" size="sm" className="-mr-2"><a href={`#/catalog?after=${view.result.value.nextAfter}`}>下一页</a></Button>}
            </div>
          </Card>)}
        {view.kind === 'detail' && view.result.kind === 'notFound' && <Callout variant="error" role="alert" title="本次未查到此 API。" />}
        {detail && <Documentation key={detail.apiId} detail={detail} canManageKeys={canManageKeys} />}
      </>}
  </section>
}
