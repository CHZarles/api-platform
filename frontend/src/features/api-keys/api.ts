import { AuthError, type Token } from '../../auth'
import { fetchOnce, readJson } from '../../lib/httpClient'

export type KeyMetadata = { id: string; createdAt: string; revokedAt: string | null }
export type KeyPage = { items: KeyMetadata[]; nextAfter: string | null }
export type CreatedKey = { key: KeyMetadata; secret: string }

export class KeyBoundaryError extends Error {
  constructor(readonly kind: 'invalid-input' | 'unverified-result') {
    super(kind === 'invalid-input' ? 'Key 请求参数无效。' : '暂时无法确认 Key 请求结果。')
  }
}

// 仅由本模块构造匹配契约的拒绝；与现有 AuthError 身份恢复兼容。
export class KeyRejection extends AuthError {}
export function isKeyRejection(failure: unknown, status: number, ...codes: string[]) {
  return failure instanceof KeyRejection && failure.status === status && codes.includes(failure.problem.code)
}

export function isKeyId(value: unknown): value is string {
  return typeof value === 'string' && value.length === 36
    && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)
}

function requireId(id: unknown): asserts id is string {
  if (!isKeyId(id)) throw new KeyBoundaryError('invalid-input')
}

function unverified(): never { throw new KeyBoundaryError('unverified-result') }

function record(value: unknown, required: string[], optional: string[] = []): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    && required.every(key => Object.hasOwn(value, key))
    && Object.keys(value).every(key => required.includes(key) || optional.includes(key))
}

// 服务端 UTC Instant 文本保留原精度；拒绝 Date 自动归一化的无效日期。
function isUtcInstant(value: unknown): value is string {
  if (typeof value !== 'string') return false
  const match = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.exec(value)
  if (!match || match[0] !== value) return false
  const milliseconds = Date.parse(value)
  return Number.isFinite(milliseconds) && new Date(milliseconds).toISOString().slice(0, 19) === value.slice(0, 19)
}

function isMetadata(value: unknown): value is KeyMetadata {
  return record(value, ['id', 'createdAt', 'revokedAt']) && isKeyId(value.id)
    && isUtcInstant(value.createdAt) && (value.revokedAt === null || isUtcInstant(value.revokedAt))
}

function metadata(value: unknown, id: string): KeyMetadata {
  if (!isMetadata(value) || value.id !== id) return unverified()
  return value
}

// Base64url 必须规范编码；末尾非零填充位、填充字符和其他字符均拒绝。
function isSecret(value: unknown): value is string {
  if (typeof value !== 'string' || value.length !== 47 || !/^apk_[A-Za-z0-9_-]{43}$/.test(value)) return false
  const encoded = value.slice(4)
  try {
    const bytes = atob(encoded.replace(/-/g, '+').replace(/_/g, '/') + '=')
    return bytes.length === 32 && btoa(bytes).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '') === encoded
  } catch { return false }
}

type Operation = 'list' | 'detail' | 'create' | 'revoke'
type Rejection = readonly [status: number, code: string, message: string]

const common: readonly Rejection[] = [
  [400, 'INVALID_REQUEST', 'Key 请求格式有误。'],
  [401, 'AUTHENTICATION_REQUIRED', '登录已失效，请重新登录。'],
  [401, 'SESSION_EXPIRED', '登录已过期，请重新登录。'],
  [403, 'PASSWORD_CHANGE_REQUIRED', '请先完成密码修改。'],
  [403, 'FORBIDDEN', '当前账号不能管理个人 Key。'],
  [503, 'SESSION_READ_FAILED', '暂时无法读取登录状态。'],
  [503, 'ACCOUNT_STATUS_READ_FAILED', '暂时无法读取账号状态。'],
]
const notFound: Rejection = [404, 'KEY_NOT_FOUND', '本次未查到 Key。']
const readFailed: Rejection = [503, 'KEY_READ_FAILED', '暂时无法读取 Key，请稍后重试。']
const write: readonly Rejection[] = [
  [403, 'CSRF_TOKEN_INVALID', '页面验证信息已失效，请更新后主动操作。'],
  [413, 'KEY_BODY_TOO_LARGE', '请求正文超出大小限制。'],
]
const operationErrors: Record<Operation, readonly Rejection[]> = {
  list: [readFailed],
  detail: [readFailed, notFound],
  create: [...write,
    [415, 'UNSUPPORTED_MEDIA_TYPE', '请求内容类型有误。'],
    [409, 'KEY_ID_EXISTS', '编号已存在，本次未创建。'],
    [503, 'KEY_CREATE_FAILED', '本次 Key 未保存，请稍后重试。'],
    [503, 'KEY_CREATE_OUTCOME_UNKNOWN', '暂时无法确认此次创建，请按原编号核对。'],
  ],
  revoke: [...write, notFound,
    [503, 'KEY_REVOKE_FAILED', '本次撤销未生效，请读取后重试。'],
    [503, 'KEY_REVOKE_OUTCOME_UNKNOWN', '暂时无法确认此次撤销，请按原编号核对。'],
  ],
}

