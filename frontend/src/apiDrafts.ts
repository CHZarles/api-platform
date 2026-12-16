import { apiRequest, type RejectionPair, type Token } from './auth'

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
export type UpstreamAuth = 'NONE' | 'BEARER'
export type InputField = {
  location?: 'PATH' | 'QUERY' | 'BODY'
  name?: string
  type?: 'STRING' | 'NUMBER' | 'BOOLEAN' | 'ARRAY' | 'OBJECT'
  required?: boolean
}

type DraftConfiguration = {
  name: string
  description?: string
  method?: HttpMethod
  upstreamBaseUrl?: string
  upstreamPath?: string
  inputFields?: InputField[]
  upstreamAuth?: UpstreamAuth
  timeoutSeconds?: number
  requestExample?: string
  responseExample?: string
}

export type CreateDraft = DraftConfiguration & { id: string; upstreamToken?: string }
export type DraftDetail = DraftConfiguration & { id: string; status: 'DRAFT'; upstreamTokenConfigured?: boolean }
export type UpdateDraft = Omit<CreateDraft, 'id'> & { revision: number }
export type EditableDraftDetail = { draft: DraftDetail; revision: number }
export type DraftSummary = Pick<DraftDetail, 'id' | 'name' | 'status'>
export type DraftPage = { items: DraftSummary[]; nextAfter: string | null }
export type PublishedInputField = { location: 'PATH' | 'QUERY' | 'BODY'; name: string; type: NonNullable<InputField['type']>; required: boolean }
export type PublishedVersion = {
  apiId: string
  versionNumber: 1
  sourceDraftId: string
  sourceRevision: number
  configuration: {
    name: string
    method: HttpMethod
    upstreamBaseUrl: string
    upstreamPath: string
    inputFields: PublishedInputField[]
    upstreamAuth: UpstreamAuth
    upstreamTokenConfigured?: boolean
    timeoutSeconds: number
    timeoutDefaulted: boolean
    description?: string
    requestExample?: string
    responseExample?: string
  }
}

export const isDraftId = (value: unknown): value is string => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isFieldName(value: unknown): value is string {
  return typeof value === 'string' && Array.from(value).length >= 1 && Array.from(value).length <= 128
    && /\P{White_Space}/u.test(value) && !value.includes('\0') && !/\p{Cs}/u.test(value)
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
  return isObject(value) && isDraftId(value.id) && isFieldName(value.name) && value.status === 'DRAFT'
}

function isDetail(value: unknown): value is DraftDetail {
  if (!isObject(value) || !isDraftId(value.id) || !isFieldName(value.name) || value.status !== 'DRAFT') return false
  const allowed = ['id', 'name', 'status', 'description', 'method', 'upstreamBaseUrl', 'upstreamPath', 'inputFields', 'upstreamAuth', 'upstreamTokenConfigured', 'timeoutSeconds', 'requestExample', 'responseExample']
  const methods: readonly HttpMethod[] = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE']
  return Object.keys(value).every(key => allowed.includes(key))
    && ['description', 'upstreamBaseUrl', 'upstreamPath', 'requestExample', 'responseExample'].every(key => value[key] === undefined || typeof value[key] === 'string')
    && (value.method === undefined || methods.includes(value.method as HttpMethod))
    && (value.upstreamAuth === undefined || value.upstreamAuth === 'NONE' || value.upstreamAuth === 'BEARER')
    && (value.upstreamTokenConfigured === undefined || typeof value.upstreamTokenConfigured === 'boolean')
    && (value.upstreamAuth === 'BEARER'
      ? typeof value.upstreamTokenConfigured === 'boolean'
      : value.upstreamTokenConfigured === undefined)
    && (value.timeoutSeconds === undefined || (typeof value.timeoutSeconds === 'number' && Number.isInteger(value.timeoutSeconds) && value.timeoutSeconds >= 1 && value.timeoutSeconds <= 120))
    && (value.inputFields === undefined || (Array.isArray(value.inputFields) && value.inputFields.length <= 100 && value.inputFields.every(isInputField)))
}


function detail(value: unknown, id: string, expectedTokenConfigured?: boolean): DraftDetail {
  if (!isDetail(value) || value.id !== id
    || (expectedTokenConfigured !== undefined && value.upstreamTokenConfigured !== expectedTokenConfigured)) {
    throw new Error('Invalid draft receipt')
  }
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
  const expectedTokenConfigured = payload.upstreamAuth === 'BEARER' ? payload.upstreamToken !== undefined : undefined
  return detail(await apiRequest<unknown>('/api/admin/api-drafts', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(payload),
  }, 201, createRejections), payload.id, expectedTokenConfigured)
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
export async function updateDraft(id: string, payload: UpdateDraft, csrf: Token, expectedTokenConfigured?: boolean): Promise<EditableDraftDetail> {
  const { revision, upstreamToken, ...content } = payload
  if (content.upstreamAuth === 'BEARER' && upstreamToken === undefined && expectedTokenConfigured === undefined) {
    throw new Error('Bearer credential state is required to confirm a save')
  }
  const request = { ...content, revision, ...(upstreamToken === undefined ? {} : { upstreamToken }) }
  const value = editableDetail(await apiRequest<unknown>('/api/admin/api-drafts/' + id, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(request),
  }, 200, updateRejections), id)
  const { id: savedId, status, ...saved } = value.draft
  const expected: Record<string, unknown> = Object.fromEntries(Object.entries(content)
    .filter(([key, item]) => item !== null && !(key === 'description' && item === '')))
  if (content.upstreamAuth === 'BEARER') {
    expected.upstreamTokenConfigured = upstreamToken !== undefined || expectedTokenConfigured === true
  }
  if (revision >= Number.MAX_SAFE_INTEGER || value.revision !== revision + 1 || !sameContent(saved, expected)) {
    throw new Error('Draft update receipt does not match submission')
  }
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
function isPathFieldName(value: string): boolean {
  return isFieldName(value) && value !== '.' && value !== '..'
    && !/[\/\\{}%;\p{Cc}\p{Cs}]/u.test(value)
}

