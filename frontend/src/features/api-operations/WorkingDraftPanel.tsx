import { useEffect, useRef, useState } from 'react'
import type { Token } from '../../auth'
import { Button, Callout, Card, Input, Label, SelectNative, Textarea } from '../../components/ui'
import { hasValidCsrfToken } from './api'
import {
  createWorkingDraft, getCurrentWorkingDraft, getWorkingDraft, isWorkingDraftRejection,
  saveWorkingDraft, WorkingDraftCsrfError, type WorkingConfiguration, type WorkingDraft,
} from './workingDrafts'

type Props = {
  address: string
  apiId: string
  apiStatus: 'PUBLISHED' | 'UNPUBLISHED' | 'ARCHIVED'
  versionNumber: number
  sourceDraftId: string
  csrf: Token | null
  isCurrentIdentity: () => boolean
  recoverSession: (failure: unknown) => Promise<boolean>
  reloadIdentity: () => Promise<void>
  refreshToken: () => Promise<void>
  clearNotice: () => void
}

type PanelState = 'loading' | 'empty' | 'ready' | 'unknown-create' | 'unknown-save' | 'failed' | 'denied' | 'recovering'
type PendingCreate = { id: string; baseVersionNumber: number }

function copyConfiguration(value: WorkingConfiguration): WorkingConfiguration {
  return {
    ...value,
    ...(value.inputFields === undefined ? {} : { inputFields: value.inputFields.map(field => ({ ...field })) }),
  }
}

async function readCurrentSource(apiId: string, signal?: AbortSignal) {
  try { return await getCurrentWorkingDraft(apiId, signal) }
  catch (failure) { if (isWorkingDraftRejection(failure, 404, 'WORKING_DRAFT_NOT_FOUND')) return null; throw failure }
}
async function readSpecificSource(apiId: string, draftId: string, signal?: AbortSignal) {
  try { return await getWorkingDraft(apiId, draftId, signal) }
  catch (failure) { if (isWorkingDraftRejection(failure, 404, 'WORKING_DRAFT_NOT_FOUND')) return null; throw failure }
}

function defaultInputField() {
  return { location: 'QUERY' as const, name: '', type: 'STRING' as const, required: false }
}

