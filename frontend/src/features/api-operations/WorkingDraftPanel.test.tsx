import { useState } from 'react'
import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import { WorkingDraftPanel, type PendingCreate } from './WorkingDraftPanel'
import { WorkingDraftRejection, WorkingDraftWriteError, type WorkingDraft } from './workingDrafts'

const mocks = vi.hoisted(() => ({
  create: vi.fn(), current: vi.fn(), specific: vi.fn(), save: vi.fn(),
}))
vi.mock('./workingDrafts', async importOriginal => {
  const actual = await importOriginal<typeof import('./workingDrafts')>()
  return {
    ...actual,
    createWorkingDraft: mocks.create,
    getCurrentWorkingDraft: mocks.current,
    getWorkingDraft: mocks.specific,
    saveWorkingDraft: mocks.save,
  }
})

const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const draftId = 'c7553ff1-950a-4649-88f9-c6ca58352157'
const address = '#/apis/' + apiId
const csrf = { headerName: 'X-CSRF-TOKEN', token: 'fixture-csrf' }
const baseConfig = {
  name: '库存查询', method: 'GET' as const, upstreamAuth: 'NONE' as const,
  inputFields: [{ location: 'QUERY' as const, name: 'includeZero', type: 'BOOLEAN' as const, required: false }],
  requestExample: '{ "原文": "保留" }',
}
const source: WorkingDraft = {
  id: draftId, apiId, baseVersionNumber: 1, revision: 0, state: 'EDITABLE', configuration: baseConfig,
}
const props = {
  address, apiId, apiStatus: 'PUBLISHED' as 'PUBLISHED' | 'UNPUBLISHED' | 'ARCHIVED', versionNumber: 1, sourceDraftId: draftId, csrf,
  isCurrentIdentity: () => true, recoverSession: vi.fn(async () => true),
  reloadIdentity: vi.fn(async () => {}), refreshToken: vi.fn(async () => {}), refreshManagement: vi.fn(async () => {}), clearNotice: vi.fn(),
}
function mount(overrides: Partial<typeof props> = {}) {
  window.history.replaceState(null, '', '/' + address)
  function Harness() {
    const [pendingCreate, setPendingCreate] = useState<PendingCreate | null>(null)
    return <WorkingDraftPanel {...props} {...overrides} pendingCreate={pendingCreate} setPendingCreate={setPendingCreate} />
  }
  return render(<Harness />)
}
afterEach(() => {
  cleanup()
  vi.clearAllMocks()
  window.history.replaceState(null, '', '/')
})

test('reads and edits one shared source, then saves the exact observed revision', async () => {
  mocks.current.mockResolvedValue(source)
  mocks.save.mockImplementation(async (savedDraft: WorkingDraft, config: unknown) => ({
    ...source, revision: savedDraft.revision + 1, configuration: config,
  }))
  mount()
  await screen.findByText('EDITABLE')
  const user = userEvent.setup()
  await user.clear(screen.getByLabelText('API 名称'))
  await user.type(screen.getByLabelText('API 名称'), '库存查询（新版）')
  await user.click(screen.getByRole('button', { name: '保存工作草稿' }))
  await screen.findByText('已保存工作草稿。')
  expect(mocks.save).toHaveBeenCalledTimes(1)
  expect(mocks.save.mock.calls[0][0]).toMatchObject({ apiId, id: draftId, revision: 0 })
  expect(mocks.save.mock.calls[0][1]).toMatchObject({ name: '库存查询（新版）' })
})

test('creates a source using the current version and adopts the actual shared-source ID', async () => {
  mocks.current.mockResolvedValue(null)
  mocks.create.mockResolvedValue({ ...source, id: '8f86a16c-4598-48bc-9762-28ec7fbd80e8' })
  mount()
  await screen.findByText('当前没有活动工作草稿')
  await userEvent.setup().click(screen.getByRole('button', { name: '建立工作草稿' }))
  await screen.findByText('已有管理员建立了共享工作草稿，已采用服务端返回的实际来源编号。')
  expect(mocks.create).toHaveBeenCalledTimes(1)
  expect(mocks.create.mock.calls[0][0]).toBe(apiId)
  expect(mocks.create.mock.calls[0][1]).toMatch(/^[0-9a-f-]{36}$/)
  expect(mocks.create.mock.calls[0][2]).toBe(1)
  expect(mocks.create.mock.calls[0][3]).toEqual(csrf)
})