// 接受固定路径及完整路径段占位符；不把部分段、查询或片段误判为模板。
function pathTemplateNames(value: string): string[] | null {
  if (!value.startsWith('/') || value.startsWith('//') || /[\p{Cc}\p{Cs}]/u.test(value)) return null
  const names: string[] = []
  for (const segment of value.slice(1).split('/')) {
    if (segment.startsWith('{') && segment.endsWith('}')) {
      if (!/^\{[^{}\/]+\}$/.test(segment)) return null
      const name = segment.slice(1, -1)
      if (!isPathFieldName(name)) return null
      names.push(name)
    } else if (!/^(?:[a-z0-9\-._~!$&'()*+,;=:@]|%[0-9a-f]{2}|[^\x00-\x7f])*$/iu.test(segment)
      || /[\p{White_Space}\p{Cc}\p{Cs}]/u.test(segment)) {
      return null
    }
  }
  return names
}

function isPath(value: string): boolean {
  return pathTemplateNames(value) !== null
}

function validPublishedFields(method: HttpMethod, upstreamPath: string, fields: unknown): fields is PublishedInputField[] {
  if (!Array.isArray(fields) || fields.length > 100) return false
  const allowed: readonly InputField['location'][] = method === 'GET' || method === 'DELETE'
    ? ['PATH', 'QUERY'] : ['PATH', 'BODY']
  const seen = new Set<string>()
  const pathFields = new Set<string>()
  for (const value of fields) {
    if (!isInputField(value) || !value.location || !isFieldName(value.name) || !value.type || value.required === undefined
      || !allowed.includes(value.location)) return false
    if (value.location === 'PATH') {
      if (!value.required || !isPathFieldName(value.name)) return false
      pathFields.add(value.name)
    }
    const identity = value.location + '\u0000' + value.name
    if (seen.has(identity)) return false
    seen.add(identity)
  }
  const placeholders = pathTemplateNames(upstreamPath)
  return placeholders !== null && new Set(placeholders).size === pathFields.size
    && placeholders.every(name => pathFields.has(name))
}


// 在传输边界核对完整版本；重复发布的实际来源修订可以不同于本次提交。
function publication(value: unknown, id: string): PublishedVersion {
  if (!isObject(value) || Object.keys(value).length !== 5 || !isDraftId(value.apiId) || value.versionNumber !== 1
    || value.sourceDraftId !== id || !isDraftId(value.sourceDraftId) || typeof value.sourceRevision !== 'number'
    || !Number.isSafeInteger(value.sourceRevision) || value.sourceRevision < 0 || !isObject(value.configuration)) {
    throw new Error('Invalid publication receipt')
  }
  const configuration = value.configuration
  const { timeoutDefaulted, upstreamTokenConfigured, ...content } = configuration
  const draftShape = { ...content, id, status: 'DRAFT', ...(upstreamTokenConfigured === undefined ? {} : { upstreamTokenConfigured }) }
  if ('id' in content || 'status' in content || !isDetail(draftShape)
    || typeof configuration.method !== 'string'
    || !['GET', 'POST', 'PUT', 'PATCH', 'DELETE'].includes(configuration.method)
    || typeof configuration.upstreamAuth !== 'string' || !['NONE', 'BEARER'].includes(configuration.upstreamAuth)
    || typeof configuration.upstreamBaseUrl !== 'string' || typeof configuration.upstreamPath !== 'string'
    || !validPublishedFields(configuration.method as HttpMethod, configuration.upstreamPath, configuration.inputFields)
    || typeof configuration.timeoutSeconds !== 'number' || !Number.isInteger(configuration.timeoutSeconds)
    || configuration.timeoutSeconds < 1 || configuration.timeoutSeconds > 120
    || typeof timeoutDefaulted !== 'boolean' || (timeoutDefaulted && configuration.timeoutSeconds !== 30)
    || (configuration.upstreamAuth === 'BEARER' && upstreamTokenConfigured !== true)
    || (configuration.upstreamAuth === 'NONE' && upstreamTokenConfigured !== undefined)) {
    throw new Error('Invalid publication configuration')
  }
  try {
    if (!isOrigin(configuration.upstreamBaseUrl) || !isPath(configuration.upstreamPath)
      || (configuration.upstreamAuth === 'BEARER' && !/^https:\/\//i.test(configuration.upstreamBaseUrl))) {
      throw new Error('Invalid upstream')
    }
    for (const example of [configuration.requestExample, configuration.responseExample]) {
      if (example !== undefined) JSON.parse(String(example))
    }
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
