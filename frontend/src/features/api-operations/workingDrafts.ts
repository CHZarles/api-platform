import { AuthError, type Token } from '../../auth'
import type { InputField } from '../../apiDrafts'
import { fetchOnce, readJson, requireExpectedStatus, requireJsonMedia } from '../../lib/httpClient'
import { hasValidCsrfToken, isManagedApiId } from './api'

export type WorkingDraftState = 'EDITABLE' | 'FROZEN' | 'READ_ONLY'

export type WorkingConfiguration = {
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

export type WorkingConfigurationInput = {
  name: string
  description?: string | null
  method?: 'GET' | null
  upstreamBaseUrl?: string | null
  upstreamPath?: string | null
  inputFields?: InputField[] | null
  upstreamAuth?: 'NONE' | null
  timeoutSeconds?: number | null
  requestExample?: string | null
  responseExample?: string | null
}

export type WorkingDraft = {
  id: string
  apiId: string
  baseVersionNumber: number
  revision: number
  state: WorkingDraftState
  configuration: WorkingConfiguration
}

export class WorkingDraftReadError extends Error {
  constructor(readonly kind: 'invalid-input' | 'unverified-result') {
    super(kind === 'invalid-input' ? '工作草稿地址或编号无效。' : '暂时无法读取工作草稿，请重试。')
  }
}

export class WorkingDraftWriteError extends Error {
  readonly kind = 'outcome-unknown' as const
  constructor(readonly command: 'create' | 'save') {
    super(command === 'create' ? '暂时无法确认工作草稿是否建立。' : '暂时无法确认工作草稿是否保存。')
  }
}

export class WorkingDraftCsrfError extends Error {
  constructor() { super('当前验证信息不可用，请重新获取。') }
}

export class WorkingDraftRejection extends AuthError {}

export function isWorkingDraftRejection(failure: unknown, status: number, ...codes: string[]) {
  return failure instanceof WorkingDraftRejection && failure.status === status && codes.includes(failure.problem.code)
}

function record(value: unknown, required: string[], optional: string[] = []): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    && required.every(key => Object.hasOwn(value, key))
    && Object.keys(value).every(key => required.includes(key) || optional.includes(key))
}

function inputField(value: unknown): value is InputField {
  return record(value, [], ['location', 'name', 'type', 'required'])
    && (value.location === undefined || value.location === 'PATH' || value.location === 'QUERY' || value.location === 'BODY')
    && (value.name === undefined || typeof value.name === 'string')
    && (value.type === undefined || ['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT'].includes(String(value.type)))
    && (value.required === undefined || typeof value.required === 'boolean')
}

function configuration(value: unknown): value is WorkingConfiguration {
  if (!record(value, ['name'], ['description', 'method', 'upstreamBaseUrl', 'upstreamPath', 'inputFields', 'upstreamAuth', 'timeoutSeconds', 'requestExample', 'responseExample'])
    || typeof value.name !== 'string' || !/\P{White_Space}/u.test(value.name)) return false
  return ['description', 'upstreamBaseUrl', 'upstreamPath', 'requestExample', 'responseExample']
    .every(key => value[key] === undefined || typeof value[key] === 'string')
    && (value.method === undefined || value.method === 'GET')
    && (value.upstreamAuth === undefined || value.upstreamAuth === 'NONE')
    && (value.timeoutSeconds === undefined || (typeof value.timeoutSeconds === 'number'
      && Number.isInteger(value.timeoutSeconds) && value.timeoutSeconds >= 1 && value.timeoutSeconds <= 120))
    && (value.inputFields === undefined || (Array.isArray(value.inputFields)
      && value.inputFields.length <= 100 && value.inputFields.every(inputField)))
}