test('unknown create performs GET-only reconciliation and never automatically repeats POST', async () => {
  mocks.current.mockResolvedValue(null)
  mocks.create.mockRejectedValue(new WorkingDraftWriteError('create'))
  mocks.specific.mockResolvedValue(null)
  mount()
  await screen.findByText('当前没有活动工作草稿')
  await userEvent.setup().click(screen.getByRole('button', { name: '建立工作草稿' }))
  await screen.findByText(/尚未查到原请求编号或活动工作草稿/)
  expect(mocks.create).toHaveBeenCalledTimes(1)
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '继续核对结果' }))
  await waitFor(() => expect(mocks.specific).toHaveBeenCalledTimes(2))
  expect(mocks.create).toHaveBeenCalledTimes(1)
})

test('unknown save reloads the same source and displays current server revision without replay', async () => {
  mocks.current.mockResolvedValue(source)
  mocks.save.mockRejectedValue(new WorkingDraftWriteError('save'))
  mocks.specific.mockResolvedValue({ ...source, revision: 1, configuration: { ...baseConfig, name: '服务器当前内容' } })
  mount()
  await screen.findByText('EDITABLE')
  await userEvent.setup().click(screen.getByRole('button', { name: '保存工作草稿' }))
  await screen.findByText(/保存结果未知，已重新读取同一来源/)
  expect((screen.getByLabelText('API 名称') as HTMLInputElement).value).toBe('服务器当前内容')
  expect(mocks.save).toHaveBeenCalledTimes(1)
  expect(mocks.specific).toHaveBeenCalledWith(apiId, draftId, undefined)
})

test.each(['FROZEN', 'READ_ONLY'] as const)('shows %s source as read-only with no save control', async state => {
  mocks.current.mockResolvedValue({ ...source, state })
  mount()
  await screen.findByText(state)
  expect(screen.queryByRole('button', { name: '保存工作草稿' })).toBeNull()
  expect((screen.getByLabelText('API 名称') as HTMLInputElement).disabled).toBe(true)
})

test('archived API with no retained working source never offers create', async () => {
  mocks.current.mockResolvedValue(null)
  mount({ apiStatus: 'ARCHIVED' })
  await screen.findByText('此 API 已归档。没有可读取的工作来源；归档后不能建立或修改工作草稿。')
  expect(screen.queryByRole('button', { name: '建立工作草稿' })).toBeNull()
})

test('preserves explicit false, field order, Unicode and raw example text on save', async () => {
  const rich = { ...source, configuration: {
    ...baseConfig,
    inputFields: [
      { location: 'QUERY' as const, name: '启用', type: 'BOOLEAN' as const, required: false },
      { location: 'PATH' as const, name: '编号', type: 'NUMBER' as const, required: true },
    ],
    requestExample: '{ "原文": "不格式化", "enabled": false }',
  } }
  mocks.current.mockResolvedValue(rich)
  mocks.save.mockImplementation(async (savedDraft: WorkingDraft, configuration: unknown) => ({
    ...rich, revision: savedDraft.revision + 1, configuration,
  }))
  mount()
  await screen.findByText('EDITABLE')
  await userEvent.setup().click(screen.getByRole('button', { name: '保存工作草稿' }))
  await screen.findByText('已保存工作草稿。')
  const submitted = mocks.save.mock.calls[0][1]
  expect(submitted.inputFields[0].required).toBe(false)
  expect(submitted.inputFields[0].name).toBe('启用')
  expect(submitted.inputFields[1].name).toBe('编号')
  expect(submitted.requestExample).toBe('{ "原文": "不格式化", "enabled": false }')
})

test('CSRF rejection refreshes the token but does not automatically resubmit the save', async () => {
  mocks.current.mockResolvedValue(source)
  mocks.specific.mockResolvedValue(source)
  mocks.save.mockRejectedValue(new WorkingDraftRejection({
    code: 'CSRF_TOKEN_INVALID', message: 'fixture', request_id: 'r',
  }, 403))
  mount()
  await screen.findByText('EDITABLE')
  await userEvent.setup().click(screen.getByRole('button', { name: '保存工作草稿' }))
  await screen.findByText(/验证信息已刷新，已重新读取当前来源和修订/)
  expect(mocks.specific).toHaveBeenCalledWith(apiId, draftId, undefined)
  expect(mocks.save).toHaveBeenCalledTimes(1)
  expect(props.refreshToken).toHaveBeenCalledTimes(1)
})


test('reads the latest published working source as FROZEN when no active source exists', async () => {
  mocks.current.mockRejectedValue(new WorkingDraftRejection({
    code: 'WORKING_DRAFT_NOT_FOUND', message: 'fixture', request_id: 'r',
  }, 404))
  mocks.specific.mockResolvedValue({ ...source, state: 'FROZEN', revision: 1 })
  mount({ versionNumber: 2 })
  await screen.findByText('FROZEN')
  expect(mocks.specific).toHaveBeenCalledWith(apiId, draftId, expect.anything())
  expect(screen.queryByRole('button', { name: '保存工作草稿' })).toBeNull()
  expect(screen.getByRole('button', { name: '建立工作草稿' })).toBeTruthy()
  mocks.create.mockResolvedValue({ ...source, id: '8f86a16c-4598-48bc-9762-28ec7fbd80e8', baseVersionNumber: 2 })
  await userEvent.setup().click(screen.getByRole('button', { name: '建立工作草稿' }))
  await screen.findByText('EDITABLE')
  expect(mocks.create.mock.calls[0][2]).toBe(2)
})

