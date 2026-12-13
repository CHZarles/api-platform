import { act, cleanup, renderHook } from '@testing-library/react'
import { afterEach, expect, test, vi } from 'vitest'
import { SessionProvider, useSession } from './SessionProvider'
import type { Identity } from '../auth'

const identity: Identity = {
  user: { id: 'new-user', username: 'reader', role: 'USER' },
  expiresAt: '2026-12-14T00:00:00Z',
  mustChangePassword: false,
}

function pendingResponse() {
  let resolve!: (response: Response) => void
  const promise = new Promise<Response>(done => { resolve = done })
  return { promise, resolve }
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

test('provider rejects stale token results and callbacks after identity replacement', async () => {
  const old = pendingResponse()
  const next = pendingResponse()
  const fetchMock = vi.fn()
    .mockReturnValueOnce(old.promise)
    .mockReturnValueOnce(next.promise)
  vi.stubGlobal('fetch', fetchMock)
  const feedback = { error: vi.fn(), notice: vi.fn() }
  const { result } = renderHook(() => useSession(), { wrapper: SessionProvider })
  const oldSession = result.current
  const oldGeneration = oldSession.captureGeneration()
  const oldKeyScope = oldSession.captureKeyScope()
  let oldRead!: Promise<void>
  await act(async () => {
    oldRead = oldSession.loadToken(feedback, false, true, oldGeneration)
  })
  await act(async () => {
    expect(result.current.replaceIdentity(identity, oldGeneration)).toBe(true)
    expect(oldSession.replaceIdentity(null, oldGeneration)).toBe(false)
    expect(oldSession.updateIdentity({ ...identity, mustChangePassword: true }, oldGeneration)).toBe(false)
  })
  const currentGeneration = result.current.captureGeneration()
  let newRead!: Promise<void>
  await act(async () => {
    newRead = result.current.loadToken(feedback, true, false, currentGeneration)
  })
  await act(async () => {
    next.resolve(Response.json({ headerName: 'X-CSRF-TOKEN', token: 'new-token' }))
    await newRead
  })
  await act(async () => {
    old.resolve(Response.json({ headerName: 'X-CSRF-TOKEN', token: 'old-token' }))
    await oldRead
  })
  expect(result.current.identity).toEqual(identity)
  expect(result.current.csrf?.token).toBe('new-token')
  expect(result.current.needsResubmit).toBe(false)
  expect(oldSession.isCurrentKeyScope(oldGeneration, oldKeyScope)).toBe(false)
  expect(feedback.notice).not.toHaveBeenCalled()
  expect(feedback.error).not.toHaveBeenCalled()
  expect(fetchMock.mock.calls.map(([path]) => path)).toEqual(['/api/auth/csrf', '/api/auth/csrf'])
})

test('logout-start Key scope invalidation and provider teardown are independent of writes', () => {
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)
  const first = renderHook(() => useSession(), { wrapper: SessionProvider })
  const second = renderHook(() => useSession(), { wrapper: SessionProvider })
  const session = first.result.current
  const generation = session.captureGeneration()
  const keyScope = session.captureKeyScope()
  const secondGeneration = second.result.current.captureGeneration()
  const secondKeyScope = second.result.current.captureKeyScope()

  act(() => session.invalidateKeyScope())
  expect(session.isCurrentGeneration(generation)).toBe(true)
  expect(session.isCurrentKeyScope(generation, keyScope)).toBe(false)
  first.unmount()
  expect(session.isCurrentGeneration(generation)).toBe(false)
  expect(second.result.current.isCurrentKeyScope(secondGeneration, secondKeyScope)).toBe(true)
  expect(fetchMock).not.toHaveBeenCalled()
})
