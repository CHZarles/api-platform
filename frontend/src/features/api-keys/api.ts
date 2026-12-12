import { AuthError, type Token } from '../../auth'

export type KeyMetadata = { id: string; createdAt: string; revokedAt: string | null }
export type KeyPage = { items: KeyMetadata[]; nextAfter: string | null }
export type CreatedKey = { key: KeyMetadata; secret: string }

export class KeyBoundaryError extends Error {
  constructor(readonly kind: 'invalid-input' | 'unverified-result') {
    super(kind === 'invalid-input' ? 'Key 请求参数无效。' : '暂时无法确认 Key 请求结果。')
  }
}

export class KeyRejection extends AuthError {}
export function isKeyRejection(failure: unknown, status: number, ...codes: string[]) {
  return failure instanceof KeyRejection && failure.status === status && codes.includes(failure.problem.code)
}

// Test-first checkpoint: do not mount or merge these stubs.
export async function listKeys(_after?: string, _signal?: AbortSignal): Promise<KeyPage> { throw new KeyBoundaryError('unverified-result') }
export async function getKey(_id: string, _signal?: AbortSignal): Promise<KeyMetadata> { throw new KeyBoundaryError('unverified-result') }
export async function createKey(_id: string, _csrf: Token, _signal?: AbortSignal): Promise<CreatedKey> { throw new KeyBoundaryError('unverified-result') }
export async function revokeKey(_id: string, _csrf: Token, _signal?: AbortSignal): Promise<KeyMetadata> { throw new KeyBoundaryError('unverified-result') }
