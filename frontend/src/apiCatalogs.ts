import { apiRequest, AuthError } from './auth'

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
export type InputLocation = 'PATH' | 'QUERY' | 'BODY'
export type CatalogSummary = { apiId: string; name: string }
export type CatalogPage = { items: CatalogSummary[]; nextAfter: string | null }
export type CatalogInputField = { location: InputLocation; name: string; type: 'STRING' | 'NUMBER' | 'BOOLEAN' | 'ARRAY' | 'OBJECT'; required: boolean }
export type CatalogDetail = CatalogSummary & {
  versionNumber: number
  method: HttpMethod
  invocationPath: string
  description?: string
  inputFields: CatalogInputField[]
  requestExample?: string
  responseExample?: string
}

const methods: readonly HttpMethod[] = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE']
const fieldTypes = ['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT'] as const

// 目录地址只接受完整 UUID，不猜测或补齐编号。
export function isCatalogId(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)
}

// 网络对象只允许契约列出的成员，避免管理字段进入目录。
function record(value: unknown, required: string[], optional: string[] = []): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    && required.every(key => Object.hasOwn(value, key))
    && Object.keys(value).every(key => required.includes(key) || optional.includes(key))
}

function isFieldName(value: unknown): value is string {
  return typeof value === 'string' && Array.from(value).length >= 1 && Array.from(value).length <= 128
    && /\P{White_Space}/u.test(value) && !value.includes('\0') && !/\p{Cs}/u.test(value)
}

function isPathFieldName(value: string): boolean {
  return isFieldName(value) && value !== '.' && value !== '..'
    && !/[\/\\{}%;\p{Cc}\p{Cs}]/u.test(value)
}

function isCatalogInputField(value: unknown): value is CatalogInputField {
  return record(value, ['location', 'name', 'type', 'required'])
    && (value.location === 'PATH' || value.location === 'QUERY' || value.location === 'BODY')
    && isFieldName(value.name)
    && typeof value.type === 'string' && (fieldTypes as readonly string[]).includes(value.type)
    && typeof value.required === 'boolean'
}

// 已发布字段按 (location, name) 唯一；同名的 PATH 与 BODY/QUERY 不互相覆盖。
function validPublishedFields(method: HttpMethod, fields: unknown[]): fields is CatalogInputField[] {
  if (fields.length > 100) return false
  const allowed: readonly InputLocation[] = method === 'GET' || method === 'DELETE'
    ? ['PATH', 'QUERY'] : ['PATH', 'BODY']
  const seen = new Set<string>()
  for (const value of fields) {
    if (!isCatalogInputField(value) || !allowed.includes(value.location)
      || (value.location === 'PATH' && (!value.required || !isPathFieldName(value.name)))) return false
    const identity = value.location + '\u0000' + value.name
    if (seen.has(identity)) return false
    seen.add(identity)
  }
  return true
}

// 仅完整公共错误正文和实际状态共同确认身份拒绝或未找到。
export function isCatalogRejection(failure: unknown, status: number, ...codes: string[]) {
  if (!(failure instanceof AuthError) || failure.status !== status) return false
  const problem: unknown = failure.problem
  return record(problem, ['code', 'message'], ['request_id', 'errors'])
    && typeof problem.code === 'string' && codes.includes(problem.code) && typeof problem.message === 'string'
    && (problem.request_id === undefined || typeof problem.request_id === 'string')
    && (problem.errors === undefined || Array.isArray(problem.errors) && problem.errors.every(error =>
      record(error, ['field', 'message'], ['code']) && typeof error.field === 'string' && typeof error.message === 'string'
      && (error.code === undefined || typeof error.code === 'string')))
}

// 读取单页并在边界验证完整条目及末项游标。
export async function listCatalog(after?: string): Promise<CatalogPage> {
  if (after !== undefined && !isCatalogId(after)) throw new Error('Invalid catalog cursor')
  const value = await apiRequest<unknown>('/api/catalog' + (after ? '?after=' + after : ''), undefined, 200)
  if (!record(value, ['items', 'nextAfter']) || !Array.isArray(value.items) || value.items.length > 50
    || !value.items.every(item => record(item, ['apiId', 'name']) && isCatalogId(item.apiId) && isFieldName(item.name))
    || !value.items.every((item, index, items) => item.apiId > (index === 0 ? after ?? '' : items[index - 1].apiId))
    || !(value.nextAfter === null || isCatalogId(value.nextAfter) && value.items.length > 0 && value.nextAfter === value.items.at(-1).apiId)) {
    throw new Error('Invalid catalog page')
  }
  return value as CatalogPage
}

// 独立读取文档；只接受当前公开白名单，示例保留原文。
export async function getCatalogApi(apiId: string): Promise<CatalogDetail> {
  if (!isCatalogId(apiId)) throw new Error('Invalid catalog API ID')
  const value = await apiRequest<unknown>('/api/catalog/' + apiId, undefined, 200)
  const method = record(value, ['apiId', 'versionNumber', 'invocationPath', 'name', 'method', 'inputFields'],
    ['description', 'requestExample', 'responseExample']) && methods.includes(value.method as HttpMethod)
    ? value.method as HttpMethod : null
  if (!method || !record(value, ['apiId', 'versionNumber', 'invocationPath', 'name', 'method', 'inputFields'], ['description', 'requestExample', 'responseExample'])
    || value.invocationPath !== '/api/invoke/' + apiId
    || value.apiId !== apiId || typeof value.versionNumber !== 'number' || !Number.isInteger(value.versionNumber)
    || value.versionNumber < 1 || value.versionNumber > 2147483647 || !isFieldName(value.name)
    || !['description', 'requestExample', 'responseExample'].every(key => !Object.hasOwn(value, key) || typeof value[key] === 'string')
    || !Array.isArray(value.inputFields) || !validPublishedFields(method, value.inputFields)) {
    throw new Error('Invalid catalog detail')
  }
  return value as CatalogDetail
}
