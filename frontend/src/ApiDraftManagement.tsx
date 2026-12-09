import { useEffect, useRef, useState, type FormEvent } from 'react'
import { AuthError, type Token } from './auth'
import { createDraft, getDraft, getEditableDraft, updateDraft, getPublication, publishDraft, isDraftId, listDrafts, type CreateDraft, type DraftDetail, type DraftPage, type InputField, type EditableDraftDetail, type PublishedVersion } from './apiDrafts'
import { Button } from './components/ui/button'
import { Input } from './components/ui/input'

type Props = {
  csrf: Token | null
  externalBusy: boolean
  recoverSession: (failure: unknown) => Promise<boolean>
  reloadIdentity: () => Promise<void>
  refreshToken: () => Promise<void>
  clearNotice: () => void
}
type Read<T> = { kind: 'loading' } | { kind: 'ready'; value: T } | { kind: 'failed' } | { kind: 'missing' }
type PublicationRead = Read<PublishedVersion> | { kind: 'unpublished' }
type FormValues = Omit<CreateDraft, 'timeoutSeconds' | 'inputFields'> & { timeoutSeconds: string; inputFields: InputField[] | null }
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
    ...(form.timeoutSeconds !== '' ? { timeoutSeconds: Number(form.timeoutSeconds) } : {}),
    ...(form.requestExample ? { requestExample: form.requestExample } : {}),
    ...(form.responseExample ? { responseExample: form.responseExample } : {}),
  }
}

// 以完整已读基线初始化编辑，未保存输入只存在当前页面内存。
function editor(baseline: EditableDraftDetail): Page {
  return { kind: 'edit', baseline, latest: null, publication: { kind: 'unpublished' }, form: { ...baseline.draft, timeoutSeconds: baseline.draft.timeoutSeconds === undefined ? '' : String(baseline.draft.timeoutSeconds), inputFields: baseline.draft.inputFields ?? null }, phase: 'editing', errors: {}, notice: '' }
}

function Detail({ draft, version = false }: { draft: DraftDetail; version?: boolean }) {
  const values = [
    ...(!version ? [['编号', draft.id], ['状态', '来源草稿']] : []), ['名称', draft.name], ['说明', draft.description],
    ['HTTP 方法', draft.method], ['上游地址', draft.upstreamBaseUrl], ['上游路径', draft.upstreamPath],
    ['上游认证', draft.upstreamAuth], ['超时（秒）', draft.timeoutSeconds],
    ['请求示例', draft.requestExample], ['响应示例', draft.responseExample],
  ]
  return <div className="space-y-4">
    <dl className="space-y-3">{values.map(([label, value]) => <div key={label}>
      <dt className="text-sm font-medium">{label}</dt><dd className="whitespace-pre-wrap break-all">{value ?? '未填写'}</dd>
    </div>)}</dl>
    <h3 className="font-medium">输入字段定义</h3>
    {draft.inputFields === undefined ? <p>未填写</p> : draft.inputFields.length === 0 ? <p>空定义（0 项）</p> : <ol className="space-y-3">{draft.inputFields.map((field, index) =>
      <li key={index}><h4>字段 {index + 1}</h4><dl>
        <div><dt>位置</dt><dd>{field.location ?? '未填写'}</dd></div>
        <div><dt>字段名称</dt><dd className="whitespace-pre-wrap break-all">{field.name ?? '未填写'}</dd></div>
        <div><dt>类型</dt><dd>{field.type ?? '未填写'}</dd></div>
        <div><dt>必填</dt><dd>{field.required === undefined ? '未填写' : String(field.required)}</dd></div>
      </dl></li>)}</ol>}
  </div>
}

