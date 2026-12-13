import { apiRequest, type RejectionPair, type Token } from './auth'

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
export type PublishedVersion = {
  apiId: string
  versionNumber: 1
  sourceDraftId: string
  sourceRevision: number
  configuration: Required<Pick<CreateDraft, 'name' | 'method' | 'upstreamBaseUrl' | 'upstreamPath' | 'inputFields' | 'upstreamAuth' | 'timeoutSeconds'>>
    & Pick<CreateDraft, 'description' | 'requestExample' | 'responseExample'> & { timeoutDefaulted: boolean }
}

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

// The draft contract owns its rejection policy, not the shared transport.
const draftReadRejections: readonly RejectionPair[] = [
  [400, 'INVALID_REQUEST'], [401, 'AUTHENTICATION_REQUIRED'], [401, 'SESSION_EXPIRED'],
  [403, 'ADMIN_REQUIRED'], [403, 'PASSWORD_CHANGE_REQUIRED'], [503, 'SESSION_READ_FAILED'],
  [503, 'ACCOUNT_STATUS_READ_FAILED'], [503, 'DRAFT_READ_FAILED'],
]
const draftDetailRejections: readonly RejectionPair[] = [...draftReadRejections, [404, 'DRAFT_NOT_FOUND']]
const draftWriteRejections: readonly RejectionPair[] = [
  [400, 'INVALID_REQUEST'], [400, 'VALIDATION_FAILED'], [401, 'AUTHENTICATION_REQUIRED'],
  [401, 'SESSION_EXPIRED'], [403, 'ADMIN_REQUIRED'], [403, 'PASSWORD_CHANGE_REQUIRED'],
  [403, 'CSRF_TOKEN_INVALID'], [413, 'DRAFT_BODY_TOO_LARGE'], [415, 'UNSUPPORTED_MEDIA_TYPE'],
  [503, 'SESSION_READ_FAILED'], [503, 'ACCOUNT_STATUS_READ_FAILED'],
]
const createRejections: readonly RejectionPair[] = [
  ...draftWriteRejections, [409, 'DRAFT_ID_EXISTS'], [503, 'DRAFT_CREATE_FAILED'], [503, 'DRAFT_CREATE_OUTCOME_UNKNOWN'],
]
const updateRejections: readonly RejectionPair[] = [
  ...draftWriteRejections, [404, 'DRAFT_NOT_FOUND'], [409, 'DRAFT_ALREADY_PUBLISHED'],
  [409, 'DRAFT_REVISION_CONFLICT'], [409, 'DRAFT_REVISION_LIMIT'],
  [503, 'DRAFT_UPDATE_FAILED'], [503, 'DRAFT_UPDATE_OUTCOME_UNKNOWN'],
]

// 首次创建草稿，只接受状态、编号和完整形状均有效的成功回执。
export async function createDraft(payload: CreateDraft, csrf: Token): Promise<DraftDetail> {
  return detail(await apiRequest<unknown>('/api/admin/api-drafts', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(payload),
  }, 201, createRejections), payload.id)
}

// 按稳定编号读取已保存内容，供详情刷新和未知结果核对。
export async function getDraft(id: string): Promise<DraftDetail> {
  return detail(await apiRequest<unknown>(`/api/admin/api-drafts/${id}`, undefined, 200, draftDetailRejections), id)
}

// 编辑与核对只接受独立端点的完整基线，不从旧详情推测修订。
function editableDetail(value: unknown, id: string): EditableDraftDetail {
  if (!isObject(value) || Object.keys(value).length !== 2 || !isDetail(value.draft) || value.draft.id !== id
    || typeof value.revision !== 'number' || !Number.isSafeInteger(value.revision) || value.revision < 0) throw new Error('Invalid editable draft receipt')
  return { draft: value.draft, revision: value.revision }
}

// 读取已保存配置与修订，读取不依赖 CSRF 令牌。
export async function getEditableDraft(id: string): Promise<EditableDraftDetail> {
  return editableDetail(await apiRequest<unknown>(`/api/admin/api-drafts/${id}/edit`, undefined, 200, draftDetailRejections), id)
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
  }, 200, updateRejections), id)
  const { revision, ...content } = payload
  const { id: savedId, status, ...saved } = value.draft
  const expected = Object.fromEntries(Object.entries(content).filter(([key, item]) => item !== null && !(key === 'description' && item === '')))
  if (revision >= Number.MAX_SAFE_INTEGER || value.revision !== revision + 1 || !sameContent(saved, expected)) throw new Error('Draft update receipt does not match submission')
  return value
}