test('archived API renders a retained READ_ONLY source without create or save controls', async () => {
  mocks.current.mockResolvedValue({ ...source, state: 'READ_ONLY' })
  mount({ apiStatus: 'ARCHIVED' })
  await screen.findByText('READ_ONLY')
  expect(screen.queryByRole('button', { name: '建立工作草稿' })).toBeNull()
  expect(screen.queryByRole('button', { name: '保存工作草稿' })).toBeNull()
  expect((screen.getByLabelText('API 名称') as HTMLInputElement).disabled).toBe(true)
})

test('late save result after route change cannot update the previous API panel', async () => {
  let finish!: (value: WorkingDraft) => void
  mocks.current.mockResolvedValue(source)
  mocks.save.mockImplementation(() => new Promise(resolve => { finish = resolve }))
  mount()
  await screen.findByText('EDITABLE')
  await userEvent.setup().click(screen.getByRole('button', { name: '保存工作草稿' }))
  await waitFor(() => expect(mocks.save).toHaveBeenCalledTimes(1))
  window.history.replaceState(null, '', '/#/apis/8f86a16c-4598-48bc-9762-28ec7fbd80e8')
  await act(async () => finish({ ...source, revision: 1 }))
  expect(screen.queryByText('已保存工作草稿。')).toBeNull()
})


test('unknown create keeps its original ID while displaying a different shared source read-only', async () => {
  const other = { ...source, id: '8f86a16c-4598-48bc-9762-28ec7fbd80e8' }
  mocks.current.mockResolvedValueOnce(null).mockResolvedValue(other)
  mocks.create.mockRejectedValue(new WorkingDraftWriteError('create'))
  mocks.specific.mockResolvedValue(null)
  mount()
  await screen.findByText('当前没有活动工作草稿')
  await userEvent.setup().click(screen.getByRole('button', { name: '建立工作草稿' }))
  await screen.findByText(/发现当前共享工作草稿的编号与本次请求不同/)
  const originalId = mocks.create.mock.calls[0][1]
  expect(screen.getByRole('button', { name: '继续核对原编号' })).toBeTruthy()
  expect((screen.getByLabelText('API 名称') as HTMLInputElement).disabled).toBe(true)
  await userEvent.setup().click(screen.getByRole('button', { name: '继续核对原编号' }))
  await waitFor(() => expect(mocks.specific).toHaveBeenCalledTimes(2))
  expect(mocks.specific.mock.calls[1][1]).toBe(originalId)
  expect(mocks.create).toHaveBeenCalledTimes(1)
})


test('base-version conflict refreshes the parent management status rather than retrying against stale V1', async () => {
  mocks.current.mockResolvedValue(null)
  mocks.create.mockRejectedValue(new WorkingDraftRejection({
    code: 'WORKING_DRAFT_BASE_CONFLICT', message: 'fixture', request_id: 'r',
  }, 409))
  mount()
  await screen.findByText('当前没有活动工作草稿')
  await userEvent.setup().click(screen.getByRole('button', { name: '建立工作草稿' }))
  await waitFor(() => expect(props.refreshManagement).toHaveBeenCalledTimes(1))
  expect(screen.queryByRole('button', { name: /建立工作草稿|使用原编号重试建立/ })).toBeNull()
  expect(mocks.create).toHaveBeenCalledTimes(1)
})

test('CSRF rejection refreshes and reloads the source instead of keeping the old editable form', async () => {
  mocks.current.mockResolvedValue(source)
  mocks.save.mockRejectedValue(new WorkingDraftRejection({
    code: 'CSRF_TOKEN_INVALID', message: 'fixture', request_id: 'r',
  }, 403))
  mocks.specific.mockResolvedValue({ ...source, revision: 1, configuration: { ...baseConfig, name: '刷新后的服务端内容' } })
  mount()
  await screen.findByText('EDITABLE')
  await userEvent.setup().click(screen.getByRole('button', { name: '保存工作草稿' }))
  await screen.findByText(/验证信息已刷新，已重新读取当前来源和修订/)
  expect((screen.getByLabelText('API 名称') as HTMLInputElement).value).toBe('刷新后的服务端内容')
  expect(mocks.save).toHaveBeenCalledTimes(1)
  expect(props.refreshToken).toHaveBeenCalledTimes(1)
  expect(mocks.specific).toHaveBeenCalledWith(apiId, draftId, undefined)
})
