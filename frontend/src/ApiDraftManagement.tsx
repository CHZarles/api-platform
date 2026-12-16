import { useEffect, useRef, useState, type FormEvent } from 'react'
import { RiArrowRightSLine } from '@remixicon/react'
import { AuthError, type Token } from './auth'
import { createDraft, getDraft, getEditableDraft, updateDraft, getPublication, publishDraft, isDraftId, listDrafts, type CreateDraft, type DraftDetail, type DraftPage, type InputField, type EditableDraftDetail, type PublishedVersion } from './apiDrafts'
import { Button, Callout, Card, Input, Label, SelectNative, Textarea } from './components/ui'
import { PageHeader } from './components/PageHeader'

type Props = {
  csrf: Token | null
  externalBusy: boolean
  recoverSession: (failure: unknown) => Promise<boolean>
  reloadIdentity: () => Promise<void>
  refreshToken: () => Promise<void>
  clearNotice: () => void
}
// 空值统一用虚线框占位，和填了内容的实线分组区分开。
const emptyBox = 'rounded-lg border border-dashed border-input px-4 py-4 text-center text-sm text-muted-foreground'
type Read<T> = { kind: 'loading' } | { kind: 'ready'; value: T } | { kind: 'failed' } | { kind: 'missing' }
type PublicationRead = Read<PublishedVersion> | { kind: 'unpublished' }
type FormValues = Omit<CreateDraft, 'timeoutSeconds' | 'inputFields'> & { timeoutSeconds: string; inputFields: InputField[] | null; upstreamTokenConfigured?: boolean }
type Editor = { form: FormValues; phase: 'editing' | 'submitting' | 'refreshing' | 'conflict' | 'limit' | 'missing' | 'frozen'; errors: Record<string, string>; notice: string }
type Page =
  | { kind: 'list'; after: string | undefined; result: Read<DraftPage> }
  | ({ kind: 'new' } & Editor)
  | { kind: 'edit-load'; id: string; result: Read<EditableDraftDetail>; publication?: PublicationRead }
  | ({ kind: 'edit'; baseline: EditableDraftDetail; latest: Read<EditableDraftDetail> | null; publication?: PublicationRead } & Editor)
  | { kind: 'check-update'; id: string; result: Read<EditableDraftDetail>; input: CreateDraft | null; notice: string; publication?: PublicationRead }
  | { kind: 'detail'; id: string; result: Read<DraftDetail>; publication?: PublicationRead }
  | { kind: 'check'; id: string; result: Read<DraftDetail>; input: CreateDraft | null; notice: string }
  | { kind: 'publish'; id: string; result: Read<EditableDraftDetail>; publication?: PublicationRead; phase: 'checking' | 'submitting' | 'refreshing' | 'conflict' | 'needs-read'; errors: Record<string, string>; notice: string }
  | { kind: 'publication'; id: string; result: PublicationRead; notice: string }
  | { kind: 'invalid' }
  | { kind: 'revoked' }

function route(): Page {
  const hash = window.location.hash
  if (!hash.startsWith('#/drafts')) return { kind: 'list', after: undefined, result: { kind: 'loading' } }
  if (hash === '#/drafts') return { kind: 'list', after: undefined, result: { kind: 'loading' } }
  if (hash === '#/drafts/new') return { kind: 'new', form: { id: crypto.randomUUID(), name: '', timeoutSeconds: '', inputFields: null }, phase: 'editing', errors: {}, notice: '' }
  const publicationMatch = /^#\/drafts\/([^/]+)\/(publish|publication)$/.exec(hash)
  if (publicationMatch && isDraftId(publicationMatch[1])) return publicationMatch[2] === 'publish'
    ? { kind: 'publish', id: publicationMatch[1], result: { kind: 'loading' }, phase: 'checking', errors: {}, notice: '' }
    : { kind: 'publication', id: publicationMatch[1], result: { kind: 'loading' }, notice: '' }
  const editMatch = /^#\/drafts\/([^/]+)\/(edit|check-update)$/.exec(hash)
  if (editMatch && isDraftId(editMatch[1])) return editMatch[2] === 'edit'
    ? { kind: 'edit-load', id: editMatch[1], result: { kind: 'loading' } }
    : { kind: 'check-update', id: editMatch[1], result: { kind: 'loading' }, input: null, notice: '暂时无法确认此次修改。以下仅为当前保存内容，不能据此判定此次请求结果。' }
  const match = /^#\/drafts\/(check\/)?([^/]+)$/.exec(hash)
  if (!match || !isDraftId(match[2])) return { kind: 'invalid' }
  return match[1] ? { kind: 'check', id: match[2], result: { kind: 'loading' }, input: null, notice: '暂时无法确认此次保存，请按编号核对。' }
    : { kind: 'detail', id: match[2], result: { kind: 'loading' } }
}

function replaceAddress(hash: string) {
  window.history.replaceState(null, '', hash)
  if (window.location.hash !== hash) throw new Error('Draft address was not retained')
}

function payload(form: FormValues): CreateDraft {
  return {
    id: form.id, name: form.name,
    ...(form.description ? { description: form.description } : {}),
    ...(form.method ? { method: form.method } : {}),
    ...(form.upstreamBaseUrl ? { upstreamBaseUrl: form.upstreamBaseUrl } : {}),
    ...(form.upstreamPath ? { upstreamPath: form.upstreamPath } : {}),
    ...(form.inputFields !== null ? { inputFields: form.inputFields } : {}),
    ...(form.upstreamAuth ? { upstreamAuth: form.upstreamAuth } : {}),
    ...(form.upstreamToken !== undefined ? { upstreamToken: form.upstreamToken } : {}),
    ...(form.timeoutSeconds !== '' ? { timeoutSeconds: Number(form.timeoutSeconds) } : {}),
    ...(form.requestExample ? { requestExample: form.requestExample } : {}),
    ...(form.responseExample ? { responseExample: form.responseExample } : {}),
  }
}

// 核对页只显示脱敏后的输入；未知写入结果不会继续保留待提交 Token。
function redactToken(input: CreateDraft): CreateDraft {
  return input.upstreamToken === undefined ? input : { ...input, upstreamToken: '[已隐藏]' }
}

function discardToken(input: CreateDraft): CreateDraft {
  const safe = { ...input }
  delete safe.upstreamToken
  return safe
}

// 以完整已读基线初始化编辑，未保存输入只存在当前页面内存。
function editor(baseline: EditableDraftDetail): Page {
  return { kind: 'edit', baseline, latest: null, publication: { kind: 'unpublished' }, form: { ...baseline.draft, timeoutSeconds: baseline.draft.timeoutSeconds === undefined ? '' : String(baseline.draft.timeoutSeconds), inputFields: baseline.draft.inputFields ?? null }, phase: 'editing', errors: {}, notice: '' }
}

