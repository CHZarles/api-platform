import { useEffect, useRef, useState } from 'react'
import { AuthError, type Token } from '../../auth'
import { Button, Callout, Card } from '../../components/ui'
import { WorkingDraftEditor } from './WorkingDraftEditor'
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
  refreshManagement: () => Promise<void>
  clearNotice: () => void
  pendingCreate: PendingCreate | null
  setPendingCreate: (pending: PendingCreate | null) => void
}

type PanelState = 'loading' | 'empty' | 'ready' | 'unknown-create' | 'unknown-save' | 'failed' | 'denied' | 'recovering'
export type PendingCreate = { id: string; baseVersionNumber: number; retryReason?: 'csrf' | 'rollback' }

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

export function WorkingDraftPanel({
  address, apiId, apiStatus, versionNumber, sourceDraftId, csrf,
  isCurrentIdentity, recoverSession, reloadIdentity, refreshToken, refreshManagement, clearNotice,
  pendingCreate, setPendingCreate,
}: Props) {
  const [state, setState] = useState<PanelState>('loading')
  const [draft, setDraft] = useState<WorkingDraft | null>(null)
  const [form, setForm] = useState<WorkingConfiguration | null>(null)
  const [busy, setBusy] = useState(false)
  const [saveBlocked, setSaveBlocked] = useState(false)
  const [canCreate, setCanCreate] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const sequence = useRef(0)
  const active = useRef<AbortController | null>(null)

  function apiAllowsCreate() { return apiStatus !== 'ARCHIVED' }

  function current(started: number) {
    return sequence.current === started && window.location.hash === address && isCurrentIdentity()
  }

  function install(value: WorkingDraft, message = '', clearPending = true, allowCreate = false) {
    setDraft(value)
    setForm(copyConfiguration(value.configuration))
    setSaveBlocked(false)
    if (clearPending) setPendingCreate(null)
    setCanCreate(allowCreate)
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
      let historical = false
      if (!current(started)) return
      if (!value && versionNumber > 1) {
        value = await readSpecificSource(apiId, sourceDraftId, controller.signal)
        historical = true
        if (!current(started)) return
      }
      if (value) install(value, message, true, historical && value.state === 'FROZEN' && apiStatus !== 'ARCHIVED')
      else {
        setDraft(null)
        setForm(null)
        setPendingCreate(null)
        setCanCreate(apiStatus !== 'ARCHIVED')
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
    setPendingCreate(pending)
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
        if (activeDraft.id === pending.id) install(activeDraft, '已按原编号查到工作草稿。')
        else if (pending.retryReason) install(activeDraft,
          '本次建立请求已被拒绝或回滚；已重新读取当前共享工作草稿。没有自动再次建立。')
        else install(activeDraft,
          '发现当前共享工作草稿的编号与本次请求不同。它只证明当前存在共享来源，不能证明本次建立请求已完成；当前来源暂时只读展示，请继续核对原编号。',
          false, false)
        return
      }
      setPendingCreate(pending)
      if (pending.retryReason && pending.baseVersionNumber === versionNumber) {
        setState(draft?.state === 'FROZEN' && apiAllowsCreate() ? 'ready' : 'empty')
        setCanCreate(apiAllowsCreate())
        setNotice(pending.retryReason === 'csrf'
          ? '已只读核对原编号和基准，尚未查到活动来源。本次请求未自动重提；验证信息有效后可手动确认使用原编号重试。'
          : '服务端已确认本次未建立工作草稿。可使用原编号与基准，由你明确重试。')
      } else {
        setState('unknown-create')
        setNotice('尚未查到原请求编号或活动工作草稿。一次未查到不能证明在途请求不会提交；这里只能继续 GET 核对，不会自动再次建立。')
      }
    } catch (failure) {
      if (!current(started)) return
      if (await handleIdentityFailure(failure, started)) return
      if (!current(started)) return
      setPendingCreate(pending)
      setState('unknown-create')
      setNotice('暂时无法核对建立结果。保留原编号和基准；请稍后继续只读核对，不要重复建立。')
    } finally {
      if (current(started)) setBusy(false)
    }
  }

  async function reconcileSave(started: number, draftId: string, message = '') {
    if (!current(started)) return
    setState('unknown-save')
    setBusy(true)
    try {
      const latest = await readSpecificSource(apiId, draftId)
      if (!current(started)) return
      if (latest) install(latest, message || '保存结果未知，已重新读取同一来源的当前修订和内容。无法据此判定本次保存是否提交；请检查后再决定下一步。')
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
    if (busy || !(state === 'empty' || (state === 'ready' && canCreate)) || apiStatus === 'ARCHIVED' || !csrf || (!pendingCreate && !window.crypto?.randomUUID)
      || !isCurrentIdentity() || window.location.hash !== address) return
    if (pendingCreate && (!pendingCreate.retryReason || pendingCreate.baseVersionNumber !== versionNumber)) return
    const pending: PendingCreate = pendingCreate
      ? { id: pendingCreate.id, baseVersionNumber: pendingCreate.baseVersionNumber }
      : { id: crypto.randomUUID(), baseVersionNumber: versionNumber }
    const started = ++sequence.current
    setPendingCreate(pending)
    setCanCreate(false)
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
        setError('')
        setNotice('验证信息已过期，正在刷新验证信息并只读核对原工作来源。')
        const retry: PendingCreate = { ...pending, retryReason: 'csrf' }
        setPendingCreate(retry)
        await refreshToken()
        if (current(started)) await reconcileCreate(retry, started)
      } else if (await handleIdentityFailure(failure, started)) {
        return
      } else if (!current(started)) {
        return
      } else if (isWorkingDraftRejection(failure, 409, 'WORKING_DRAFT_BASE_CONFLICT')) {
        // An exact base-conflict rejection is definitive, unlike an unknown result.
        setPendingCreate(null)
        setState('loading')
        setNotice('API 当前版本已变化，正在重新读取管理状态和工作来源。')
        await refreshManagement()
      } else if (isWorkingDraftRejection(failure, 409, 'API_ARCHIVED')) {
        // API lifecycle state belongs to the management resource, not the draft slot.
        setPendingCreate(null)
        setState('loading')
        setNotice('API 已归档，正在重新读取管理状态和工作来源。')
        await refreshManagement()
      } else if (isWorkingDraftRejection(failure, 400, 'INVALID_REQUEST', 'VALIDATION_FAILED')
        || isWorkingDraftRejection(failure, 413, 'DRAFT_BODY_TOO_LARGE')
        || isWorkingDraftRejection(failure, 415, 'UNSUPPORTED_MEDIA_TYPE')) {
        setPendingCreate(null)
        setState(draft?.state === 'FROZEN' && apiAllowsCreate() ? 'ready' : 'empty')
        setCanCreate(apiAllowsCreate())
        setError('服务端拒绝了建立请求，请检查请求格式后重新读取。')
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_ID_EXISTS', 'WORKING_DRAFT_ID_CONFLICT')) {
        setPendingCreate(null)
        setState(draft?.state === 'FROZEN' && apiAllowsCreate() ? 'ready' : 'empty')
        setCanCreate(apiAllowsCreate())
        setError('本次建立请求与已有来源编号冲突。没有覆盖或自动换号；请重新读取当前工作草稿。')
      } else if (isWorkingDraftRejection(failure, 503, 'WORKING_DRAFT_CREATE_FAILED')) {
        setPendingCreate({ ...pending, retryReason: 'rollback' })
        setState(draft?.state === 'FROZEN' && apiAllowsCreate() ? 'ready' : 'empty')
        setCanCreate(apiAllowsCreate())
        setError('服务端已确认本次未建立工作草稿。可使用原编号与基准，由你明确重试。')
      } else {
        await reconcileCreate(pending, started)
      }
    } finally {
      if (current(started)) setBusy(false)
    }
  }

  async function save() {
    if (busy || pendingCreate || apiStatus === 'ARCHIVED' || state !== 'ready' || !draft || !form || draft.state !== 'EDITABLE' || !csrf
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
        setError('')
        setNotice('验证信息已过期，正在刷新验证信息并重新读取当前保存内容。此次不会自动重提。')
        await refreshToken()
        if (current(started)) await reconcileSave(started, originalId,
          '验证信息已刷新，已重新读取当前来源和修订。本次保存没有自动重提；请检查后再决定是否手动保存。')
      } else if (await handleIdentityFailure(failure, started)) {
        return
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_REVISION_CONFLICT')) {
        await reconcileSave(started, originalId)
        if (current(started)) setNotice('草稿已被其他管理员修改，已读取服务器最新内容。请检查后再决定是否保存。')
      } else if (isWorkingDraftRejection(failure, 409, 'DRAFT_ALREADY_PUBLISHED', 'API_ARCHIVED')) {
        await reconcileSave(started, originalId)
      } else if (isWorkingDraftRejection(failure, 400, 'INVALID_REQUEST', 'VALIDATION_FAILED')
        || isWorkingDraftRejection(failure, 413, 'DRAFT_BODY_TOO_LARGE')
        || isWorkingDraftRejection(failure, 415, 'UNSUPPORTED_MEDIA_TYPE')) {
        setError(failure instanceof AuthError ? failure.problem.message : '工作草稿内容未通过校验。')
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
    // On remount or management-context change, reconcile the original ID first.
    // Only a confirmed rejection/rollback with an obsolete base can be discarded.
    // Pending state is intentionally not a dependency: a new POST owns its own sequence.
    if (pendingCreate && (!pendingCreate.retryReason || pendingCreate.baseVersionNumber === versionNumber)) {
      void reconcileCreate(pendingCreate, ++sequence.current)
    } else void readLatest()
    return () => { sequence.current += 1; active.current?.abort() }
  }, [apiId, address, apiStatus, versionNumber, sourceDraftId])

  const editable = state === 'ready' && draft?.state === 'EDITABLE' && apiStatus !== 'ARCHIVED' && !pendingCreate
  const readOnly = state === 'ready' && draft !== null && draft.state !== 'EDITABLE'
  const csrfReady = hasValidCsrfToken(csrf)

  return <section aria-label="API 工作草稿" className="space-y-4">
    <div className="flex flex-wrap items-start justify-between gap-3 border-t border-border/60 pt-5">
      <div className="space-y-1">
        <h2 className="text-base font-semibold text-foreground">工作草稿</h2>
        <p className="text-sm text-muted-foreground">所有管理员共享当前工作来源；保存不会改变线上发布版本。</p>
      </div>
      <div className="flex flex-wrap gap-2">
        {pendingCreate && state === 'ready' && <Button type="button" variant="secondary" size="sm" disabled={busy} onClick={() => void reconcileCreate(pendingCreate, ++sequence.current)}>继续核对原编号</Button>}
        {(state === 'failed' || state === 'unknown-create' || state === 'unknown-save') &&
          <Button type="button" variant="secondary" size="sm" disabled={busy} onClick={() => {
            if (state === 'unknown-create' && pendingCreate) void reconcileCreate(pendingCreate, ++sequence.current)
            else if (state === 'unknown-save' && draft) void reconcileSave(++sequence.current, draft.id)
            else void readLatest()
          }}>{state.startsWith('unknown') ? '继续核对结果' : '重新读取'}</Button>}
        {(state === 'empty' || (state === 'ready' && canCreate)) && apiStatus !== 'ARCHIVED' &&
          <Button type="button" size="sm" disabled={busy || !csrfReady} onClick={() => void create()}>{pendingCreate ? '使用原编号重试建立' : '建立工作草稿'}</Button>}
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
        {pendingCreate && <Callout variant="warning" role="status" title="原建立请求仍待核对。">当前显示的是另一个管理员的共享来源。此来源暂时只读展示；继续核对原编号前，不会允许修改或重复建立。</Callout>}
      </Card>

      <WorkingDraftEditor form={form} editable={editable} busy={busy} onChange={setForm} />

      {readOnly && <Callout variant="neutral" role="status" title={draft.state === 'FROZEN' ? '此工作来源已发布并冻结。' : 'API 已归档，此工作来源仅供查阅。'}>
        原编号、基准、修订及保存内容保持只读；此处不会提供保存或再次发布操作。
      </Callout>}
      {editable && <div className="flex justify-end">
        <Button type="button" disabled={busy || saveBlocked || !csrfReady} onClick={() => void save()}>{busy ? '正在保存…' : '保存工作草稿'}</Button>
      </div>}
    </>}
  </section>
}
