import { useEffect, useRef, useState } from 'react'
import { getCatalogApi, isCatalogId, isCatalogRejection, listCatalog, type CatalogDetail, type CatalogPage } from './apiCatalogs'
import { Button } from './components/ui/button'

type Result<T> = { kind: 'loading' } | { kind: 'ready'; value: T } | { kind: 'failed' }
type CatalogView =
  | { kind: 'list'; after?: string; result: Result<CatalogPage> }
  | { kind: 'detail'; apiId: string; result: Result<CatalogDetail> | { kind: 'notFound' } }
  | { kind: 'invalid' }
  | { kind: 'revoked' }
type Props = { recoverSession: (failure: unknown) => Promise<boolean>; reloadIdentity: () => Promise<void> }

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

// 文档值仅作文本展示，保留字段顺序、布尔值和示例空白。
function Documentation({ detail }: { detail: CatalogDetail }) {
  const values = [['API 编号', detail.apiId], ['版本号', String(detail.versionNumber)], ['名称', detail.name], ['HTTP 方法', detail.method],
    ['说明', detail.description], ['请求示例', detail.requestExample], ['响应示例', detail.responseExample]]
  return <div className="space-y-4">
    <p>当前仅供查阅，暂不支持通过平台调用</p>
    <dl className="space-y-3">{values.map(([label, value]) => value !== undefined && <div key={label}>
      <dt className="text-sm font-medium">{label}</dt><dd className="whitespace-pre-wrap break-all">{value}</dd>
    </div>)}</dl>
    <h3 className="font-medium">输入字段定义</h3>
    {detail.inputFields.length === 0 ? <p>无输入字段</p> : <ol className="space-y-3">{detail.inputFields.map((field, index) =>
      <li key={index}><h4>字段 {index + 1}</h4><dl>
        <div><dt>位置</dt><dd>{field.location}</dd></div>
        <div><dt>字段名称</dt><dd className="whitespace-pre-wrap break-all">{field.name}</dd></div>
        <div><dt>类型</dt><dd>{field.type}</dd></div>
        <div><dt>必填</dt><dd>{String(field.required)}</dd></div>
      </dl></li>)}</ol>}
  </div>
}

// 每次读取独占一个代次，换页、重试及卸载立即废弃旧回调。
export function ApiCatalog({ recoverSession, reloadIdentity }: Props) {
  const generation = useRef(0)
  const [view, setView] = useState<CatalogView>(route)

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

  return <section aria-label="API 目录" className="space-y-4 border-t border-input pt-5">
    <h2 className="text-lg font-semibold">{view.kind === 'detail' ? 'API 文档' : 'API 目录'}</h2>
    {view.kind === 'invalid' ? <p role="alert">目录地址有误，请返回目录。</p> : view.kind === 'revoked' ? <p role="status">正在恢复登录状态…</p> : <>
      {view.result.kind === 'loading' && <p role="status">正在读取 API 目录…</p>}
      {view.result.kind === 'failed' && <p role="alert">暂时无法读取 API 目录，请重试。</p>}
      {view.kind === 'list' && view.result.kind === 'ready' && (view.result.value.items.length === 0 ? <p>暂无已发布 API</p> : <>
        <ul className="space-y-3">{view.result.value.items.map(item => <li key={item.apiId}>
          <a className="break-all underline" href={`#/catalog/${item.apiId}`}>{item.name} · {item.apiId}</a>
        </li>)}</ul>
        {view.result.value.nextAfter && <a className="underline" href={`#/catalog?after=${view.result.value.nextAfter}`}>下一页</a>}
      </>)}
      {view.kind === 'detail' && view.result.kind === 'notFound' && <p role="alert">本次未查到此 API。</p>}
      {view.kind === 'detail' && view.result.kind === 'ready' && <Documentation detail={view.result.value} />}
      <Button type="button" onClick={() => void read()}>{view.kind === 'detail' ? '重新读取 API 文档' : '重新读取目录'}</Button>
    </>}
    <a className="underline" href="#/catalog">{view.kind === 'list' ? 'API 目录' : '返回目录'}</a>
  </section>
}