// 只读展示保存内容：按“基本信息 / 上游配置 / 输入字段 / 调用示例”分组，
// 每组用分隔行收拢，长值仍可换行，示例保留原文。
function Detail({ draft, version = false, omitName = false }: { draft: DraftDetail; version?: boolean; omitName?: boolean }) {
  const groups: [string, [string, string | number | undefined][]][] = [
    ['基本信息', [
      ...(!version ? [['编号', draft.id], ['状态', '来源草稿']] as [string, string][] : []),
      ...(omitName ? [] : [['名称', draft.name]] as [string, string | undefined][]),
      ['说明', draft.description], ['HTTP 方法', draft.method],
    ]],
    ['上游配置', [['上游地址', draft.upstreamBaseUrl], ['上游路径', draft.upstreamPath],
      ['上游认证', draft.upstreamAuth === 'BEARER' ? 'BEARER（凭据' + (draft.upstreamTokenConfigured ? '已配置）' : '未配置）') : draft.upstreamAuth],
      ['超时（秒）', draft.timeoutSeconds]]],
  ]
  const examples: [string, string | undefined][] = [['请求示例', draft.requestExample], ['响应示例', draft.responseExample]]
  return <div className="space-y-6">
    {groups.map(([title, rows]) => <section key={title} className="space-y-2">
      <h3 className="text-sm font-semibold text-foreground">{title}</h3>
      <dl className="overflow-hidden rounded-lg border border-border/70 bg-muted/20">
        {rows.map(([label, value]) => <div key={label} className="grid gap-0.5 border-b border-border/60 px-3.5 py-2 last:border-0 sm:grid-cols-[7rem_minmax(0,1fr)] sm:items-baseline sm:gap-4">
          <dt className="text-xs text-muted-foreground">{label}</dt>
          <dd className="min-w-0 break-all text-sm text-foreground">{value ?? '未填写'}</dd>
        </div>)}
      </dl>
    </section>)}
    <section className="space-y-2">
      <div className="flex items-baseline justify-between gap-3">
        <h3 className="text-sm font-semibold text-foreground">输入字段定义</h3>
        {draft.inputFields !== undefined && draft.inputFields.length > 0 && <span className="text-xs text-muted-foreground tabular-nums">{draft.inputFields.length} 项</span>}
      </div>
      {draft.inputFields === undefined ? <p className={emptyBox}>未填写</p> : draft.inputFields.length === 0 ? <p className={emptyBox}>空定义（0 项）</p> : <ol className="space-y-2">
        {draft.inputFields.map((field, index) => <li key={index} className="rounded-lg border border-border/70 bg-muted/20 px-3.5 py-2.5">
          <h4 className="text-xs font-medium text-muted-foreground">字段 {index + 1}</h4>
          <dl className="mt-1.5 grid gap-x-6 gap-y-1 text-sm sm:grid-cols-3">
            <div className="flex gap-2"><dt className="shrink-0 text-muted-foreground">位置</dt><dd className="font-medium">{field.location ?? '未填写'}</dd></div>
            <div className="flex min-w-0 gap-2"><dt className="shrink-0 text-muted-foreground">字段名称</dt><dd className="min-w-0 break-all font-medium">{field.name ?? '未填写'}</dd></div>
            <div className="flex gap-2"><dt className="shrink-0 text-muted-foreground">类型</dt><dd className="font-medium">{field.type ?? '未填写'}</dd></div>
            <div className="flex gap-2"><dt className="shrink-0 text-muted-foreground">必填</dt><dd className="font-medium">{field.required === undefined ? '未填写' : String(field.required)}</dd></div>
          </dl>
        </li>)}
      </ol>}
    </section>
    {examples.map(([label, value]) => <section key={label} className="space-y-1.5">
      <h3 className="text-sm font-semibold text-foreground">{label}</h3>
      {value === undefined ? <p className={emptyBox}>未填写</p>
        : <pre className="overflow-x-auto rounded-lg border border-border bg-muted/40 p-3 font-mono text-xs leading-relaxed whitespace-pre-wrap break-all">{value}</pre>}
    </section>)}
  </div>
}

// 只展示服务端确认的历史版本，不推测是哪次点击形成，也不推测当前在线。
function PublicationSummary({ version }: { version: PublishedVersion }) {
  const fields: [string, string][] = [
    ['发布版本', `V${version.versionNumber}`],
    ['HTTP 方法', version.configuration.method],
    ['生效超时', `${version.configuration.timeoutSeconds} 秒（${version.configuration.timeoutDefaulted ? '默认值' : '显式配置'}）`],
  ]
  return <>
    <Callout variant="success" role="status" title="发布版本已确认" className="gap-2 p-4">
      <p className="font-medium">此来源已有配置版本 1</p>
      <p className="mt-1">已确认版本存在，不代表 API 当前仍可调用。</p>
    </Callout>
    <Card className="overflow-hidden p-0">
      <dl className="grid divide-y divide-border/60 sm:grid-cols-3 sm:divide-x sm:divide-y-0">
        {fields.map(([label, value]) => <div key={label} className="min-w-0 space-y-1 px-4 py-3.5">
          <dt className="text-xs text-muted-foreground">{label}</dt>
          <dd className="break-words text-base font-semibold text-card-foreground">{value}</dd>
        </div>)}
      </dl>
    </Card>
  </>
}

function ReceiptLink({ id }: { id: string }) {
  return <a className="block break-all font-mono text-xs text-muted-foreground underline underline-offset-4 hover:text-foreground focus-visible:outline-2 focus-visible:outline-ring" href={`#/drafts/${id}/publication`}>发布结果核对链接 · {id}</a>
}

// 原始配置与技术编号仍可查阅，默认收起；展开不发起网络请求。
function PublicationDetails({ version }: { version: PublishedVersion }) {
  const meta: [string, string][] = [
    ['来源编号', version.sourceDraftId],
    ['来源修订', String(version.sourceRevision)],
    ['API 编号', version.apiId],
  ]
  const summaryClass = 'cursor-pointer rounded-lg px-4 py-3 text-sm font-medium text-card-foreground hover:bg-muted/40 focus-visible:outline-2 focus-visible:outline-ring'
  return <div className="space-y-3">
    <h3 className="text-sm font-semibold text-foreground">发布详情</h3>
    <details className="rounded-lg border border-border bg-card">
      <summary className={summaryClass}>完整配置快照</summary>
      <div className="border-t border-border p-4">
        <Detail draft={{ ...version.configuration, id: version.sourceDraftId, status: 'DRAFT' }} version omitName />
      </div>
    </details>
    <details className="rounded-lg border border-border bg-card">
      <summary className={summaryClass}>来源与修订信息</summary>
      <div className="space-y-4 border-t border-border p-4">
        <dl className="divide-y divide-border/60">
          {meta.map(([label, value]) => <div key={label} className="grid gap-1 py-2 sm:grid-cols-[7rem_minmax(0,1fr)]">
            <dt className="text-xs text-muted-foreground">{label}</dt>
            <dd className="min-w-0 break-all font-mono text-sm text-card-foreground">{value}</dd>
          </div>)}
        </dl>
        <ReceiptLink id={version.sourceDraftId} />
      </div>
    </details>
  </div>
}

