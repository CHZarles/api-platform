import { apiRequest, type Token } from './auth'

export type InputField = {
  location?: 'PATH' | 'QUERY' | 'BODY'
  name?: string
  type?: 'STRING' | 'NUMBER' | 'BOOLEAN' | 'ARRAY' | 'OBJECT'
  required?: boolean
}

export type CreateDraft = {
  id: string
  name: string
  description?: string
  method?: 'GET'
  upstreamBaseUrl?: string
  upstreamPath?: string
  inputFields?: InputField[]
  upstreamAuth?: 'NONE'
  timeoutSeconds?: number
  requestExample?: string
  responseExample?: string
}
export type DraftDetail = CreateDraft & { status: 'DRAFT' }
export type UpdateDraft = Omit<CreateDraft, 'id'> & { revision: number }
export type EditableDraftDetail = { draft: DraftDetail; revision: number }
export type DraftSummary = Pick<DraftDetail, 'id' | 'name' | 'status'>
export type DraftPage = { items: DraftSummary[]; nextAfter: string | null }

export const isDraftId = (value: unknown): value is string => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isInputField(value: unknown): value is InputField {
  return isObject(value)
    && Object.keys(value).every(key => ['location', 'name', 'type', 'required'].includes(key))
    && (value.location === undefined || value.location === 'PATH' || value.location === 'QUERY' || value.location === 'BODY')
    && (value.name === undefined || typeof value.name === 'string')
    && (value.type === undefined || ['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT'].some(type => type === value.type))
    && (value.required === undefined || typeof value.required === 'boolean')
}

function isSummary(value: unknown): value is DraftSummary {
  return isObject(value) && isDraftId(value.id) && typeof value.name === 'string'
    && /\P{White_Space}/u.test(value.name) && value.status === 'DRAFT'
}

function isDetail(value: unknown): value is DraftDetail {
  if (!isObject(value) || !isDraftId(value.id) || typeof value.name !== 'string' || !/\P{White_Space}/u.test(value.name) || value.status !== 'DRAFT') return false
  const allowed = ['id', 'name', 'status', 'description', 'method', 'upstreamBaseUrl', 'upstreamPath', 'inputFields', 'upstreamAuth', 'timeoutSeconds', 'requestExample', 'responseExample']
  return Object.keys(value).every(key => allowed.includes(key))
    && ['description', 'upstreamBaseUrl', 'upstreamPath', 'requestExample', 'responseExample'].every(key => value[key] === undefined || typeof value[key] === 'string')
    && (value.method === undefined || value.method === 'GET')
    && (value.upstreamAuth === undefined || value.upstreamAuth === 'NONE')
    && (value.timeoutSeconds === undefined || (typeof value.timeoutSeconds === 'number' && Number.isInteger(value.timeoutSeconds) && value.timeoutSeconds >= 1 && value.timeoutSeconds <= 120))
    && (value.inputFields === undefined || (Array.isArray(value.inputFields) && value.inputFields.length <= 100 && value.inputFields.every(isInputField)))
}

function detail(value: unknown, id: string): DraftDetail {
  if (!isDetail(value) || value.id !== id) throw new Error('Invalid draft receipt')
  return value
}

// 首次创建草稿，只接受状态、编号和完整形状均有效的成功回执。
export async function createDraft(payload: CreateDraft, csrf: Token): Promise<DraftDetail> {
  return detail(await apiRequest<unknown>('/api/admin/api-drafts', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(payload),
  }, 201), payload.id)
}

// 按稳定编号读取已保存内容，供详情刷新和未知结果核对。
export async function getDraft(id: string): Promise<DraftDetail> {
  return detail(await apiRequest<unknown>(`/api/admin/api-drafts/${id}`, undefined, 200), id)
}

// 编辑与核对只接受独立端点的完整基线，不从旧详情推测修订。
function editableDetail(value: unknown, id: string): EditableDraftDetail {
  if (!isObject(value) || Object.keys(value).length !== 2 || !isDetail(value.draft) || value.draft.id !== id
    || typeof value.revision !== 'number' || !Number.isSafeInteger(value.revision) || value.revision < 0) throw new Error('Invalid editable draft receipt')
  return { draft: value.draft, revision: value.revision }
}

// 读取已保存配置与修订，读取不依赖 CSRF 令牌。
export async function getEditableDraft(id: string): Promise<EditableDraftDetail> {
  return editableDetail(await apiRequest<unknown>(`/api/admin/api-drafts/${id}/edit`, undefined, 200), id)
}

// 比较配置时忽略对象成员顺序及未填写成员，保留数组顺序和示例原文。
function sameContent(left: unknown, right: unknown): boolean {
  if (Array.isArray(left) && Array.isArray(right)) return left.length === right.length && left.every((value, index) => sameContent(value, right[index]))
  if (isObject(left) && isObject(right)) {
    const leftKeys = Object.keys(left).filter(key => left[key] !== undefined)
    const rightKeys = Object.keys(right).filter(key => right[key] !== undefined)
    return leftKeys.length === rightKeys.length && leftKeys.every(key => rightKeys.includes(key) && sameContent(left[key], right[key]))
  }
  return left === right
}

// 整体替换原编号配置；只有完全匹配本次提交且修订加一的回执才确认成功。
export async function updateDraft(id: string, payload: UpdateDraft, csrf: Token): Promise<EditableDraftDetail> {
  const value = editableDetail(await apiRequest<unknown>(`/api/admin/api-drafts/${id}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(payload),
  }, 200), id)
  const { revision, ...content } = payload
  const { id: savedId, status, ...saved } = value.draft
  const expected = Object.fromEntries(Object.entries(content).filter(([key, item]) => item !== null && !(key === 'description' && item === '')))
  if (revision >= Number.MAX_SAFE_INTEGER || value.revision !== revision + 1 || !sameContent(saved, expected)) throw new Error('Draft update receipt does not match submission')
  return value
}

// 按服务端游标读取最多五十项草稿，不把读取失败解释为空列表。
export async function listDrafts(after?: string): Promise<DraftPage> {
  const value = await apiRequest<unknown>(`/api/admin/api-drafts${after ? `?after=${after}` : ''}`, undefined, 200)
  if (!isObject(value) || !Array.isArray(value.items) || value.items.length > 50 || !value.items.every(isSummary)
    || !(value.nextAfter === null || isDraftId(value.nextAfter))) throw new Error('Invalid draft page')
  return { items: value.items, nextAfter: value.nextAfter }
}
