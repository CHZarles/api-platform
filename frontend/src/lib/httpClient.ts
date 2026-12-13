// Transport only. Domain modules own status/code matching, DTOs and recovery.
// No logging, cache, implicit retry, replay or retained request/response errors.
export type HttpFailureKind = 'network' | 'aborted' | 'invalid-json' | 'invalid-media' | 'unexpected-status' | 'unverified-rejection'

export class HttpTransportError extends Error {
  constructor(readonly kind: HttpFailureKind, readonly status?: number) {
    super(kind)
    this.name = 'HttpTransportError'
  }
}

function aborted(failure: unknown): boolean {
  return (failure instanceof Error || failure instanceof DOMException) && failure.name === 'AbortError'
}

// Preserve the caller's exact native Fetch options, including absence of options.
// A failure (even abort) cannot prove that a write did not reach the server.
export async function fetchOnce(path: string, options?: RequestInit): Promise<Response> {
  try {
    return await fetch(path, options)
  } catch (failure) {
    throw new HttpTransportError(aborted(failure) ? 'aborted' : 'network')
  }
}

// Decoding is separate from HTTP/endpoint policy. Do not attach the native error,
// which may contain server response text, URLs or other sensitive values.
export async function readJson(response: Response): Promise<unknown> {
  try {
    return await response.json()
  } catch (failure) {
    throw new HttpTransportError(aborted(failure) ? 'aborted' : 'invalid-json', response.status)
  }
}

export function requireExpectedStatus(response: Response, expectedStatus?: number): void {
  if (expectedStatus !== undefined && response.status !== expectedStatus) {
    throw new HttpTransportError('unexpected-status', response.status)
  }
}

// Legacy JSON endpoints and stricter domain policies can opt into media checks.
// A JSON-looking body with a non-JSON media type is not a verified response.
export function requireJsonMedia(response: Response): void {
  const media = response.headers.get('Content-Type')?.split(';', 1)[0].trim().toLowerCase()
  if (media !== 'application/json') throw new HttpTransportError('invalid-media', response.status)
}