function rejection(operation: Operation, status: number, body: unknown): never {
  if (!record(body, ['code', 'message', 'request_id'], ['errors'])
    || typeof body.code !== 'string' || typeof body.message !== 'string'
    || typeof body.request_id !== 'string' || !/\P{White_Space}/u.test(body.request_id)
    || (body.errors !== undefined && (!Array.isArray(body.errors) || !body.errors.every(error =>
      record(error, ['field', 'message'], ['code']) && typeof error.field === 'string'
      && typeof error.message === 'string' && (error.code === undefined || typeof error.code === 'string'))))) return unverified()
  const known = [...common, ...operationErrors[operation]].find(entry => entry[0] === status && entry[1] === body.code)
  if (!known) return unverified()
  // 不保留原始消息、请求编号、字段错误或异常 cause，避免把异常回应里的凭证带入 UI/诊断。
  throw new KeyRejection({ code: known[1], message: known[2] }, known[0])
}

function readHeaders() { return new Headers({ Accept: 'application/json' }) }

// 身份契约固定返回 X-CSRF-TOKEN；不接受缺失、异常头名或会被浏览器裁剪的值。
function writeHeaders(csrf: Token, json = false): Headers {
  if (!record(csrf, ['headerName', 'token']) || typeof csrf.headerName !== 'string'
    || csrf.headerName.toLowerCase() !== 'x-csrf-token' || typeof csrf.token !== 'string'
    || csrf.token.length === 0 || csrf.token !== csrf.token.trim() || /[\x00-\x1f\x7f]/.test(csrf.token)) {
    throw new KeyBoundaryError('invalid-input')
  }
  const value = readHeaders()
  try { value.set(csrf.headerName, csrf.token) }
  catch { throw new KeyBoundaryError('invalid-input') }
  if (json) value.set('Content-Type', 'application/json')
  return value
}

// 同源、禁止重定向和缓存。每次操作最多一次 fetch，不返回原始 Response 或错误正文。
async function request(path: string, operation: Operation, status: number, init: RequestInit, expectedLocation?: string): Promise<unknown> {
  let response: Response
  let body: unknown
  try {
    response = await fetchOnce(path, { ...init, credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
    const contentType = response.headers.get('Content-Type')?.trim() ?? ''
    const noStore = response.headers.get('Cache-Control')?.split(',').some(directive => directive.trim().toLowerCase() === 'no-store')
    if (response.redirected || !noStore || !/^application\/json(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?$/i.test(contentType)) return unverified()
    if (response.ok && (response.status !== status || (expectedLocation !== undefined && response.headers.get('Location') !== expectedLocation))) return unverified()
    body = await readJson(response)
  } catch { return unverified() }
  if (!response.ok) return rejection(operation, response.status, body)
  return body
}

export async function listKeys(after?: string, signal?: AbortSignal): Promise<KeyPage> {
  if (after !== undefined) requireId(after)
  const value = await request('/api/keys' + (after === undefined ? '' : '?after=' + after), 'list', 200, { headers: readHeaders(), signal })
  if (!record(value, ['items', 'nextAfter']) || !Array.isArray(value.items) || value.items.length > 50) return unverified()
  const items: KeyMetadata[] = []
  let previous = after ?? ''
  for (const item of value.items) {
    if (!isMetadata(item) || item.id <= previous) return unverified()
    items.push(item)
    previous = item.id
  }
  if (value.nextAfter !== null && (!isKeyId(value.nextAfter) || items.length === 0 || value.nextAfter !== previous)) return unverified()
  return { items, nextAfter: value.nextAfter }
}

export async function getKey(id: string, signal?: AbortSignal): Promise<KeyMetadata> {
  requireId(id)
  return metadata(await request('/api/keys/' + id, 'detail', 200, { headers: readHeaders(), signal }), id)
}

export async function createKey(id: string, csrf: Token, signal?: AbortSignal): Promise<CreatedKey> {
  requireId(id)
  const value = await request('/api/keys', 'create', 201, {
    method: 'POST', headers: writeHeaders(csrf, true), body: JSON.stringify({ id }), signal,
  }, '/api/keys/' + id)
  if (!record(value, ['key', 'secret']) || !isMetadata(value.key) || value.key.id !== id
    || value.key.revokedAt !== null || !isSecret(value.secret)) return unverified()
  // 完整值只返回给当前调用者；后续 UI 必须遵循一次性展示与生命周期隔离。
  return { key: value.key, secret: value.secret }
}

export async function revokeKey(id: string, csrf: Token, signal?: AbortSignal): Promise<KeyMetadata> {
  requireId(id)
  const value = metadata(await request('/api/keys/' + id + '/revoke', 'revoke', 200, {
    method: 'POST', headers: writeHeaders(csrf), signal,
  }), id)
  if (value.revokedAt === null) return unverified()
  return value
}
