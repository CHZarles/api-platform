import { useEffect, useRef, useState, type FormEvent } from 'react'
import { AuthError, type Token } from './auth'
import { createDraft, getDraft, getEditableDraft, updateDraft, isDraftId, listDrafts, type CreateDraft, type DraftDetail, type DraftPage, type InputField, type EditableDraftDetail } from './apiDrafts'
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
type FormValues = Omit<CreateDraft, 'timeoutSeconds' | 'inputFields'> & { timeoutSeconds: string; inputFields: InputField[] | null }
type Editor = { form: FormValues; phase: 'editing' | 'submitting' | 'refreshing' | 'conflict' | 'limit' | 'missing'; errors: Record<string, string>; notice: string }
type Page =
  | { kind: 'list'; after: string | undefined; result: Read<DraftPage> }
  | ({ kind: 'new' } & Editor)
  | { kind: 'edit-load'; id: string; result: Read<EditableDraftDetail> }
  | ({ kind: 'edit'; baseline: EditableDraftDetail; latest: Read<EditableDraftDetail> | null } & Editor)
  | { kind: 'check-update'; id: string; result: Read<EditableDraftDetail>; input: CreateDraft | null; notice: string }
  | { kind: 'detail'; id: string; result: Read<DraftDetail> }
  | { kind: 'check'; id: string; result: Read<DraftDetail>; input: CreateDraft | null; notice: string }
  | { kind: 'invalid' }
  | { kind: 'revoked' }

function route(): Page {
  const hash = window.location.hash
  if (!hash.startsWith('#/drafts')) return { kind: 'list', after: undefined, result: { kind: 'loading' } }
  if (hash === '#/drafts') return { kind: 'list', after: undefined, result: { kind: 'loading' } }
  if (hash === '#/drafts/new') return { kind: 'new', form: { id: crypto.randomUUID(), name: '', timeoutSeconds: '', inputFields: null }, phase: 'editing', errors: {}, notice: '' }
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
  return { kind: 'edit', baseline, latest: null, form: { ...baseline.draft, timeoutSeconds: baseline.draft.timeoutSeconds === undefined ? '' : String(baseline.draft.timeoutSeconds), inputFields: baseline.draft.inputFields ?? null }, phase: 'editing', errors: {}, notice: '' }
}

