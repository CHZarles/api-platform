import { apiRequest, AuthError } from './auth'

export type CatalogSummary = { apiId: string; name: string }
export type CatalogPage = { items: CatalogSummary[]; nextAfter: string | null }
export type CatalogInputField = { location: 'QUERY'; name: string; type: 'STRING' | 'NUMBER' | 'BOOLEAN' | 'ARRAY' | 'OBJECT'; required: boolean }
export type CatalogDetail = CatalogSummary & {
  versionNumber: number
  method: 'GET'
  invocationPath: string
  description?: string
  inputFields: CatalogInputField[]
  requestExample?: string
  responseExample?: string
}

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
  const value = await apiRequest<unknown>(`/api/catalog${after ? `?after=${after}` : ''}`, undefined, 200)
  if (!record(value, ['items', 'nextAfter']) || !Array.isArray(value.items) || value.items.length > 50
    || !value.items.every(item => record(item, ['apiId', 'name']) && isCatalogId(item.apiId) && typeof item.name === 'string')
    || !value.items.every((item, index, items) => item.apiId > (index === 0 ? after ?? '' : items[index - 1].apiId))
    || !(value.nextAfter === null || isCatalogId(value.nextAfter) && value.items.length > 0 && value.nextAfter === value.items.at(-1).apiId)) {
    throw new Error('Invalid catalog page')
  }
  return value as CatalogPage
}

// 独立读取文档；示例保留原文，不解析后重新序列化。
export async function getCatalogApi(apiId: string): Promise<CatalogDetail> {
  if (!isCatalogId(apiId)) throw new Error('Invalid catalog API ID')
  const value = await apiRequest<unknown>(`/api/catalog/${apiId}`, undefined, 200)
  if (!record(value, ['apiId', 'versionNumber', 'invocationPath', 'name', 'method', 'inputFields'], ['description', 'requestExample', 'responseExample'])
    || value.invocationPath !== `/api/invoke/${apiId}`
    || value.apiId !== apiId || typeof value.versionNumber !== 'number' || !Number.isInteger(value.versionNumber)
    || value.versionNumber < 1 || value.versionNumber > 2147483647 || typeof value.name !== 'string' || value.method !== 'GET'
    || !['description', 'requestExample', 'responseExample'].every(key => !Object.hasOwn(value, key) || typeof value[key] === 'string')
    || !Array.isArray(value.inputFields) || !value.inputFields.every(field => record(field, ['location', 'name', 'type', 'required'])
      && field.location === 'QUERY' && typeof field.name === 'string' && typeof field.type === 'string' && ['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT'].includes(field.type)
      && typeof field.required === 'boolean')) throw new Error('Invalid catalog detail')
  return value as CatalogDetail
}
