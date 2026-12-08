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

// 按服务端游标读取最多五十项草稿，不把读取失败解释为空列表。
export async function listDrafts(after?: string): Promise<DraftPage> {
  const value = await apiRequest<unknown>(`/api/admin/api-drafts${after ? `?after=${after}` : ''}`, undefined, 200)
  if (!isObject(value) || !Array.isArray(value.items) || value.items.length > 50 || !value.items.every(isSummary)
    || !(value.nextAfter === null || isDraftId(value.nextAfter))) throw new Error('Invalid draft page')
  return { items: value.items, nextAfter: value.nextAfter }
}