// 只展示服务端确认的版本及超时来源，不推测是哪次点击形成了版本。
function Publication({ version }: { version: PublishedVersion }) {
  return <>
    <p role="status">此来源已有配置版本 1</p>
    <dl><dt>来源编号</dt><dd className="break-all">{version.sourceDraftId}</dd><dt>来源修订</dt><dd>{version.sourceRevision}</dd>
      <dt>API 编号</dt><dd className="break-all">{version.apiId}</dd><dt>版本号</dt><dd>{version.versionNumber}</dd>
      <dt>生效超时</dt><dd>{version.configuration.timeoutSeconds} 秒（{version.configuration.timeoutDefaulted ? '默认值' : '显式配置'}）</dd></dl>
    <h4>生效配置</h4><Detail draft={{ ...version.configuration, id: version.sourceDraftId, status: 'DRAFT' }} version />
  </>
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
      const draft = original.kind === 'edit' ? (await updateDraft(id, { ...content, revision: original.baseline.revision }, csrf)).draft : await createDraft(input, csrf)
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
        const check: Page = original.kind === 'edit'
          ? { kind: 'check-update', id: input.id, input, result: { kind: 'loading' }, notice: '暂时无法确认此次修改。以下仅为当前保存内容，不能据此判定此次请求结果。' }
          : { kind: 'check', id: input.id, input, result: { kind: 'loading' }, notice: code === 'DRAFT_ID_EXISTS' ? '编号已存在，本次未新建。请按编号核对。' : '暂时无法确认此次保存，请按编号核对。' }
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
    if (!publication || publication.kind === 'loading') return <p role="status">正在读取发布状态…</p>
    if (publication.kind === 'ready') return <><p role="status">此来源已有配置版本 1</p><a href={`#/drafts/${id}/publication`}>查看配置版本</a></>
    if (publication.kind === 'failed') return <p role="alert">暂时无法读取发布结果，请重新读取。当前来源只读。</p>
    if (publication.kind === 'missing') return <p role="status">未找到此编号的来源草稿。</p>
    return <>{!editing && <a href={`#/drafts/${id}/edit`}>修改草稿</a>}<a href={`#/drafts/${id}/publish`}>首次发布检查</a></>
  }

  function fieldError(field: string) {
    return (page.kind === 'new' || page.kind === 'edit') && page.errors[field] ? <p id={`draft-error-${field}`} className="text-sm text-destructive">{page.errors[field]}</p> : null
  }

  function described(field: string) {
    return { 'aria-invalid': (page.kind === 'new' || page.kind === 'edit') && !!page.errors[field], 'aria-describedby': (page.kind === 'new' || page.kind === 'edit') && page.errors[field] ? `draft-error-${field}` : undefined }
  }

  function textField(field: 'name' | 'description' | 'upstreamBaseUrl' | 'upstreamPath' | 'timeoutSeconds' | 'requestExample' | 'responseExample', label: string, multiline = false) {
    if (page.kind !== 'new' && page.kind !== 'edit') return null
    const props = { id: `draft-${field}`, value: page.form[field] ?? '', onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) => edit({ [field]: event.target.value }), ...described(field) }
    return <div className="space-y-2"><label htmlFor={props.id}>{label}</label>
      {multiline ? <textarea {...props} rows={4} className="w-full rounded-md border border-input p-2" /> : <Input {...props} />}{fieldError(field)}</div>
  }

  return <section aria-labelledby="drafts-title" className="space-y-4 border-t border-input pt-5">
    <h2 id="drafts-title" className="text-lg font-semibold">API 草稿</h2>
    <nav aria-label="草稿导航" className="flex gap-4"><a href="#/drafts">草稿列表</a><a href="#/drafts/new">新建 API 草稿</a></nav>
    {page.kind === 'invalid' && <p role="alert">草稿地址无效，请返回草稿列表。</p>}
    {page.kind === 'revoked' && <p role="status">正在恢复登录身份…</p>}
    {page.kind === 'list' && <>
      <h3>草稿列表</h3>
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read({ ...page, after: undefined })}>刷新草稿列表</Button>
      {page.result.kind === 'loading' && <p>正在读取草稿列表…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取草稿列表，请重试。</p>}
      {page.result.kind === 'ready' && <>
        {page.result.value.items.length === 0 && <p>{page.after ? '本页没有草稿。' : '暂无草稿'}</p>}
        <ul className="space-y-3">{page.result.value.items.map(draft => <li key={draft.id}>
          <a className="break-all" href={`#/drafts/${draft.id}`}>{draft.name} · {draft.id}</a><span> · 来源草稿</span>
        </li>)}</ul>
        {page.result.value.nextAfter && <Button type="button" onClick={() => { if (page.result.kind === 'ready') void read({ kind: 'list', after: page.result.value.nextAfter ?? undefined, result: { kind: 'loading' } }) }}>下一页草稿</Button>}
      </>}
    </>}
    {page.kind === 'edit-load' && <>
      <h3>读取待修改草稿</h3>
      {page.result.kind === 'loading' && <p>正在读取草稿…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status">未找到此编号的草稿。</p>}
      {page.result.kind === 'ready' && <><Detail draft={page.result.value.draft} />{publicationStatus(page.id, page.publication)}</>}
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>重新读取草稿</Button>
    </>}
    {(page.kind === 'new' || page.kind === 'edit') && <form aria-labelledby="draft-create-title" onSubmit={save} className="space-y-4">
      <h3 id="draft-create-title">{page.kind === 'edit' ? '修改 API 草稿' : '新建 API 草稿'}</h3>
      <p className="break-all">本次编号 {page.form.id}</p>
      {page.kind === 'edit' && <a href={`#/drafts/${page.form.id}`}>取消修改</a>}
      {page.notice && <p role="status">{page.notice}</p>}
      {page.kind === 'edit' && page.phase === 'frozen' && <a href={`#/drafts/${page.form.id}/publication`}>查看配置版本</a>}
      {page.kind === 'edit' && page.phase === 'conflict' && <>
        <Button type="button" disabled={page.latest?.kind === 'loading'} onClick={() => void read(page)}>重新读取草稿</Button>
        <h4>本地未保存输入</h4><pre className="whitespace-pre-wrap break-all">{JSON.stringify(payload(page.form), null, 2)}</pre>
        {page.latest?.kind === 'loading' && <p>正在读取最新内容…</p>}
        {page.latest?.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
        {page.latest?.kind === 'missing' && <p role="status">未找到此编号的草稿。</p>}
        {page.latest?.kind === 'ready' && <>
          <h4>当前保存内容</h4><Detail draft={page.latest.value.draft} />
          <p>按最新内容重新编辑会丢弃本地未保存输入。</p>
          {publicationStatus(page.form.id, page.publication, true)}
          <Button type="button" disabled={page.publication?.kind !== 'unpublished'} onClick={() => { if (page.latest?.kind === 'ready' && page.publication?.kind === 'unpublished') setPage(editor(page.latest.value)) }}>按最新内容重新编辑</Button>
        </>}
      </>}
      {page.kind === 'edit' && page.phase === 'missing' && <Button type="button" onClick={() => void read({ kind: 'edit-load', id: page.form.id, result: { kind: 'loading' } })}>重新读取草稿</Button>}
      <fieldset disabled={page.phase !== 'editing' || externalBusy} className="space-y-4">
        {textField('name', 'API 名称')}{textField('description', '说明', true)}
        <div><label htmlFor="draft-method">HTTP 方法</label><select id="draft-method" value={page.form.method ?? ''} onChange={event => edit({ method: event.target.value === 'GET' ? 'GET' : undefined })} {...described('method')}><option value="">未填写</option><option value="GET">GET</option></select>{fieldError('method')}</div>
        {textField('upstreamBaseUrl', '上游地址')}{textField('upstreamPath', '上游路径')}
        <fieldset className="space-y-3"><legend>输入字段定义</legend>
          <label><input type="checkbox" checked={page.form.inputFields !== null} onChange={event => edit({ inputFields: event.target.checked ? [] : null })} />填写输入字段定义</label>
          {page.form.inputFields?.map((field, index) => {
            const update = (change: Partial<InputField>) => edit({ inputFields: page.form.inputFields?.map((item, position) => position === index ? { ...item, ...change } : item) ?? [] })
            const locations: NonNullable<InputField['location']>[] = ['PATH', 'QUERY', 'BODY']
            const types: NonNullable<InputField['type']>[] = ['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT']
            return <fieldset key={index} className="space-y-2 rounded border border-input p-3"><legend>字段 {index + 1}</legend>
              <label htmlFor={`draft-location-${index}`}>位置</label><select id={`draft-location-${index}`} value={field.location ?? ''} onChange={event => update({ location: locations.find(value => value === event.target.value) })} {...described(`inputFields[${index}].location`)}><option value="">未填写</option>{locations.map(value => <option key={value}>{value}</option>)}</select>{fieldError(`inputFields[${index}].location`)}
              <label htmlFor={`draft-field-name-${index}`}>字段名称</label><Input id={`draft-field-name-${index}`} value={field.name ?? ''} onChange={event => update({ name: event.target.value || undefined })} {...described(`inputFields[${index}].name`)} />{fieldError(`inputFields[${index}].name`)}
              <label htmlFor={`draft-type-${index}`}>类型</label><select id={`draft-type-${index}`} value={field.type ?? ''} onChange={event => update({ type: types.find(value => value === event.target.value) })} {...described(`inputFields[${index}].type`)}><option value="">未填写</option>{types.map(value => <option key={value}>{value}</option>)}</select>{fieldError(`inputFields[${index}].type`)}
              <label htmlFor={`draft-required-${index}`}>必填</label><select id={`draft-required-${index}`} value={field.required === undefined ? '' : String(field.required)} onChange={event => update({ required: event.target.value === '' ? undefined : event.target.value === 'true' })} {...described(`inputFields[${index}].required`)}><option value="">未填写</option><option value="true">必填</option><option value="false">不必填</option></select>{fieldError(`inputFields[${index}].required`)}
              {fieldError(`inputFields[${index}]`)}<Button type="button" onClick={() => edit({ inputFields: page.form.inputFields?.filter((_, position) => position !== index) ?? [] })}>移除字段 {index + 1}</Button>
            </fieldset>
          })}
          <Button type="button" onClick={() => edit({ inputFields: [...(page.form.inputFields ?? []), {}] })}>添加输入字段</Button>{fieldError('inputFields')}
        </fieldset>
        <div><label htmlFor="draft-auth">上游认证</label><select id="draft-auth" value={page.form.upstreamAuth ?? ''} onChange={event => edit({ upstreamAuth: event.target.value === 'NONE' ? 'NONE' : undefined })} {...described('upstreamAuth')}><option value="">未填写</option><option value="NONE">NONE（无认证）</option></select>{fieldError('upstreamAuth')}</div>
        {textField('timeoutSeconds', '超时（秒）')}{textField('requestExample', '请求示例', true)}{textField('responseExample', '响应示例', true)}
        {fieldError('id')}{fieldError('$')}
        <Button type="submit" disabled={!csrf || page.phase !== 'editing' || externalBusy}>保存草稿</Button>
      </fieldset>
    </form>}
    {page.kind === 'check-update' && <>
      <h3>核对修改结果</h3><p role="status">{page.notice}</p>
      <a className="break-all" href={`#/drafts/${page.id}/check-update`}>核对链接 · {page.id}</a>
      {page.input && <details><summary>对照本次输入</summary><pre className="whitespace-pre-wrap break-all">{JSON.stringify(page.input, null, 2)}</pre></details>}
      {page.result.kind === 'loading' && <p>正在读取草稿…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status">本次尚未查到此编号，请稍后重新核对。</p>}
      {page.result.kind === 'ready' && <><h4>当前保存内容</h4><Detail draft={page.result.value.draft} />{publicationStatus(page.id, page.publication)}</>}
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>重新核对</Button>
    </>}
    {(page.kind === 'detail' || page.kind === 'check') && <>
      <h3>{page.kind === 'detail' ? '草稿详情' : '核对草稿'}</h3>
      {page.kind === 'check' && <>
        <p role="status">{page.notice}</p><a className="break-all" href={`#/drafts/check/${page.id}`}>核对链接 · {page.id}</a>
        <p>离开前请保留原编号。另行新建会使用新编号，不会重发此次保存。</p>
        {page.input && <details><summary>对照本次输入</summary><pre className="whitespace-pre-wrap break-all">{JSON.stringify(page.input, null, 2)}</pre></details>}
      </>}
      {page.result.kind === 'loading' && <p>正在读取草稿…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status">{page.kind === 'check' ? '本次尚未查到此编号，请稍后重新核对。' : '未找到此编号的草稿。'}</p>}
      {page.result.kind === 'ready' && <>{page.kind === 'check' && <p>已查到此编号的草稿。</p>}<Detail draft={page.result.value} /></>}
      {page.kind === 'detail' && page.result.kind === 'ready' && publicationStatus(page.id, page.publication)}
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>{page.kind === 'check' ? '重新核对' : '重新读取草稿'}</Button>
    </>}
    {page.kind === 'publish' && <>
      <h3>首次发布检查</h3><p className="break-all">来源编号 {page.id}</p>
      {page.notice && <p role="status">{page.notice}</p>}
      {!['conflict', 'needs-read'].includes(page.phase) && page.result.kind === 'loading' && <p>正在读取已保存内容…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status">未找到此编号的草稿。</p>}
      {page.result.kind === 'ready' && <><p>来源修订 {page.result.value.revision}</p><h4>已保存内容</h4><Detail draft={page.result.value.draft} />
        {page.publication?.kind !== 'unpublished' && publicationStatus(page.id, page.publication)}
        {page.publication?.kind === 'unpublished' && <><p>仅发布上述已保存配置。保存与发布不会访问上游。</p><a href={`#/drafts/${page.id}/edit`}>修改来源草稿</a></>}
      </>}
      {Object.entries(page.errors).length > 0 && <ul role="alert">{Object.entries(page.errors).map(([field, message]) => <li key={field}>{field}：{message}</li>)}</ul>}
      <Button type="button" disabled={!csrf || externalBusy || page.phase !== 'checking' || page.result.kind !== 'ready' || page.publication?.kind !== 'unpublished'} onClick={() => void publish()}>首次发布</Button>
      <Button type="button" disabled={page.phase === 'submitting' || page.phase === 'refreshing' || (!['conflict', 'needs-read'].includes(page.phase) && page.result.kind === 'loading')} onClick={() => void read({ ...page, phase: 'checking', errors: {}, notice: '' })}>重新查看已保存内容</Button>
    </>}
    {page.kind === 'publication' && <>
      <h3>配置版本</h3>{page.notice && <p role="status">{page.notice}</p>}
      <a className="break-all" href={`#/drafts/${page.id}/publication`}>发布结果核对链接 · {page.id}</a>
      {page.result.kind === 'loading' && <p>正在读取发布结果…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取发布结果，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status">未找到此编号的来源草稿。</p>}
      {page.result.kind === 'unpublished' && <p role="status">本次尚未查到配置版本，请稍后重新核对。</p>}
      {page.result.kind === 'ready' && <Publication version={page.result.value} />}
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>重新核对发布结果</Button>
      <a href={`#/drafts/${page.id}/publish`}>重新查看发布检查</a>
    </>}
  </section>
}
