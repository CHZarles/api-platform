import { afterEach, expect, test, vi } from 'vitest'
import { getDraft, getEditableDraft, updateDraft, type UpdateDraft } from './apiDrafts'

const id = '8836246c-f58c-4c17-bd79-a3ab963c9383'
const csrf = { headerName: 'X-CSRF-TOKEN', token: 'test-token' }
const draft = { id, name: '库存', status: 'DRAFT' }

afterEach(() => vi.unstubAllGlobals())

test('编辑读取保留原详情形状及修订，PUT 只发送配置和已读修订', async () => {
  const fetchMock = vi.fn().mockResolvedValueOnce(Response.json({ draft, revision: 0 }))
    .mockResolvedValueOnce(Response.json({ draft: { ...draft, name: '修改' }, revision: 1 }))
  vi.stubGlobal('fetch', fetchMock)
  expect(await getEditableDraft(id)).toEqual({ draft, revision: 0 })
  expect(await updateDraft(id, { name: '修改', revision: 0 }, csrf)).toEqual({ draft: { ...draft, name: '修改' }, revision: 1 })
  expect(fetchMock.mock.calls[0]).toEqual([`/api/admin/api-drafts/${id}/edit`, undefined])
  expect(fetchMock.mock.calls[1]).toEqual([`/api/admin/api-drafts/${id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': 'test-token' },
    body: JSON.stringify({ name: '修改', revision: 0 }),
  }])
})

test.each([
  draft, { draft }, { draft, revision: -1 }, { draft, revision: 1.5 }, { draft, revision: '0' },
  { draft, revision: 9007199254740992 }, { draft, revision: 0, extra: true },
  { draft: { ...draft, revision: 0 }, revision: 0 }, { draft: { ...draft, id: 'other' }, revision: 0 },
])('编辑读取拒绝缺少或无效修订、旧后端及额外成员：%j', async receipt => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  await expect(getEditableDraft(id)).rejects.toThrow()
})

test.each([
  [201, { draft, revision: 1 }], [200, { draft, revision: 0 }], [200, { draft, revision: 2 }],
  [200, { draft: { ...draft, name: 'other' }, revision: 1 }],
  [200, { draft: { ...draft, description: 'old' }, revision: 1 }],
  [200, { draft: { ...draft, inputFields: [] }, revision: 1 }],
])('修改仅接受 200、原编号、恰好递增修订及完全一致配置：%j', async (status, receipt) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt, { status })))
  await expect(updateDraft(id, { name: '库存', revision: 0 }, csrf)).rejects.toThrow()
})

test('配置比较忽略对象成员顺序并归一化空说明，保留 false、空行及示例原文', async () => {
  const input: UpdateDraft = { name: '库存', revision: 5, description: '', inputFields: [{ name: 'count', required: false }, {}], responseExample: '{"count":9007199254740993}' }
  const saved = { ...draft, inputFields: [{ required: false, name: 'count' }, {}], responseExample: input.responseExample }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ draft: saved, revision: 6 })))
  expect(await updateDraft(id, input, csrf)).toEqual({ draft: saved, revision: 6 })
})

test('原普通详情仍拒绝新增 revision', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...draft, revision: 0 })))
  await expect(getDraft(id)).rejects.toThrow()
})