function Detail({ draft }: { draft: DraftDetail }) {
  const values = [
    ['编号', draft.id], ['名称', draft.name], ['状态', '草稿'], ['说明', draft.description],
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

// 管理草稿导航、首次保存、修改与只读核对，输入仅保存在当前组件内存中。
export function ApiDraftManagement({ csrf, externalBusy, recoverSession, reloadIdentity, refreshToken, clearNotice }: Props) {
  const [page, setPage] = useState<Page>(route)
  const generation = useRef(0)
  const request = useRef(0)
  const submitting = useRef(false)

  async function recover(failure: unknown, started: number, sequence: number) {
    if (generation.current !== started || request.current !== sequence) return true
    const code = failure instanceof AuthError ? failure.problem.code : ''
    if (['AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED', 'ADMIN_REQUIRED', 'PASSWORD_CHANGE_REQUIRED'].includes(code)) {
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
  async function read(target: Page) {
    if (target.kind !== 'list' && target.kind !== 'detail' && target.kind !== 'check' && target.kind !== 'edit-load' && target.kind !== 'check-update' && target.kind !== 'edit') return
    const started = generation.current
    const sequence = ++request.current
    if (target.kind === 'edit') setPage({ ...target, latest: { kind: 'loading' } })
    else setPage({ ...target, result: { kind: 'loading' } })
    try {
      if (target.kind === 'list') {
        const value = await listDrafts(target.after)
        if (generation.current === started && request.current === sequence) setPage({ ...target, result: { kind: 'ready', value } })
      } else if (target.kind === 'edit-load' || target.kind === 'check-update' || target.kind === 'edit') {
        const value = await getEditableDraft(target.kind === 'edit' ? target.form.id : target.id)
        if (generation.current !== started || request.current !== sequence) return
        if (target.kind === 'edit-load') setPage(editor(value))
        else if (target.kind === 'edit') setPage({ ...target, latest: { kind: 'ready', value } })
        else setPage({ ...target, result: { kind: 'ready', value } })
      } else {
        const value = await getDraft(target.id)
        if (generation.current === started && request.current === sequence) setPage({ ...target, result: { kind: 'ready', value } })
      }
    } catch (failure) {
      if (generation.current !== started || request.current !== sequence || await recover(failure, started, sequence)) return
      if (generation.current !== started || request.current !== sequence) return
      const result = { kind: failure instanceof AuthError && failure.problem.code === 'DRAFT_NOT_FOUND' ? 'missing' : 'failed' } as const
      if (target.kind === 'edit') setPage({ ...target, latest: result })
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
      setPage({ kind: 'detail', id: input.id, result: { kind: 'ready', value: draft } })
    } catch (failure) {
      if (generation.current !== started || request.current !== sequence || await recover(failure, started, sequence)) return
      if (generation.current !== started || request.current !== sequence) return
      const code = failure instanceof AuthError ? failure.problem.code : ''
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
          <a className="break-all" href={`#/drafts/${draft.id}`}>{draft.name} · {draft.id}</a><span> · 草稿</span>
        </li>)}</ul>
        {page.result.value.nextAfter && <Button type="button" onClick={() => { if (page.result.kind === 'ready') void read({ kind: 'list', after: page.result.value.nextAfter ?? undefined, result: { kind: 'loading' } }) }}>下一页草稿</Button>}
      </>}
    </>}
    {page.kind === 'edit-load' && <>
      <h3>读取待修改草稿</h3>
      {page.result.kind === 'loading' && <p>正在读取草稿…</p>}
      {page.result.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
      {page.result.kind === 'missing' && <p role="status">未找到此编号的草稿。</p>}
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>重新读取草稿</Button>
    </>}
    {(page.kind === 'new' || page.kind === 'edit') && <form aria-labelledby="draft-create-title" onSubmit={save} className="space-y-4">
      <h3 id="draft-create-title">{page.kind === 'edit' ? '修改 API 草稿' : '新建 API 草稿'}</h3>
      <p className="break-all">本次编号 {page.form.id}</p>
      {page.kind === 'edit' && <a href={`#/drafts/${page.form.id}`}>取消修改</a>}
      {page.notice && <p role="status">{page.notice}</p>}
      {page.kind === 'edit' && page.phase === 'conflict' && <>
        <Button type="button" disabled={page.latest?.kind === 'loading'} onClick={() => void read(page)}>重新读取草稿</Button>
        <h4>本地未保存输入</h4><pre className="whitespace-pre-wrap break-all">{JSON.stringify(payload(page.form), null, 2)}</pre>
        {page.latest?.kind === 'loading' && <p>正在读取最新内容…</p>}
        {page.latest?.kind === 'failed' && <p role="alert">暂时无法读取草稿，请重试。</p>}
        {page.latest?.kind === 'missing' && <p role="status">未找到此编号的草稿。</p>}
        {page.latest?.kind === 'ready' && <>
          <h4>当前保存内容</h4><Detail draft={page.latest.value.draft} />
          <p>按最新内容重新编辑会丢弃本地未保存输入。</p>
          <Button type="button" onClick={() => { if (page.latest?.kind === 'ready') setPage(editor(page.latest.value)) }}>按最新内容重新编辑</Button>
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
      {page.result.kind === 'ready' && <><h4>当前保存内容</h4><Detail draft={page.result.value.draft} /><a href={`#/drafts/${page.id}/edit`}>修改草稿</a></>}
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
      {page.kind === 'detail' && page.result.kind === 'ready' && <a href={`#/drafts/${page.id}/edit`}>修改草稿</a>}
      <Button type="button" disabled={page.result.kind === 'loading'} onClick={() => void read(page)}>{page.kind === 'check' ? '重新核对' : '重新读取草稿'}</Button>
    </>}
  </section>
}