export function WorkingDraftPanel({
  address, apiId, apiStatus, versionNumber, sourceDraftId, csrf,
  isCurrentIdentity, recoverSession, reloadIdentity, refreshToken, clearNotice,
}: Props) {
  const [state, setState] = useState<PanelState>('loading')
  const [draft, setDraft] = useState<WorkingDraft | null>(null)
  const [form, setForm] = useState<WorkingConfiguration | null>(null)
  const [busy, setBusy] = useState(false)
  const [saveBlocked, setSaveBlocked] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [pendingCreate, setPendingCreate] = useState<PendingCreate | null>(null)
  const sequence = useRef(0)
  const active = useRef<AbortController | null>(null)

  function current(started: number) {
    return sequence.current === started && window.location.hash === address && isCurrentIdentity()
  }

  function install(value: WorkingDraft, message = '') {
    setDraft(value)
    setForm(copyConfiguration(value.configuration))
    setSaveBlocked(false)
    setPendingCreate(null)
    setState('ready')
    setNotice(message)
    setError('')
  }

  async function handleIdentityFailure(failure: unknown, started: number) {
    if (!current(started)) return true
    if (isWorkingDraftRejection(failure, 401, 'AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED')) {
      setState('recovering')
      await recoverSession(failure)
      return true
    }
    if (isWorkingDraftRejection(failure, 403, 'PASSWORD_CHANGE_REQUIRED')) {
      setState('recovering')
      await reloadIdentity()
      return true
    }
    if (isWorkingDraftRejection(failure, 403, 'ADMIN_REQUIRED')) {
      setState('denied')
      return true
    }
    return false
  }

  async function readLatest(started = ++sequence.current, message = '') {
    if (!current(started)) return
    active.current?.abort()
    const controller = new AbortController()
    active.current = controller
    setState('loading')
    setBusy(false)
    setError('')
    try {
      let value = await readCurrentSource(apiId, controller.signal)
      if (!current(started)) return
      if (!value && versionNumber > 1) {
        value = await readSpecificSource(apiId, sourceDraftId, controller.signal)
        if (!current(started)) return
      }
      if (value) install(value, message)
      else {
        setDraft(null)
        setForm(null)
        setPendingCreate(null)
        setState('empty')
        setNotice(message)
      }
    } catch (failure) {
      if (!current(started)) return
      if (await handleIdentityFailure(failure, started)) return
      setState('failed')
      setError('暂时无法读取工作草稿，请重试。')
    }
  }

  async function reconcileCreate(pending: PendingCreate, started: number) {
    if (!current(started)) return
    setState('unknown-create')
    setBusy(true)
    try {
      const requested = await readSpecificSource(apiId, pending.id)
      if (!current(started)) return
      if (requested) {
        install(requested, '已按原编号查到工作草稿。请核对当前保存内容；没有自动重复建立。')
        return
      }
      const activeDraft = await readCurrentSource(apiId)
      if (!current(started)) return
      if (activeDraft) {
        install(activeDraft, activeDraft.id === pending.id
          ? '已按原编号查到工作草稿。'
          : '发现当前共享工作草稿的编号与本次请求不同。它只证明当前存在共享来源，不能证明本次建立请求已完成；已显示服务端当前来源。')
        return
      }
      setPendingCreate(pending)
      setState('unknown-create')
      setNotice('尚未查到原请求编号或活动工作草稿。一次未查到不能证明在途请求不会提交；这里只能继续 GET 核对，不会自动再次建立。')
    } catch (failure) {
      if (!current(started)) return
      if (await handleIdentityFailure(failure, started)) return
      setPendingCreate(pending)
      setState('unknown-create')
      setNotice('暂时无法核对建立结果。保留原编号和基准；请稍后继续只读核对，不要重复建立。')
    } finally {
      if (current(started)) setBusy(false)
    }
  }

  async function reconcileSave(started: number, draftId: string) {
    if (!current(started)) return
    setState('unknown-save')
    setBusy(true)
    try {
      const latest = await readSpecificSource(apiId, draftId)
      if (!current(started)) return
      if (latest) install(latest, '保存结果未知，已重新读取同一来源的当前修订和内容。无法据此判定本次保存是否提交；请检查后再决定下一步。')
      else {
        setState('unknown-save')
        setNotice('原工作来源暂未查到。不能据此断定保存未提交；请继续只读核对，不会自动重提。')
      }
    } catch (failure) {
      if (!current(started)) return
      if (await handleIdentityFailure(failure, started)) return
      setState('unknown-save')
      setNotice('暂时无法核对保存结果。保留原来源编号，不会自动重提。')
    } finally {
      if (current(started)) setBusy(false)
    }
  }

  async function create() {
    if (busy || state !== 'empty' || apiStatus === 'ARCHIVED' || !csrf || !window.crypto?.randomUUID
      || !isCurrentIdentity() || window.location.hash !== address) return
    const pending = { id: crypto.randomUUID(), baseVersionNumber: versionNumber }
    const started = ++sequence.current
    setPendingCreate(pending)
    setBusy(true)
    setError('')
    setNotice('')
    clearNotice()
    try {
      const value = await createWorkingDraft(apiId, pending.id, pending.baseVersionNumber, csrf)
      if (!current(started)) return
      install(value, value.id === pending.id
        ? '工作草稿已建立。'
        : '已有管理员建立了共享工作草稿，已采用服务端返回的实际来源编号。')
    } catch (failure) {
      if (!current(started)) return
      if (failure instanceof WorkingDraftCsrfError
        || isWorkingDraftRejection(failure, 403, 'CSRF_TOKEN_INVALID')) {
        setState('empty')
        setError('验证信息已过期。本次没有自动重提；请重新获取验证信息后，再明确建立工作草稿。')
        await refreshToken()
      } else if (await handleIdentityFailure(failure, started)) {
        return
      } else if (isWorkingDraftRejection(failure, 409, 'WORKING_DRAFT_BASE_CONFLICT')) {
        await readLatest(started, 'API 当前版本已变化，已重新读取工作草稿状态。请按最新版本重新确认建立。')
      } else if (isWorkingDraftRejection(failure, 409, 'API_ARCHIVED')) {
        await readLatest(started, 'API 已归档；只读核对现有工作来源。')
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_ID_EXISTS', 'WORKING_DRAFT_ID_CONFLICT')) {
        setState('empty')
        setError('本次建立请求与已有来源编号冲突。没有覆盖或自动换号；请重新读取当前工作草稿。')
      } else if (isWorkingDraftRejection(failure, 503, 'WORKING_DRAFT_CREATE_FAILED')) {
        setState('empty')
        setError('服务端已确认本次未建立工作草稿。请重新读取当前状态，再由你明确发起新操作。')
      } else {
        await reconcileCreate(pending, started)
      }
    } finally {
      if (current(started)) setBusy(false)
    }
  }

  async function save() {
    if (busy || state !== 'ready' || !draft || !form || draft.state !== 'EDITABLE' || !csrf
      || !isCurrentIdentity() || window.location.hash !== address) return
    const started = ++sequence.current
    const originalId = draft.id
    const submitted = copyConfiguration(form)
    if (!/\P{White_Space}/u.test(submitted.name)) {
      setError('请填写有效的 API 名称。')
      setBusy(false)
      return
    }
    if (submitted.timeoutSeconds !== undefined && (!Number.isInteger(submitted.timeoutSeconds)
      || submitted.timeoutSeconds < 1 || submitted.timeoutSeconds > 120)) {
      setError('超时必须是 1 至 120 之间的整数。')
      setBusy(false)
      return
    }
    setBusy(true)
    setError('')
    setNotice('')
    clearNotice()
    try {
      const value = await saveWorkingDraft(draft, submitted, csrf)
      if (!current(started)) return
      install(value, '已保存工作草稿。')
    } catch (failure) {
      if (!current(started)) return
      if (failure instanceof WorkingDraftCsrfError
        || isWorkingDraftRejection(failure, 403, 'CSRF_TOKEN_INVALID')) {
        setError('验证信息已过期。本次没有自动重提；请重新获取后，再手动确认保存。')
        await refreshToken()
      } else if (await handleIdentityFailure(failure, started)) {
        return
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_REVISION_CONFLICT')) {
        await reconcileSave(started, originalId)
        if (current(started)) setNotice('草稿已被其他管理员修改，已读取服务器最新内容。请检查后再决定是否保存。')
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_ALREADY_PUBLISHED', 'API_ARCHIVED')) {
        await reconcileSave(started, originalId)
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_REVISION_LIMIT')) {
        setSaveBlocked(true)
        setError('草稿修订已达上限，无法继续保存。当前输入仍保留，但本来源不能再增加修订。')
      } else if (isWorkingDraftRejection(failure, 503, 'DRAFT_UPDATE_FAILED')) {
        setError('服务端已确认本次修改未保存。当前输入仍保留；如需再次保存，请检查后手动确认。')
      } else {
        await reconcileSave(started, originalId)
      }
    } finally {
      if (current(started)) setBusy(false)
    }
  }

  useEffect(() => {
    void readLatest()
    return () => { sequence.current += 1; active.current?.abort() }
  }, [apiId, address, apiStatus, versionNumber, sourceDraftId])

  function updateField<K extends keyof WorkingConfiguration>(key: K, value: WorkingConfiguration[K]) {
    setForm(currentForm => currentForm ? { ...currentForm, [key]: value } : currentForm)
  }
  function updateInput(index: number, patch: Record<string, unknown>) {
    if (!form) return
    const fields = (form.inputFields ?? []).map((field, position) => position === index ? { ...field, ...patch } : field)
    updateField('inputFields', fields)
  }
  function removeInput(index: number) {
    if (!form) return
    updateField('inputFields', (form.inputFields ?? []).filter((_, position) => position !== index))
  }
  function addInput() {
    if (!form) return
    updateField('inputFields', [...(form.inputFields ?? []), defaultInputField()])
  }

  const editable = state === 'ready' && draft?.state === 'EDITABLE' && apiStatus !== 'ARCHIVED'
  const readOnly = state === 'ready' && draft !== null && draft.state !== 'EDITABLE'
  const csrfReady = hasValidCsrfToken(csrf)

  return <section aria-label="API 工作草稿" className="space-y-4">
    <div className="flex flex-wrap items-start justify-between gap-3 border-t border-border/60 pt-5">
      <div className="space-y-1">
        <h2 className="text-base font-semibold text-foreground">工作草稿</h2>
        <p className="text-sm text-muted-foreground">所有管理员共享当前工作来源；保存不会改变线上发布版本。</p>
      </div>
      <div className="flex flex-wrap gap-2">
        {(state === 'failed' || state === 'unknown-create' || state === 'unknown-save') &&
          <Button type="button" variant="secondary" size="sm" disabled={busy} onClick={() => {
            if (state === 'unknown-create' && pendingCreate) void reconcileCreate(pendingCreate, ++sequence.current)
            else if (state === 'unknown-save' && draft) void reconcileSave(++sequence.current, draft.id)
            else void readLatest()
          }}>{state.startsWith('unknown') ? '继续核对结果' : '重新读取'}</Button>}
        {state === 'empty' && apiStatus !== 'ARCHIVED' &&
          <Button type="button" size="sm" disabled={busy || !csrfReady} onClick={() => void create()}>建立工作草稿</Button>}
      </div>
    </div>

    {state === 'loading' && <p role="status" className="text-sm text-muted-foreground">正在读取工作草稿…</p>}
    {state === 'recovering' && <p role="status" className="text-sm text-muted-foreground">正在恢复管理员会话…</p>}
    {state === 'denied' && <Callout variant="error" role="alert" title="当前账号不能管理工作草稿。" />}
    {state === 'failed' && <Callout variant="error" role="alert" title={error || '暂时无法读取工作草稿。'} />}
    {state === 'empty' && <Card className="space-y-2">
      <p className="text-sm font-medium">当前没有活动工作草稿</p>
      <p className="text-sm text-muted-foreground">{apiStatus === 'ARCHIVED'
        ? '此 API 已归档。没有可读取的工作来源；归档后不能建立或修改工作草稿。'
        : '可以从当前发布版本建立一个共享工作草稿。建立和保存均不会改变线上配置。'}</p>
      {error && <Callout variant="warning" role="status" title={error} />}
      {notice && <Callout variant="neutral" role="status" title={notice} />}
      {!csrfReady && apiStatus !== 'ARCHIVED' && <Button type="button" variant="secondary" size="sm" onClick={() => void refreshToken()}>重新获取验证信息</Button>}
    </Card>}
    {(state === 'unknown-create' || state === 'unknown-save') && <Callout variant="warning" role="status"
      title={state === 'unknown-create' ? '工作草稿建立结果未知' : '工作草稿保存结果未知'}>
      {notice || '只读核对中；不会自动重复提交。'}
    </Callout>}

    {state === 'ready' && draft && form && <>
      <Card className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-sm font-semibold">{draft.state === 'EDITABLE' ? '可编辑' : draft.state === 'FROZEN' ? '已冻结' : '只读'}</span>
            <span className="rounded-md bg-muted px-2 py-1 font-mono text-xs">{draft.state}</span>
          </div>
          <span className="text-xs tabular-nums text-muted-foreground">基准 V{draft.baseVersionNumber} · 修订 {draft.revision}</span>
        </div>
        <dl className="grid gap-2 text-xs sm:grid-cols-2">
          <div className="min-w-0"><dt className="text-muted-foreground">工作来源编号</dt><dd className="break-all font-mono text-foreground">{draft.id}</dd></div>
          <div className="min-w-0"><dt className="text-muted-foreground">所属 API</dt><dd className="break-all font-mono text-foreground">{draft.apiId}</dd></div>
        </dl>
        {notice && <Callout variant="neutral" role="status" title={notice} />}
        {error && <Callout variant="error" role="alert" title={error} />}
      </Card>

      <Card className="space-y-4">
        <div className="space-y-1">
          <h3 className="text-sm font-semibold">基本信息</h3>
          <p className="text-xs text-muted-foreground">修改内容只会保存到工作草稿，不会发布新版本。</p>
        </div>
        <div className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="working-name">API 名称</Label>
            <Input id="working-name" value={form.name} disabled={!editable || busy} onChange={event => updateField('name', event.target.value)} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-description">说明</Label>
            <Input id="working-description" value={form.description ?? ''} disabled={!editable || busy} onChange={event => updateField('description', event.target.value || undefined)} />
          </div>
        </div>
        <div className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="working-method">HTTP 方法</Label>
            <SelectNative id="working-method" value={form.method ?? ''} disabled={!editable || busy} onChange={event => updateField('method', event.target.value === 'GET' ? 'GET' : undefined)}>
              <option value="">未填写</option><option value="GET">GET</option>
            </SelectNative>
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-auth">上游认证</Label>
            <SelectNative id="working-auth" value={form.upstreamAuth ?? ''} disabled={!editable || busy} onChange={event => updateField('upstreamAuth', event.target.value === 'NONE' ? 'NONE' : undefined)}>
              <option value="">未填写</option><option value="NONE">NONE</option>
            </SelectNative>
          </div>
        </div>
      </Card>

      <Card className="space-y-4">
        <h3 className="text-sm font-semibold">上游配置</h3>
        <div className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="working-upstream">上游地址</Label>
            <Input id="working-upstream" value={form.upstreamBaseUrl ?? ''} disabled={!editable || busy} onChange={event => updateField('upstreamBaseUrl', event.target.value || undefined)} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-path">上游路径</Label>
            <Input id="working-path" value={form.upstreamPath ?? ''} disabled={!editable || busy} onChange={event => updateField('upstreamPath', event.target.value || undefined)} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-timeout">超时（秒）</Label>
            <Input id="working-timeout" type="number" min={1} max={120} step={1} inputMode="numeric" value={form.timeoutSeconds === undefined ? '' : String(form.timeoutSeconds)} disabled={!editable || busy}
              onChange={event => updateField('timeoutSeconds', event.target.value === '' ? undefined : Number(event.target.value))} />
          </div>
        </div>
      </Card>

      <Card className="space-y-4">
        <div className="flex items-center justify-between gap-3">
          <div><h3 className="text-sm font-semibold">输入字段定义</h3><p className="text-xs text-muted-foreground">保留字段顺序、空数组和未定义三种状态。</p></div>
          {editable && <Button type="button" size="sm" variant="secondary" disabled={busy} onClick={addInput}>添加字段</Button>}
        </div>
        {form.inputFields === undefined ? <p className="rounded-lg border border-dashed border-border p-3 text-sm text-muted-foreground">未定义（保存时保持省略）</p>
          : form.inputFields.length === 0 ? <p className="rounded-lg border border-dashed border-border p-3 text-sm text-muted-foreground">空数组（0 项）</p>
            : <ol className="space-y-3">{form.inputFields.map((field, index) => <li key={index} className="space-y-3 rounded-lg border border-border p-3">
              <div className="flex items-center justify-between"><span className="text-xs font-medium text-muted-foreground">字段 {index + 1}</span>
                {editable && <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => removeInput(index)}>移除</Button>}</div>
              <div className="grid gap-3 sm:grid-cols-2">
                <div className="space-y-1"><Label htmlFor={'working-field-location-' + index}>位置</Label>
                  <SelectNative id={'working-field-location-' + index} value={field.location ?? ''} disabled={!editable || busy} onChange={event => updateInput(index, { location: event.target.value || undefined })}>
                    <option value="">未填写</option><option value="PATH">PATH</option><option value="QUERY">QUERY</option><option value="BODY">BODY</option>
                  </SelectNative></div>
                <div className="space-y-1"><Label htmlFor={'working-field-name-' + index}>字段名称</Label>
                  <Input id={'working-field-name-' + index} value={field.name ?? ''} disabled={!editable || busy} onChange={event => updateInput(index, { name: event.target.value || undefined })} /></div>
                <div className="space-y-1"><Label htmlFor={'working-field-type-' + index}>类型</Label>
                  <SelectNative id={'working-field-type-' + index} value={field.type ?? ''} disabled={!editable || busy} onChange={event => updateInput(index, { type: event.target.value || undefined })}>
                    <option value="">未填写</option>{['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT'].map(type => <option key={type} value={type}>{type}</option>)}
                  </SelectNative></div>
                <div className="space-y-1"><Label htmlFor={'working-field-required-' + index}>必填</Label>
                  <SelectNative id={'working-field-required-' + index} value={field.required === undefined ? '' : String(field.required)} disabled={!editable || busy}
                    onChange={event => updateInput(index, { required: event.target.value === '' ? undefined : event.target.value === 'true' })}>
                    <option value="">未填写</option><option value="true">是</option><option value="false">否</option>
                  </SelectNative></div>
              </div>
            </li>)}</ol>}
        {editable && form.inputFields === undefined && <Button type="button" size="sm" variant="secondary" disabled={busy} onClick={addInput}>添加第一个字段</Button>}
      </Card>

      <Card className="space-y-4">
        <h3 className="text-sm font-semibold">调用示例</h3>
        <div className="space-y-1.5">
          <Label htmlFor="working-request-example">请求示例（原文保存）</Label>
          <Textarea id="working-request-example" rows={4} value={form.requestExample ?? ''} disabled={!editable || busy}
            onChange={event => updateField('requestExample', event.target.value || undefined)} />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="working-response-example">响应示例（原文保存）</Label>
          <Textarea id="working-response-example" rows={4} value={form.responseExample ?? ''} disabled={!editable || busy}
            onChange={event => updateField('responseExample', event.target.value || undefined)} />
        </div>
      </Card>

      {readOnly && <Callout variant="neutral" role="status" title={draft.state === 'FROZEN' ? '此工作来源已发布并冻结。' : 'API 已归档，此工作来源仅供查阅。'}>
        原编号、基准、修订及保存内容保持只读；此处不会提供保存或再次发布操作。
      </Callout>}
      {editable && <div className="flex justify-end">
        <Button type="button" disabled={busy || saveBlocked || !csrfReady} onClick={() => void save()}>{busy ? '正在保存…' : '保存工作草稿'}</Button>
      </div>}
    </>}
  </section>
}