// 新发布流程严格匹配 HTTP 状态与错误码，未知组合不能解除写入限制。
function rejected(failure: unknown, status: number, ...codes: string[]) {
  return failure instanceof AuthError && failure.status === status && typeof failure.problem?.code === 'string'
    && typeof failure.problem.message === 'string' && codes.includes(failure.problem.code)
    && typeof failure.problem.request_id === 'string' && /\P{White_Space}/u.test(failure.problem.request_id)
    && (failure.problem.errors === undefined || (Array.isArray(failure.problem.errors) && failure.problem.errors.every(item => item !== null
      && typeof item === 'object' && typeof item.field === 'string' && typeof item.code === 'string' && typeof item.message === 'string')))
}

// 管理草稿导航、首次保存、修改与只读核对，输入仅保存在当前组件内存中。
export function ApiDraftManagement({ csrf, externalBusy, recoverSession, reloadIdentity, refreshToken, clearNotice }: Props) {
  const [page, setPage] = useState<Page>(route)
  const generation = useRef(0)
  const request = useRef(0)
  const submitting = useRef(false)

  async function recover(failure: unknown, started: number, sequence: number, strict = false) {
    if (generation.current !== started || request.current !== sequence) return true
    const code = failure instanceof AuthError ? failure.problem.code : ''
    if ((!strict && ['AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED', 'ADMIN_REQUIRED', 'PASSWORD_CHANGE_REQUIRED'].includes(code))
      || rejected(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED') || rejected(failure, 403, 'ADMIN_REQUIRED', 'PASSWORD_CHANGE_REQUIRED')) {
      setPage({ kind: 'revoked' })
      submitting.current = false
      if (await recoverSession(failure)) return true
      if (generation.current !== started || request.current !== sequence) return true
      await reloadIdentity()
      return true
    }
    return false
  }

  // 读取当前页并丢弃旧页面的响应；失败后只提供手动重读。
  async function read(target: Page, saved?: DraftDetail) {
    if (target.kind === 'new' || target.kind === 'invalid' || target.kind === 'revoked') return
    const started = generation.current
    const sequence = ++request.current
    if (target.kind === 'edit') setPage({ ...target, latest: { kind: 'loading' }, publication: { kind: 'loading' } })
    else setPage({ ...target, result: { kind: 'loading' } })
    let source: EditableDraftDetail | DraftDetail | undefined
    try {
      if (target.kind === 'list') {
        const value = await listDrafts(target.after)
        if (generation.current === started && request.current === sequence) setPage({ ...target, result: { kind: 'ready', value } })
      } else if (target.kind === 'publication') {
        const value = await getPublication(target.id)
        if (generation.current === started && request.current === sequence) setPage({ ...target, result: { kind: 'ready', value } })
      } else if (target.kind === 'edit-load' || target.kind === 'check-update' || target.kind === 'edit' || target.kind === 'publish') {
        const value = await getEditableDraft(target.kind === 'edit' ? target.form.id : target.id)
        if (generation.current !== started || request.current !== sequence) return
        source = value
        if (target.kind === 'edit') setPage({ ...target, latest: { kind: 'ready', value }, publication: { kind: 'loading' } })
        else setPage({ ...target, result: { kind: 'ready', value }, publication: { kind: 'loading' } })
      } else {
        const value = saved ?? await getDraft(target.id)
        if (generation.current !== started || request.current !== sequence) return
        source = value
        setPage({ ...target, result: { kind: 'ready', value }, ...(target.kind === 'detail' ? { publication: { kind: 'loading' as const } } : {}) })
      }
      if (source && target.kind !== 'check' && target.kind !== 'list' && target.kind !== 'publication') {
        let publication: PublicationRead
        try { publication = { kind: 'ready', value: await getPublication(target.kind === 'edit' ? target.form.id : target.id) } }
        catch (failure) {
          if (generation.current !== started || request.current !== sequence || await recover(failure, started, sequence, true)) return
          publication = { kind: rejected(failure, 404, 'DRAFT_NOT_PUBLISHED') ? 'unpublished' : rejected(failure, 404, 'DRAFT_NOT_FOUND') ? 'missing' : 'failed' }
        }
        if (generation.current !== started || request.current !== sequence) return
        if (target.kind === 'edit-load' && publication.kind === 'unpublished') setPage(editor(source as EditableDraftDetail))
        else if (target.kind === 'edit') setPage({ ...target, latest: { kind: 'ready', value: source as EditableDraftDetail }, publication })
        else if (target.kind === 'detail') setPage({ ...target, result: { kind: 'ready', value: source as DraftDetail }, publication })
        else setPage({ ...target, result: { kind: 'ready', value: source as EditableDraftDetail }, publication, ...(target.kind === 'publish' ? { phase: 'checking' as const } : {}) })
      }
    } catch (failure) {
      if (generation.current !== started || request.current !== sequence || await recover(failure, started, sequence, target.kind !== 'list' && target.kind !== 'check')) return
      if (generation.current !== started || request.current !== sequence) return
      const result = { kind: rejected(failure, 404, 'DRAFT_NOT_FOUND') ? 'missing' : 'failed' } as const
      if (target.kind === 'edit') setPage({ ...target, latest: result })
      else if (target.kind === 'publication' && rejected(failure, 404, 'DRAFT_NOT_PUBLISHED')) setPage({ ...target, result: { kind: 'unpublished' } })
      else setPage({ ...target, result })
    }
  }

  // 冷启动及浏览器前进、返回都按地址恢复页面，并使旧请求失效。
  useEffect(() => {
    generation.current += 1
    function changed() {
      generation.current += 1
      request.current += 1
      submitting.current = false
      const target = route()
      setPage(target)
      void read(target)
    }
    window.addEventListener('hashchange', changed)
    changed()
    return () => {
      generation.current += 1
      request.current += 1
      window.removeEventListener('hashchange', changed)
    }
  }, [])

  function edit(change: Partial<FormValues>) {
    if ((page.kind === 'new' || page.kind === 'edit') && page.phase === 'editing') setPage({ ...page, form: { ...page.form, ...change } })
  }

  // 校验输入并保留核对地址后才写入；未知结果只核对原编号。
  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if ((page.kind !== 'new' && page.kind !== 'edit') || page.phase !== 'editing' || !csrf || externalBusy || submitting.current) return
    const timeoutSeconds = Number(page.form.timeoutSeconds)
    if (page.form.timeoutSeconds !== '' && (!/^-?\d+$/.test(page.form.timeoutSeconds) || !Number.isInteger(timeoutSeconds) || timeoutSeconds < 1 || timeoutSeconds > 120)) {
      setPage({ ...page, errors: { timeoutSeconds: '请输入 1 至 120 的整数。' } })
      return
    }
    const original = page
    const input = payload(page.form)
    const started = generation.current
    const sequence = ++request.current
    submitting.current = true
    try {
      replaceAddress(original.kind === 'edit' ? `#/drafts/${input.id}/check-update` : `#/drafts/check/${input.id}`)
    } catch {
      submitting.current = false
      setPage({ ...original, notice: '无法保留核对地址，本次未发送，请重试。' })
      return
    }
    clearNotice()
    setPage({ ...original, phase: 'submitting', errors: {}, notice: '正在保存…' })
    try {
      const { id, ...content } = input
      const expectedTokenConfigured = input.upstreamAuth === 'BEARER'
        ? input.upstreamToken !== undefined || (original.kind === 'edit' && original.form.upstreamTokenConfigured === true)
        : undefined
      const draft = original.kind === 'edit'
        ? (await updateDraft(id, { ...content, revision: original.baseline.revision }, csrf, expectedTokenConfigured)).draft
        : await createDraft(input, csrf)
      if (generation.current !== started || request.current !== sequence) return
      try { replaceAddress(`#/drafts/${input.id}`) } catch {
        if (original.kind !== 'edit') throw new Error('Draft detail address was not retained')
        const check: Page = { kind: 'check-update', id: input.id, input, result: { kind: 'loading' }, notice: '已收到修改回执，但无法恢复详情地址。请核对当前保存内容。' }
        setPage(check)
        await read(check)
        return
      }
      await read({ kind: 'detail', id: input.id, result: { kind: 'ready', value: draft } }, draft)
    } catch (failure) {
      if (generation.current !== started || request.current !== sequence || await recover(failure, started, sequence)) return
      if (generation.current !== started || request.current !== sequence) return
      const code = failure instanceof AuthError ? failure.problem.code : ''
      if (original.kind === 'edit' && rejected(failure, 409, 'DRAFT_ALREADY_PUBLISHED')) {
        try { replaceAddress(`#/drafts/${input.id}/edit`) } catch { /* 保留原核对地址也不会重发修改。 */ }
        setPage({ ...original, phase: 'frozen', errors: {}, notice: '此来源已形成配置版本，不能继续修改。' })
        return
      }
      const editRejected = original.kind === 'edit' && ['DRAFT_REVISION_CONFLICT', 'DRAFT_REVISION_LIMIT', 'DRAFT_NOT_FOUND'].includes(code)
      const known = editRejected || code === (original.kind === 'edit' ? 'DRAFT_UPDATE_FAILED' : 'DRAFT_CREATE_FAILED')
        || ['VALIDATION_FAILED', 'INVALID_REQUEST', 'UNSUPPORTED_MEDIA_TYPE', 'DRAFT_BODY_TOO_LARGE', 'SESSION_READ_FAILED', 'ACCOUNT_STATUS_READ_FAILED', 'CSRF_TOKEN_INVALID'].includes(code)
      if (known) {
        try { replaceAddress(original.kind === 'edit' ? `#/drafts/${input.id}/edit` : '#/drafts/new') } catch {
          setPage(original.kind === 'edit'
            ? { kind: 'check-update', id: input.id, input, result: { kind: 'failed' }, notice: '本次修改未保存，无法恢复编辑地址。请核对当前保存内容。' }
            : { kind: 'check', id: input.id, input: null, result: { kind: 'failed' }, notice: '本次未保存，无法恢复新建地址。请保留编号后返回列表。' })
          return
        }
        if (original.kind === 'edit' && editRejected) {
          setPage({ ...original, phase: code === 'DRAFT_REVISION_CONFLICT' ? 'conflict' : code === 'DRAFT_REVISION_LIMIT' ? 'limit' : 'missing', errors: {}, notice: code === 'DRAFT_REVISION_CONFLICT' ? '草稿已被修改，请重新读取后再保存。' : code === 'DRAFT_REVISION_LIMIT' ? '草稿修订已达上限，无法继续修改。' : '未找到此编号的草稿，不能保存修改。' })
          return
        }
        const errors = failure instanceof AuthError ? Object.fromEntries((failure.problem.errors ?? []).map(item => [item.field, item.message])) : {}
        setPage({ ...original, phase: code === 'CSRF_TOKEN_INVALID' ? 'refreshing' : 'editing', errors, notice: failure instanceof AuthError ? `本次未保存。${failure.message}` : '本次未保存。' })
        if (code === 'CSRF_TOKEN_INVALID') {
          if (generation.current !== started || request.current !== sequence) return
          await refreshToken()
          if (generation.current !== started || request.current !== sequence) return
          setPage({ ...original, phase: 'editing', errors, notice: '页面验证信息已更新或待重试获取，请手动保存。' })
        }
      } else {
        const safeInput = discardToken(input)
        const check: Page = original.kind === 'edit'
          ? { kind: 'check-update', id: input.id, input: safeInput, result: { kind: 'loading' }, notice: '暂时无法确认此次修改。以下仅为当前保存内容，不能据此判定此次请求结果。' }
          : { kind: 'check', id: input.id, input: safeInput, result: { kind: 'loading' }, notice: code === 'DRAFT_ID_EXISTS' ? '编号已存在，本次未新建。请按编号核对。' : '暂时无法确认此次保存，请按编号核对。' }
        setPage(check)
        await read(check)
      }
    } finally {
      if (generation.current === started) submitting.current = false
    }
  }

  // 地址和同步提交标记先于 POST，未知回执只读取一次原来源结果。
  async function publish() {
    if (page.kind !== 'publish' || page.phase !== 'checking' || page.result.kind !== 'ready'
      || page.publication?.kind !== 'unpublished' || !csrf || externalBusy || submitting.current) return
    const original = page
    const revision = page.result.value.revision
    const started = generation.current
    const sequence = ++request.current
    submitting.current = true
    try { replaceAddress(`#/drafts/${page.id}/publication`) }
    catch {
      submitting.current = false
      setPage({ ...original, notice: '无法保留发布结果地址，本次未发送，请重试。' })
      return
    }
    clearNotice()
    setPage({ ...original, phase: 'submitting', errors: {}, notice: '正在发布…' })
    try {
      const value = await publishDraft(original.id, revision, csrf)
      if (generation.current !== started || request.current !== sequence) return
      setPage({ kind: 'publication', id: original.id, result: { kind: 'ready', value }, notice: '' })
    } catch (failure) {
      if (generation.current !== started || request.current !== sequence || await recover(failure, started, sequence, true)) return
      if (generation.current !== started || request.current !== sequence) return
      const conflict = rejected(failure, 409, 'DRAFT_REVISION_CONFLICT')
      const needsRead = rejected(failure, 503, 'SESSION_READ_FAILED', 'ACCOUNT_STATUS_READ_FAILED')
      const missing = rejected(failure, 404, 'DRAFT_NOT_FOUND')
      const csrfRejected = rejected(failure, 403, 'CSRF_TOKEN_INVALID')
      const fields = rejected(failure, 422, 'DRAFT_NOT_PUBLISHABLE') && failure instanceof AuthError
        && Array.isArray(failure.problem.errors) && failure.problem.errors.length > 0
      const known = conflict || needsRead || missing || csrfRejected || fields || rejected(failure, 503, 'DRAFT_PUBLISH_FAILED')
        || rejected(failure, 400, 'VALIDATION_FAILED', 'INVALID_REQUEST') || rejected(failure, 415, 'UNSUPPORTED_MEDIA_TYPE') || rejected(failure, 413, 'DRAFT_BODY_TOO_LARGE')
      if (!known) {
        await read({ kind: 'publication', id: original.id, result: { kind: 'loading' }, notice: '暂时无法确认此次发布。以下仅核对来源已有的配置版本，不会重发发布。' })
        return
      }
      try { replaceAddress(`#/drafts/${original.id}/publish`) }
      catch {
        setPage({ kind: 'publication', id: original.id, result: { kind: 'failed' }, notice: '本次发布未完成，无法恢复检查地址。请核对原来源的发布结果。' })
        return
      }
      const errors = fields && failure instanceof AuthError ? Object.fromEntries((failure.problem.errors ?? []).map(item => [item.field, item.message])) : {}
      // 身份读取故障使旧发布依据失效，必须手动重新读取来源及发布状态。
      const next: Page = { ...original, phase: conflict ? 'conflict' : needsRead ? 'needs-read' : csrfRejected ? 'refreshing' : 'checking', errors,
        result: conflict || needsRead ? { kind: 'loading' } : missing ? { kind: 'missing' } : original.result,
        publication: conflict || needsRead || missing ? undefined : original.publication,
        notice: conflict ? '草稿已修改，请重新查看已保存内容后再发布。' : fields ? '请补齐草稿并保存后再发布。' : csrfRejected ? '正在更新页面验证信息…' : '本次发布未完成，请恢复读取后手动发布。' }
      setPage(next)
      if (csrfRejected) {
        await refreshToken()
        if (generation.current !== started || request.current !== sequence) return
        setPage({ ...next, phase: 'checking', notice: '页面验证信息已更新或待重试获取，请手动发布。' })
      }
    } finally {
      if (generation.current === started) submitting.current = false
    }
  }

  // 来源只有取得明确未发布状态才显示写入口，其他状态均保持只读。
  function publicationStatus(id: string, publication: PublicationRead | undefined, editing = false) {
    if (!publication || publication.kind === 'loading') return <p role="status" className="text-sm text-muted-foreground">正在读取发布状态…</p>
    if (publication.kind === 'ready') return <div className="space-y-3">
      <p role="status" className="text-sm text-muted-foreground">此来源已有配置版本 1</p>
      <Button asChild variant="secondary"><a href={`#/drafts/${id}/publication`}>查看配置版本</a></Button>
    </div>
    if (publication.kind === 'failed') return <p role="alert" className="text-sm text-destructive">暂时无法读取发布结果，请重新读取。当前来源只读。</p>
    if (publication.kind === 'missing') return <p role="status" className="text-sm text-muted-foreground">未找到此编号的来源草稿。</p>
    return <div className="flex flex-wrap gap-2">
      {!editing && <Button asChild variant="secondary"><a href={`#/drafts/${id}/edit`}>修改草稿</a></Button>}
      <Button asChild variant="secondary"><a href={`#/drafts/${id}/publish`}>首次发布检查</a></Button>
    </div>
  }

  function fieldError(field: string) {
    return (page.kind === 'new' || page.kind === 'edit') && page.errors[field] ? <p id={`draft-error-${field}`} className="text-sm text-destructive">{page.errors[field]}</p> : null
  }

  function described(field: string) {
    return { 'aria-invalid': (page.kind === 'new' || page.kind === 'edit') && !!page.errors[field], 'aria-describedby': (page.kind === 'new' || page.kind === 'edit') && page.errors[field] ? `draft-error-${field}` : undefined }
  }

  // 渲染单个文本表单项：Label 加 Input 或多行 Textarea，错误信息附在控件之后。
  function textField(field: 'name' | 'description' | 'upstreamBaseUrl' | 'upstreamPath' | 'timeoutSeconds' | 'requestExample' | 'responseExample', label: string, multiline = false) {
    if (page.kind !== 'new' && page.kind !== 'edit') return null
    const props = { id: `draft-${field}`, value: page.form[field] ?? '', onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) => edit({ [field]: event.target.value }), ...described(field) }
    return <div className="min-w-0 space-y-2">
      <Label htmlFor={props.id}>{label}</Label>
      {multiline ? <Textarea {...props} rows={4} /> : <Input {...props} />}
      {fieldError(field)}
    </div>
  }

  // 每个子页只保留一个页面标题：列表是“API 草稿”，其余按当前步骤命名。
  const pageTitle = page.kind === 'edit' ? '修改 API 草稿'
    : page.kind === 'new' ? '新建 API 草稿'
    : page.kind === 'edit-load' ? '读取待修改草稿'
    : page.kind === 'check-update' ? '核对修改结果'
    : page.kind === 'detail' ? '草稿详情'
    : page.kind === 'check' ? '核对草稿'
    : page.kind === 'publish' ? '首次发布检查'
    : page.kind === 'publication' ? '发布结果'
    : 'API 草稿'
  // 读到内容后，页头用草稿名称做主标题，步骤名退为上方的小标签。
  const pageName = (page.kind === 'detail' || page.kind === 'edit-load') && page.result.kind === 'ready'
    ? (page.kind === 'detail' ? page.result.value.name : page.result.value.draft.name)
    : page.kind === 'publication' && page.result.kind === 'ready'
      ? page.result.value.configuration.name
      : undefined

  return <section aria-label="API 草稿" className={`animate-slide-up-and-fade space-y-5 ${page.kind === 'publication' ? 'mx-auto max-w-4xl' : ''}`}>
    {page.kind !== 'invalid' && page.kind !== 'revoked' && <PageHeader
      label={pageTitle}
      title={pageName}
      titleId="drafts-title"
      description={page.kind === 'list' ? '管理 API 的初始配置与发布来源。' : page.kind === 'publication' ? '查看服务端确认的发布版本与配置记录。' : undefined}
      actions={page.kind === 'publication' ? undefined : <>
        {page.kind === 'edit' && <Button asChild variant="ghost" size="sm"><a href={`#/drafts/${page.form.id}`}>取消修改</a></Button>}
        {(page.kind === 'detail' || page.kind === 'check' || page.kind === 'edit-load') && <Button type="button" variant="ghost" size="sm" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>{page.kind === 'check' ? '重新核对' : '重新读取草稿'}</Button>}
        {page.kind !== 'list' && <Button asChild variant="secondary" size="sm"><a href="#/drafts">草稿列表</a></Button>}
        {page.kind !== 'new' && <Button asChild size="sm"><a href="#/drafts/new">新建 API 草稿</a></Button>}
      </>}
    />}
    {page.kind === 'invalid' && <Callout variant="error" role="alert" title="草稿地址无效，请返回草稿列表。" />}
    {page.kind === 'revoked' && <p role="status" className="text-sm text-muted-foreground">正在恢复登录身份…</p>}
    {page.kind === 'list' && <>
      {/* 列表就是页面本身：一层表面、整行可点，刷新交给浏览器。 */}
      {page.result.kind === 'loading' && <Card className="overflow-hidden p-0" role="status">
        <p className="sr-only">正在读取草稿列表…</p>
        {[0, 1, 2].map(row => <div key={row} className="flex items-center justify-between gap-4 border-b border-border/60 px-4 py-3 last:border-0">
          <div className="min-w-0 flex-1 space-y-1.5">
            <div className="h-3.5 w-40 max-w-full animate-pulse rounded bg-muted" />
            <div className="h-3 w-56 max-w-full animate-pulse rounded bg-muted" />
          </div>
          <div className="size-4 shrink-0 animate-pulse rounded bg-muted" />
        </div>)}
      </Card>}
      {page.result.kind === 'failed' && <Card className="flex-row flex-wrap items-center justify-between gap-3">
        <p role="alert" className="text-sm text-destructive">暂时无法读取草稿列表。</p>
        <Button type="button" variant="secondary" size="sm" onClick={() => void read({ ...page })}>重新读取</Button>
      </Card>}
      {page.result.kind === 'ready' && <Card className="overflow-hidden p-0">
        {page.result.value.items.length === 0
          ? <div className="px-6 py-14 text-center">
            <p className="text-sm font-medium text-foreground">{page.after ? '本页没有草稿' : '暂无草稿'}</p>
            <p className="mt-1 text-sm text-muted-foreground">{page.after ? '返回第一页继续查看。' : '新建一份草稿，保存后会出现在这里。'}</p>
            {page.after && <Button type="button" variant="secondary" size="sm" className="mt-4" onClick={() => void read({ kind: 'list', after: undefined, result: { kind: 'loading' } })}>回到第一页</Button>}
          </div>
          : <ul className="divide-y divide-border/60">{page.result.value.items.map(draft => <li key={draft.id}>
            <a href={`#/drafts/${draft.id}`} aria-label={`${draft.name} · ${draft.id}`}
              className="group flex items-center gap-3 px-4 py-3 transition-colors hover:bg-muted/50 focus-visible:bg-muted/50 focus-visible:outline-none">
              <span className="min-w-0 flex-1">
                <span className="block truncate text-sm font-medium text-foreground">{draft.name}</span>
                <span className="mt-0.5 block truncate font-mono text-xs text-muted-foreground">{draft.id}</span>
              </span>
              <RiArrowRightSLine aria-hidden="true" className="size-4 shrink-0 text-muted-foreground/60 transition-transform group-hover:translate-x-0.5" />
            </a>
          </li>)}</ul>}
        {/* 游标分页没有总页数，只提示本页条数，不虚构统计。 */}
        <div className="flex items-center justify-between gap-3 border-t border-border/60 px-4 py-2">
          <p className="text-xs text-muted-foreground">本页 {page.result.value.items.length} 条</p>
          {page.result.value.nextAfter && <Button type="button" variant="ghost" size="sm" className="-mr-2" onClick={() => { if (page.result.kind === 'ready') void read({ kind: 'list', after: page.result.value.nextAfter ?? undefined, result: { kind: 'loading' } }) }}>下一页草稿</Button>}
        </div>
      </Card>}
    </>}
    {page.kind === 'edit-load' && <div className="space-y-5">
      {page.result.kind === 'loading' && <p className="text-sm text-muted-foreground">正在读取草稿…</p>}
      {page.result.kind === 'failed' && <p role="alert" className="text-sm text-destructive">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status" className="text-sm text-muted-foreground">未找到此编号的草稿。</p>}
      {page.result.kind === 'ready' && <><Detail draft={page.result.value.draft} omitName />{publicationStatus(page.id, page.publication)}</>}
    </div>}
    {(page.kind === 'new' || page.kind === 'edit') && <form aria-labelledby="drafts-title" onSubmit={save} className="space-y-5">
      <p className="font-mono text-xs break-all text-muted-foreground">本次编号 {page.form.id}</p>
      {page.notice && <Callout variant="neutral" role="status" title={page.notice} />}
      {page.kind === 'edit' && page.phase === 'frozen' && <Button asChild variant="secondary"><a href={`#/drafts/${page.form.id}/publication`}>查看配置版本</a></Button>}
      {page.kind === 'edit' && page.phase === 'conflict' && <Card>
        <div className="space-y-4">
          <Button type="button" variant="secondary" disabled={page.latest?.kind === 'loading'} onClick={() => void read(page)}>重新读取草稿</Button>
          <div className="space-y-2">
            <h4 className="text-sm font-semibold">本地未保存输入</h4>
            <pre className="overflow-x-auto rounded-lg border border-border bg-muted/50 p-3 font-mono text-xs whitespace-pre-wrap break-all">{JSON.stringify(redactToken(payload(page.form)), null, 2)}</pre>
          </div>
          {page.latest?.kind === 'loading' && <p className="text-sm text-muted-foreground">正在读取最新内容…</p>}
          {page.latest?.kind === 'failed' && <p role="alert" className="text-sm text-destructive">暂时无法读取草稿，请重试。</p>}
          {page.latest?.kind === 'missing' && <p role="status" className="text-sm text-muted-foreground">未找到此编号的草稿。</p>}
          {page.latest?.kind === 'ready' && <div className="space-y-4">
            <div className="space-y-3">
              <h4 className="text-sm font-semibold">当前保存内容</h4>
              <Detail draft={page.latest.value.draft} />
            </div>
            <p className="text-sm text-muted-foreground">按最新内容重新编辑会丢弃本地未保存输入。</p>
            {publicationStatus(page.form.id, page.publication, true)}
            <Button type="button" variant="secondary" disabled={page.publication?.kind !== 'unpublished'} onClick={() => { if (page.latest?.kind === 'ready' && page.publication?.kind === 'unpublished') setPage(editor(page.latest.value)) }}>按最新内容重新编辑</Button>
          </div>}
        </div>
      </Card>}
      {page.kind === 'edit' && page.phase === 'missing' && <Button type="button" variant="secondary" onClick={() => void read({ kind: 'edit-load', id: page.form.id, result: { kind: 'loading' } })}>重新读取草稿</Button>}
      <fieldset disabled={page.phase !== 'editing' || externalBusy} className="space-y-5">
        <section className="space-y-3">
          <h3 className="text-sm font-semibold text-foreground">基本信息</h3>
          <div className="grid gap-4 sm:grid-cols-2">
            {textField('name', 'API 名称')}
            <div className="min-w-0 space-y-2">
              <Label htmlFor="draft-method">HTTP 方法</Label>
              <SelectNative id="draft-method" value={page.form.method ?? ''} onChange={event => edit({ method: (['GET', 'POST', 'PUT', 'PATCH', 'DELETE'] as const).find(value => value === event.target.value) })} {...described('method')}>
                <option value="">未填写</option>
                <option value="GET">GET</option><option value="POST">POST</option><option value="PUT">PUT</option>
                <option value="PATCH">PATCH</option><option value="DELETE">DELETE</option>
              </SelectNative>
              {fieldError('method')}
            </div>
            <div className="sm:col-span-2">{textField('description', '说明', true)}</div>
          </div>
        </section>
        <section className="space-y-3">
          <h3 className="text-sm font-semibold text-foreground">上游配置</h3>
          <div className="grid gap-4 sm:grid-cols-2">
            {textField('upstreamBaseUrl', '上游地址')}
            {textField('upstreamPath', '上游路径')}
            <div className="min-w-0 space-y-2">
              <Label htmlFor="draft-auth">上游认证</Label>
              <SelectNative id="draft-auth" value={page.form.upstreamAuth ?? ''} onChange={event => {
                const auth = event.target.value === 'NONE' || event.target.value === 'BEARER'
                  ? event.target.value as CreateDraft['upstreamAuth'] : undefined
                edit({
                  upstreamAuth: auth,
                  upstreamToken: undefined,
                  upstreamTokenConfigured: page.form.upstreamTokenConfigured,
                })
              }} {...described('upstreamAuth')}>
                <option value="">未填写</option><option value="NONE">NONE（无认证）</option><option value="BEARER">BEARER（上游 Token）</option>
              </SelectNative>
              {fieldError('upstreamAuth')}
              {page.form.upstreamAuth === 'BEARER' && <div className="space-y-2 sm:col-span-2">
                <Label htmlFor="draft-upstream-token">上游 Bearer Token</Label>
                <Input id="draft-upstream-token" type="password" autoComplete="new-password" value={page.form.upstreamToken ?? ''}
                  onChange={event => edit({ upstreamToken: event.target.value === '' ? undefined : event.target.value })} {...described('upstreamToken')} />
                <p className="text-xs leading-5 text-muted-foreground">
                  {page.form.upstreamTokenConfigured
                    ? '凭据已保存。留空保持现有凭据；输入新值会替换。'
                    : '只写入、不回显。留空表示尚未配置；发布前必须配置。'}
                </p>
                {fieldError('upstreamToken')}
              </div>}
            </div>
            <div className="min-w-0">{textField('timeoutSeconds', '超时（秒）')}</div>
          </div>
        </section>
        <section className="space-y-3">
          <h3 className="text-sm font-semibold text-foreground">输入字段定义</h3>
          <fieldset className="space-y-3">
            <legend className="sr-only">输入字段定义</legend>
            <p className="text-xs leading-5 text-muted-foreground">GET/DELETE 发布时支持 PATH、QUERY；POST/PUT/PATCH 支持 PATH、BODY。PATH 字段必须必填，并与上游路径中的同名完整段占位符对应。草稿可以先保存未完成定义，发布时再校验。</p>
            <label className="flex items-center gap-2 text-sm"><input type="checkbox" className="size-4 accent-primary" checked={page.form.inputFields !== null} onChange={event => edit({ inputFields: event.target.checked ? [] : null })} />填写输入字段定义</label>
            {page.form.inputFields?.map((field, index) => {
              const update = (change: Partial<InputField>) => edit({ inputFields: page.form.inputFields?.map((item, position) => position === index ? { ...item, ...change } : item) ?? [] })
              const locations: NonNullable<InputField['location']>[] = ['PATH', 'QUERY', 'BODY']
              const types: NonNullable<InputField['type']>[] = ['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT']
              return <fieldset key={index} className="space-y-3 rounded-lg border border-border p-4">
                <legend className="px-1 text-xs font-medium text-muted-foreground">字段 {index + 1}</legend>
                <div className="grid gap-3 sm:grid-cols-2">
                  <div className="min-w-0 space-y-2">
                    <Label htmlFor={`draft-location-${index}`}>位置</Label>
                    <SelectNative id={`draft-location-${index}`} value={field.location ?? ''} onChange={event => update({ location: locations.find(value => value === event.target.value) })} {...described(`inputFields[${index}].location`)}>
                      <option value="">未填写</option>{locations.map(value => <option key={value}>{value}</option>)}
                    </SelectNative>
                    {fieldError(`inputFields[${index}].location`)}
                  </div>
                  <div className="min-w-0 space-y-2">
                    <Label htmlFor={`draft-field-name-${index}`}>字段名称</Label>
                    <Input id={`draft-field-name-${index}`} value={field.name ?? ''} onChange={event => update({ name: event.target.value || undefined })} {...described(`inputFields[${index}].name`)} />
                    {fieldError(`inputFields[${index}].name`)}
                  </div>
                  <div className="min-w-0 space-y-2">
                    <Label htmlFor={`draft-type-${index}`}>类型</Label>
                    <SelectNative id={`draft-type-${index}`} value={field.type ?? ''} onChange={event => update({ type: types.find(value => value === event.target.value) })} {...described(`inputFields[${index}].type`)}>
                      <option value="">未填写</option>{types.map(value => <option key={value}>{value}</option>)}
                    </SelectNative>
                    {fieldError(`inputFields[${index}].type`)}
                  </div>
                  <div className="min-w-0 space-y-2">
                    <Label htmlFor={`draft-required-${index}`}>必填</Label>
                    <SelectNative id={`draft-required-${index}`} value={field.required === undefined ? '' : String(field.required)} onChange={event => update({ required: event.target.value === '' ? undefined : event.target.value === 'true' })} {...described(`inputFields[${index}].required`)}>
                      <option value="">未填写</option><option value="true">必填</option><option value="false">不必填</option>
                    </SelectNative>
                    {fieldError(`inputFields[${index}].required`)}
                  </div>
                </div>
                {fieldError(`inputFields[${index}]`)}
                <Button type="button" variant="ghost" className="text-destructive hover:bg-destructive/10 hover:text-destructive" onClick={() => edit({ inputFields: page.form.inputFields?.filter((_, position) => position !== index) ?? [] })}>移除字段 {index + 1}</Button>
              </fieldset>
            })}
            <Button type="button" variant="secondary" onClick={() => edit({ inputFields: [...(page.form.inputFields ?? []), {}] })}>添加输入字段</Button>{fieldError('inputFields')}
          </fieldset>
        </section>
        <section className="space-y-3">
          <h3 className="text-sm font-semibold text-foreground">调用示例</h3>
          <div className="grid gap-4">
            {textField('requestExample', '请求示例', true)}
            {textField('responseExample', '响应示例', true)}
          </div>
        </section>
        {fieldError('id')}{fieldError('$')}
        {/* 主操作常驻底部：长表单不必滚到最后才能保存，滚动时始终可点。 */}
        <div className="sticky bottom-0 z-20 -mx-4 border-t border-border/70 bg-background px-4 pt-3 pb-[calc(0.75rem+env(safe-area-inset-bottom))] md:-mx-6 md:px-6">
          <div className="flex items-center justify-end gap-3">
            {/* 页面上方的提示滚动后看不见，这里同步一行当前进度，读屏仍由上方提示播报。 */}
            {page.phase === 'submitting' && <p className="text-xs text-muted-foreground">正在保存…</p>}
            {page.phase === 'refreshing' && <p className="text-xs text-muted-foreground">正在更新页面验证信息…</p>}
            <Button type="submit" disabled={!csrf || page.phase !== 'editing' || externalBusy}>保存草稿</Button>
          </div>
        </div>
      </fieldset>
    </form>}
    {page.kind === 'check-update' && <Card className="space-y-4">
      <Callout variant="neutral" role="status" title={page.notice} />
      <div className="flex flex-wrap items-center gap-3">
        <a className="font-mono text-xs break-all text-muted-foreground underline-offset-4 hover:text-foreground hover:underline" href={`#/drafts/${page.id}/check-update`}>核对链接 · {page.id}</a>
        <Button type="button" variant="ghost" size="sm" className="-mr-2 ml-auto" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>重新核对</Button>
      </div>
      {page.input && <details className="rounded-lg border border-border px-3 py-2">
        <summary className="cursor-pointer text-sm font-medium">对照本次输入</summary>
        <pre className="mt-2 overflow-x-auto rounded-md bg-muted p-3 font-mono text-xs whitespace-pre-wrap break-all">{JSON.stringify(page.input ?? null, null, 2)}</pre>
      </details>}
      {page.result.kind === 'loading' && <p className="text-sm text-muted-foreground">正在读取草稿…</p>}
      {page.result.kind === 'failed' && <p role="alert" className="text-sm text-destructive">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status" className="text-sm text-muted-foreground">本次尚未查到此编号，请稍后重新核对。</p>}
      {page.result.kind === 'ready' && <>
        <h4 className="text-xs font-medium text-muted-foreground">当前保存内容</h4>
        <Detail draft={page.result.value.draft} />
        {publicationStatus(page.id, page.publication)}
      </>}
    </Card>}
    {(page.kind === 'detail' || page.kind === 'check') && <div className="space-y-5">
      {page.kind === 'check' && <>
          <Callout variant="neutral" role="status" title={page.notice} />
          <a className="font-mono text-xs break-all text-muted-foreground underline-offset-4 hover:text-foreground hover:underline" href={`#/drafts/check/${page.id}`}>核对链接 · {page.id}</a>
          <p className="text-sm text-muted-foreground">离开前请保留原编号。另行新建会使用新编号，不会重发此次保存。</p>
          {page.input && <details className="rounded-lg border border-border px-3 py-2">
            <summary className="cursor-pointer text-sm font-medium">对照本次输入</summary>
            <pre className="mt-2 overflow-x-auto rounded-md bg-muted p-3 font-mono text-xs whitespace-pre-wrap break-all">{JSON.stringify(page.input ? redactToken(page.input) : null, null, 2)}</pre>
          </details>}
        </>}
        {page.result.kind === 'loading' && <p className="text-sm text-muted-foreground">正在读取草稿…</p>}
        {page.result.kind === 'failed' && <p role="alert" className="text-sm text-destructive">暂时无法读取草稿，请重试。</p>}
        {page.result.kind === 'missing' && <p role="status" className="text-sm text-muted-foreground">{page.kind === 'check' ? '本次尚未查到此编号，请稍后重新核对。' : '未找到此编号的草稿。'}</p>}
        {page.result.kind === 'ready' && <>{page.kind === 'check' && <p className="text-sm text-muted-foreground">已查到此编号的草稿。</p>}<Detail draft={page.result.value} omitName={page.kind === 'detail'} /></>}
        {page.kind === 'detail' && page.result.kind === 'ready' && publicationStatus(page.id, page.publication)}
    </div>}
    {page.kind === 'publish' && <div className="space-y-5">
      <p className="font-mono text-xs break-all text-muted-foreground">来源编号 {page.id}</p>
      {page.notice && <Callout variant="neutral" role="status" title={page.notice} />}
        {!['conflict', 'needs-read'].includes(page.phase) && page.result.kind === 'loading' && <p className="text-sm text-muted-foreground">正在读取已保存内容…</p>}
        {page.result.kind === 'failed' && <p role="alert" className="text-sm text-destructive">暂时无法读取草稿，请重试。</p>}
        {page.result.kind === 'missing' && <p role="status" className="text-sm text-muted-foreground">未找到此编号的草稿。</p>}
        {page.result.kind === 'ready' && <>
          <div className="flex flex-wrap items-baseline justify-between gap-2">
            <h4 className="text-xs font-medium text-muted-foreground">已保存内容</h4>
            <p className="text-xs text-muted-foreground">来源修订 <span className="font-medium text-foreground tabular-nums">{page.result.value.revision}</span></p>
          </div>
          <Detail draft={page.result.value.draft} />
          {page.publication?.kind !== 'unpublished' && publicationStatus(page.id, page.publication)}
          {page.publication?.kind === 'unpublished' && <p className="text-sm text-muted-foreground">仅发布上述已保存配置。保存与发布不会访问上游。</p>}
        </>}
        {Object.entries(page.errors).length > 0 && <ul role="alert" className="space-y-1 rounded-md border border-destructive/25 bg-destructive/10 px-4 py-3 text-sm text-destructive">
          {Object.entries(page.errors).map(([field, message]) => <li key={field}>{field}：{message}</li>)}
        </ul>}
      {/* 发布操作按主次分组：左侧次操作，右下角以主操作“首次发布”收尾。 */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border/60 pt-3">
        <div className="flex flex-wrap gap-2">
            {page.result.kind === 'ready' && page.publication?.kind === 'unpublished' && <Button asChild variant="secondary"><a href={`#/drafts/${page.id}/edit`}>修改来源草稿</a></Button>}
            <Button type="button" variant="secondary" disabled={page.phase === 'submitting' || page.phase === 'refreshing' || (!['conflict', 'needs-read'].includes(page.phase) && page.result.kind === 'loading')} onClick={() => void read({ ...page, phase: 'checking', errors: {}, notice: '' })}>重新查看已保存内容</Button>
          </div>
        <Button type="button" disabled={!csrf || externalBusy || page.phase !== 'checking' || page.result.kind !== 'ready' || page.publication?.kind !== 'unpublished'} onClick={() => void publish()}>首次发布</Button>
      </div>
    </div>}
    {page.kind === 'publication' && <div className="space-y-5">
      {page.notice && <Callout variant="neutral" role="status" title={page.notice} />}
      {page.result.kind === 'loading' && <p role="status" className="text-sm text-muted-foreground">正在读取发布结果…</p>}
      {page.result.kind === 'failed' && <Callout variant="error" role="alert" title="暂时无法读取发布结果，请重试。" />}
      {page.result.kind === 'missing' && <Callout variant="neutral" role="status" title="未找到此编号的来源草稿。" />}
      {page.result.kind === 'unpublished' && <Callout variant="warning" role="status" title="本次尚未查到配置版本，请稍后重新核对。">
        尚未查到不等于确认失败，请先核对原来源，不要重复提交。
      </Callout>}
      {page.result.kind === 'ready' && <PublicationSummary version={page.result.value} />}
      <div className="flex flex-wrap items-center gap-2">
        {page.result.kind === 'ready' && <Button asChild><a href={`#/apis/${page.result.value.apiId}`}>查看 API 当前状态</a></Button>}
        <Button asChild variant="secondary"><a href="#/drafts">返回草稿列表</a></Button>
        <Button type="button" variant={page.result.kind === 'ready' ? 'secondary' : 'primary'} disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>重新核对发布结果</Button>
        <Button asChild variant="ghost"><a href={`#/drafts/${page.id}/publish`}>重新查看发布检查</a></Button>
      </div>
      {page.result.kind === 'ready'
        ? <PublicationDetails key={page.id} version={page.result.value} />
        : <ReceiptLink id={page.id} />}
    </div>}
  </section>
}