// 按服务端游标读取最多五十项草稿，不把读取失败解释为空列表。
export async function listDrafts(after?: string): Promise<DraftPage> {
  const value = await apiRequest<unknown>(`/api/admin/api-drafts${after ? `?after=${after}` : ''}`, undefined, 200, draftReadRejections)
  if (!isObject(value) || !Array.isArray(value.items) || value.items.length > 50 || !value.items.every(isSummary)
    || !(value.nextAfter === null || isDraftId(value.nextAfter))) throw new Error('Invalid draft page')
  return { items: value.items, nextAfter: value.nextAfter }
}

// 先核对原始原点语法，避免浏览器自动补斜线、改写主机或忽略空端口。
function isOrigin(value: string): boolean {
  const origin = /^https?:\/\/(\[[0-9a-f:.]+(?:%[a-z0-9_.]+)?\]|[a-z0-9.-]+)(?::([0-9]+))?\/?$/i.exec(value)
  if (!origin || (origin[2] !== undefined && (Number(origin[2]) < 1 || Number(origin[2]) > 65535))) return false
  const host = origin[1]
  if (host.startsWith('[')) {
    const ipv6 = host.replace(/%[a-z0-9_.]+/i, '').replace(/\d+(?:\.\d+){3}(?=\])/g,
      address => address.split('.').map(octet => String(Number(octet))).join('.'))
    try { new URL(`http://${ipv6}`); return true }
    catch { return false }
  }
  if (!/^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\.?$/i.test(host)) return false
  const labels = host.replace(/\.$/, '').split('.')
  return labels.length === 1 || /^[a-z]/i.test(labels[labels.length - 1])
    || (!host.endsWith('.') && labels.length === 4 && labels.every(label => /^\d+$/.test(label) && Number(label) <= 255))
}

// 固定路径保留合法 Unicode 和转义，只拒绝服务端 URI 语法禁止的字符。
function isPath(value: string): boolean {
  return /^\/(?!\/)(?:[a-z0-9\-._~!$&'()*+,;=:@/]|%[0-9a-f]{2}|[^\x00-\x7f])*$/iu.test(value)
    && !/[\p{White_Space}\p{Cc}\p{Cs}]/u.test(value)
}

// 在传输边界核对完整版本；重复发布的实际来源修订可以不同于本次提交。
function publication(value: unknown, id: string): PublishedVersion {
  if (!isObject(value) || Object.keys(value).length !== 5 || !isDraftId(value.apiId) || value.versionNumber !== 1
    || value.sourceDraftId !== id || !isDraftId(value.sourceDraftId) || typeof value.sourceRevision !== 'number'
    || !Number.isSafeInteger(value.sourceRevision) || value.sourceRevision < 0 || !isObject(value.configuration)) throw new Error('Invalid publication receipt')
  const configuration = value.configuration
  const { timeoutDefaulted, ...content } = configuration
  if ('id' in content || 'status' in content || !isDetail({ ...content, id, status: 'DRAFT' }) || configuration.method !== 'GET' || configuration.upstreamAuth !== 'NONE'
    || typeof configuration.upstreamBaseUrl !== 'string' || typeof configuration.upstreamPath !== 'string'
    || !Array.isArray(configuration.inputFields) || !configuration.inputFields.every(field => isInputField(field)
      && field.location === 'QUERY' && typeof field.name === 'string' && /\P{White_Space}/u.test(field.name) && field.type !== undefined && typeof field.required === 'boolean')
    || new Set(configuration.inputFields.map(field => field.name)).size !== configuration.inputFields.length
    || typeof configuration.timeoutSeconds !== 'number' || typeof timeoutDefaulted !== 'boolean'
    || (timeoutDefaulted && configuration.timeoutSeconds !== 30)) throw new Error('Invalid publication configuration')
  try {
    if (!isOrigin(configuration.upstreamBaseUrl) || !isPath(configuration.upstreamPath)) throw new Error('Invalid upstream')
    for (const example of [configuration.requestExample, configuration.responseExample]) if (example !== undefined) JSON.parse(String(example))
  } catch { throw new Error('Invalid publication configuration') }
  return value as PublishedVersion
}

// 发布只发送管理员已查看的保存修订，不携带表单配置。
export async function publishDraft(id: string, revision: number, csrf: Token): Promise<PublishedVersion> {
  return publication(await apiRequest<unknown>(`/api/admin/api-drafts/${id}/publication`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token }, body: JSON.stringify({ revision }),
  }, 200), id)
}

// 按来源核对不可变版本；读取无需 CSRF，不能触发发布重放。
export async function getPublication(id: string): Promise<PublishedVersion> {
  return publication(await apiRequest<unknown>(`/api/admin/api-drafts/${id}/publication`, undefined, 200), id)
}