function configurationInput(value: unknown): value is WorkingConfigurationInput {
  if (!record(value, ['name'], ['description', 'method', 'upstreamBaseUrl', 'upstreamPath', 'inputFields', 'upstreamAuth', 'timeoutSeconds', 'requestExample', 'responseExample'])
    || typeof value.name !== 'string' || !/\P{White_Space}/u.test(value.name)) return false
  const nullableStrings = ['description', 'upstreamBaseUrl', 'upstreamPath', 'requestExample', 'responseExample']
  return nullableStrings.every(key => value[key] === undefined || value[key] === null || typeof value[key] === 'string')
    && (value.method === undefined || value.method === null || value.method === 'GET')
    && (value.upstreamAuth === undefined || value.upstreamAuth === null || value.upstreamAuth === 'NONE')
    && (value.timeoutSeconds === undefined || value.timeoutSeconds === null || (typeof value.timeoutSeconds === 'number'
      && Number.isInteger(value.timeoutSeconds) && value.timeoutSeconds >= 1 && value.timeoutSeconds <= 120))
    && (value.inputFields === undefined || value.inputFields === null || (Array.isArray(value.inputFields)
      && value.inputFields.length <= 100 && value.inputFields.every(inputField)))
}

function validVersion(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= 2147483647
}

function validRevision(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

function workingDraft(value: unknown, apiId: string, fallback: () => never): WorkingDraft {
  if (!record(value, ['id', 'apiId', 'baseVersionNumber', 'revision', 'state', 'configuration'])
    || !isManagedApiId(value.id) || value.apiId !== apiId || !validVersion(value.baseVersionNumber)
    || !validRevision(value.revision)
    || (value.state !== 'EDITABLE' && value.state !== 'FROZEN' && value.state !== 'READ_ONLY')
    || !configuration(value.configuration)) return fallback()
  return {
    id: value.id, apiId, baseVersionNumber: value.baseVersionNumber, revision: value.revision,
    state: value.state, configuration: value.configuration,
  }
}

function responseMetadata(response: Response): string {
  const requestId = response.headers.get('X-Request-ID')
  if (response.redirected || !requestId || !requestId.trim()
    || !response.headers.get('Cache-Control')?.split(',').some(part => part.trim().toLowerCase() === 'no-store')) return ''
  return requestId
}

const readRejections: readonly (readonly [number, string, string])[] = [
  [400, 'INVALID_REQUEST', '工作草稿地址有误。'],
  [401, 'AUTHENTICATION_REQUIRED', '登录已失效，请重新登录。'],
  [401, 'SESSION_EXPIRED', '登录已过期，请重新登录。'],
  [403, 'ADMIN_REQUIRED', '当前账号不能管理 API。'],
  [403, 'PASSWORD_CHANGE_REQUIRED', '请先完成密码修改。'],
  [404, 'ADMIN_API_NOT_FOUND', '本次未查到此 API。'],
  [404, 'WORKING_DRAFT_NOT_FOUND', '本次未查到此 API 的工作草稿。'],
  [503, 'SESSION_READ_FAILED', '暂时无法读取登录状态。'],
  [503, 'ACCOUNT_STATUS_READ_FAILED', '暂时无法读取账号状态。'],
  [503, 'DRAFT_READ_FAILED', '暂时无法读取工作草稿，请重试。'],
]

const writeCommon: readonly (readonly [number, string, string])[] = [
  [400, 'INVALID_REQUEST', '工作草稿请求有误。'],
  [400, 'VALIDATION_FAILED', '工作草稿内容未通过校验。'],
  [401, 'AUTHENTICATION_REQUIRED', '登录已失效，请重新登录。'],
  [401, 'SESSION_EXPIRED', '登录已过期，请重新登录。'],
  [403, 'CSRF_TOKEN_INVALID', '页面验证信息已过期，请重新获取后重新确认。'],
  [403, 'ADMIN_REQUIRED', '当前账号不能管理 API。'],
  [403, 'PASSWORD_CHANGE_REQUIRED', '请先完成密码修改。'],
  [404, 'ADMIN_API_NOT_FOUND', '本次未查到此 API。'],
  [413, 'DRAFT_BODY_TOO_LARGE', '工作草稿内容超过允许大小。'],
  [415, 'UNSUPPORTED_MEDIA_TYPE', '工作草稿请求格式不受支持。'],
  [503, 'SESSION_READ_FAILED', '暂时无法读取登录状态。'],
  [503, 'ACCOUNT_STATUS_READ_FAILED', '暂时无法读取账号状态。'],
]

const createRejections: readonly (readonly [number, string, string])[] = [
  ...writeCommon,
  [409, 'DRAFT_ID_EXISTS', '编号已存在，本次未新建。'],
  [409, 'WORKING_DRAFT_ID_CONFLICT', '此编号已用于其他建立操作，请读取原工作草稿。'],
  [409, 'WORKING_DRAFT_BASE_CONFLICT', 'API 当前版本已变化，请重新读取后确认。'],
  [409, 'API_ARCHIVED', 'API 已归档，不能建立新的工作草稿。'],
  [503, 'DRAFT_READ_FAILED', '暂时无法读取工作草稿，请重试。'],
  [503, 'WORKING_DRAFT_CREATE_FAILED', '本次工作草稿未建立，请稍后重试。'],
  [503, 'WORKING_DRAFT_CREATE_OUTCOME_UNKNOWN', '暂时无法确认建立结果，请按原编号核对。'],
]

const updateRejections: readonly (readonly [number, string, string])[] = [
  ...writeCommon,
  [404, 'WORKING_DRAFT_NOT_FOUND', '本次未查到此 API 的工作草稿。'],
  [409, 'DRAFT_ALREADY_PUBLISHED', '此来源已形成配置版本，无法继续修改。'],
  [409, 'DRAFT_REVISION_CONFLICT', '草稿已被修改，请重新读取后再提交。'],
  [409, 'DRAFT_REVISION_LIMIT', '草稿修订已达上限，无法继续修改。'],
  [409, 'API_ARCHIVED', 'API 已归档，工作草稿只能读取。'],
  [503, 'DRAFT_READ_FAILED', '暂时无法读取工作草稿，请重试。'],
  [503, 'DRAFT_UPDATE_FAILED', '本次修改未保存，请稍后重试。'],
  [503, 'DRAFT_UPDATE_OUTCOME_UNKNOWN', '暂时无法确认此次修改，请按编号核对当前内容。'],
]

function invalidInput(): never { throw new WorkingDraftReadError('invalid-input') }
function unverifiedRead(): never { throw new WorkingDraftReadError('unverified-result') }
function unknownWrite(command: 'create' | 'save'): never { throw new WorkingDraftWriteError(command) }

function problemFailure(status: number, body: unknown, requestId: string,
  table: readonly (readonly [number, string, string])[], fallback: () => never): never {
  if (!record(body, ['code', 'message', 'request_id'], ['errors'])
    || typeof body.code !== 'string' || typeof body.message !== 'string' || body.request_id !== requestId
    || (body.errors !== undefined && (!Array.isArray(body.errors) || !body.errors.every(error =>
      record(error, ['field', 'message'], ['code']) && typeof error.field === 'string'
      && typeof error.message === 'string' && (error.code === undefined || typeof error.code === 'string'))))) return fallback()
  const known = table.find(([expectedStatus, code]) => expectedStatus === status && code === body.code)
  if (!known) return fallback()
  throw new WorkingDraftRejection({ code: known[1], message: known[2], request_id: requestId }, known[0])
}

async function readWorkingDraft(path: string, apiId: string, expectedDraftId?: string, signal?: AbortSignal): Promise<WorkingDraft> {
  let response: Response
  let body: unknown
  let requestId: string
  try {
    response = await fetchOnce(path, {
      method: 'GET', headers: { Accept: 'application/json' }, credentials: 'same-origin',
      cache: 'no-store', redirect: 'error', signal,
    })
    requestId = responseMetadata(response)
    if (!requestId) return unverifiedRead()
    requireJsonMedia(response)
    if (response.ok) requireExpectedStatus(response, 200)
    body = await readJson(response)
  } catch { return unverifiedRead() }
  if (!response.ok) return problemFailure(response.status, body, requestId, readRejections, unverifiedRead)
  const value = workingDraft(body, apiId, unverifiedRead)
  if (expectedDraftId !== undefined && value.id !== expectedDraftId) return unverifiedRead()
  return value
}

export async function getCurrentWorkingDraft(apiId: string, signal?: AbortSignal): Promise<WorkingDraft> {
  if (!isManagedApiId(apiId)) return invalidInput()
  return readWorkingDraft('/api/admin/apis/' + apiId + '/working-draft', apiId, undefined, signal)
}

export async function getWorkingDraft(apiId: string, draftId: string, signal?: AbortSignal): Promise<WorkingDraft> {
  if (!isManagedApiId(apiId) || !isManagedApiId(draftId)) return invalidInput()
  return readWorkingDraft('/api/admin/apis/' + apiId + '/working-drafts/' + draftId, apiId, draftId, signal)
}

export async function createWorkingDraft(apiId: string, id: string, baseVersionNumber: number, csrf: Token): Promise<WorkingDraft> {
  if (!isManagedApiId(apiId) || !isManagedApiId(id) || !validVersion(baseVersionNumber)) return invalidInput()
  if (!hasValidCsrfToken(csrf)) throw new WorkingDraftCsrfError()
  let response: Response
  let body: unknown
  let requestId: string
  try {
    response = await fetchOnce('/api/admin/apis/' + apiId + '/working-drafts', {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      credentials: 'same-origin', cache: 'no-store', redirect: 'error',
      body: JSON.stringify({ id, baseVersionNumber }),
    })
    requestId = responseMetadata(response)
    if (!requestId) return unknownWrite('create')
    requireJsonMedia(response)
    if (response.ok && response.status !== 200 && response.status !== 201) return unknownWrite('create')
    body = await readJson(response)
  } catch { return unknownWrite('create') }
  if (!response.ok) return problemFailure(response.status, body, requestId, createRejections, () => unknownWrite('create'))
  const value = workingDraft(body, apiId, () => unknownWrite('create'))
  if (value.baseVersionNumber !== baseVersionNumber || (response.status === 201 && value.id !== id)
    || response.headers.get('Location') !== '/api/admin/apis/' + apiId + '/working-drafts/' + value.id) return unknownWrite('create')
  if (response.status === 201 && value.state !== 'EDITABLE') return unknownWrite('create')
  return value
}

function normalizeConfiguration(value: WorkingConfigurationInput): Record<string, unknown> {
  const normalized = Object.fromEntries(Object.entries(value).filter(([key, item]) =>
    item !== undefined && item !== null && !(key === 'description' && item === '')))
  if (Array.isArray(normalized.inputFields)) {
    normalized.inputFields = normalized.inputFields.map(field => Object.fromEntries(
      Object.entries(field).filter(([, item]) => item !== undefined && item !== null),
    ))
  }
  return normalized
}

function sameValue(left: unknown, right: unknown): boolean {
  if (Array.isArray(left) && Array.isArray(right)) return left.length === right.length && left.every((value, index) => sameValue(value, right[index]))
  if (typeof left === 'object' && left !== null && typeof right === 'object' && right !== null
    && !Array.isArray(left) && !Array.isArray(right)) {
    const a = Object.keys(left as Record<string, unknown>)
    const b = Object.keys(right as Record<string, unknown>)
    return a.length === b.length && a.every(key => Object.hasOwn(right, key) && sameValue((left as Record<string, unknown>)[key], (right as Record<string, unknown>)[key]))
  }
  return left === right
}

export async function saveWorkingDraft(draft: WorkingDraft, configurationValue: WorkingConfigurationInput, csrf: Token): Promise<WorkingDraft> {
  if (!isManagedApiId(draft.apiId) || !isManagedApiId(draft.id) || !validRevision(draft.revision)
    || !validVersion(draft.baseVersionNumber) || draft.state !== 'EDITABLE' || !configurationInput(configurationValue)) return invalidInput()
  if (!hasValidCsrfToken(csrf)) throw new WorkingDraftCsrfError()
  const expected = normalizeConfiguration(configurationValue)
  let response: Response
  let body: unknown
  let requestId: string
  try {
    response = await fetchOnce('/api/admin/apis/' + draft.apiId + '/working-drafts/' + draft.id, {
      method: 'PUT',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      credentials: 'same-origin', cache: 'no-store', redirect: 'error',
      body: JSON.stringify({ revision: draft.revision, configuration: configurationValue }),
    })
    requestId = responseMetadata(response)
    if (!requestId) return unknownWrite('save')
    requireJsonMedia(response)
    if (response.ok) requireExpectedStatus(response, 200)
    body = await readJson(response)
  } catch { return unknownWrite('save') }
  if (!response.ok) return problemFailure(response.status, body, requestId, updateRejections, () => unknownWrite('save'))
  const value = workingDraft(body, draft.apiId, () => unknownWrite('save'))
  if (!Number.isSafeInteger(draft.revision + 1) || value.id !== draft.id
    || value.baseVersionNumber !== draft.baseVersionNumber || value.state !== 'EDITABLE'
    || value.revision !== draft.revision + 1 || !sameValue(value.configuration, expected)) return unknownWrite('save')
  return value
}
