import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from 'react'
import { AuthError, csrfToken, currentIdentity, type Identity, type Token } from '../auth'

// UI owns its feedback and form lifecycle; the session boundary only reports
// the same recovery outcomes to the caller. It never retains credentials.
type SessionFeedback = {
  error: (message: string) => void
  notice: (message: string) => void
}

function errorMessage(error: unknown, fallback: string) {
  return error instanceof AuthError ? error.message : fallback
}

function useSessionState() {
  const generation = useRef(0)
  const keyScope = useRef(0)
  const [identity, setIdentity] = useState<Identity | null>(null)
  const [checking, setChecking] = useState(true)
  const [checkFailed, setCheckFailed] = useState(false)
  const [csrf, setCsrf] = useState<Token | null>(null)
  const [needsResubmit, setNeedsResubmit] = useState(false)

  // Keep the live guards private. A feature captures a scope before starting
  // work, and checks it again before using a late result or invoking recovery.
  function captureGeneration() {
    return generation.current
  }

  function isCurrentGeneration(expected: number) {
    return generation.current === expected
  }

  function captureKeyScope() {
    return keyScope.current
  }

  function isCurrentKeyScope(expectedGeneration: number, expectedKeyScope: number) {
    return isCurrentGeneration(expectedGeneration) && keyScope.current === expectedKeyScope
  }

  function invalidateKeyScope() {
    keyScope.current += 1
  }

  // Invalidate in-flight reads and callbacks even during StrictMode's
  // effect cleanup/replay. No state or token is shared between providers.
  useEffect(() => () => { generation.current += 1 }, [])

  function replaceIdentity(next: Identity | null, expectedGeneration: number) {
    if (!isCurrentGeneration(expectedGeneration)) return false
    generation.current += 1
    setIdentity(next)
    setCsrf(null)
    return true
  }

  // Read-only password outcome reconciliation can retain the current scope.
  function updateIdentity(next: Identity, expectedGeneration: number) {
    if (!isCurrentGeneration(expectedGeneration)) return false
    setIdentity(next)
    return true
  }

  async function loadToken(feedback: SessionFeedback, signedIn: boolean, afterRefresh = false, startedGeneration = captureGeneration()) {
    if (!isCurrentGeneration(startedGeneration)) return
    setCsrf(null)
    setNeedsResubmit(afterRefresh)
    try {
      const token = await csrfToken()
      if (!isCurrentGeneration(startedGeneration)) return
      setCsrf(token)
      if (afterRefresh) feedback.notice('页面验证信息已更新，请重新提交')
    } catch (failure) {
      if (!isCurrentGeneration(startedGeneration)) return
      feedback.error(errorMessage(failure, '未能获取页面验证信息，请检查连接后重试'))
      if (signedIn) feedback.notice('已登录，暂时无法提交操作，请重试获取验证信息。')
    }
  }

  async function restoreIdentity(feedback: SessionFeedback) {
    const startedGeneration = ++generation.current
    setIdentity(null)
    setCsrf(null)
    setChecking(true)
    setCheckFailed(false)
    feedback.error('')
    feedback.notice('')
    try {
      const restored = await currentIdentity()
      if (!isCurrentGeneration(startedGeneration)) return
      setIdentity(restored)
      setChecking(false)
      void loadToken(feedback, true, false, startedGeneration)
    } catch (failure) {
      if (!isCurrentGeneration(startedGeneration)) return
      // currentIdentity already verifies the structured rejection at its
      // HTTP boundary. Only a recognized actual 401 means anonymous.
      if (failure instanceof AuthError && failure.status === 401 &&
        (failure.problem.code === 'AUTHENTICATION_REQUIRED' || failure.problem.code === 'SESSION_EXPIRED')) {
        setIdentity(null)
        if (failure.problem.code === 'SESSION_EXPIRED') feedback.notice('登录已过期，请重新登录')
        void loadToken(feedback, false, false, startedGeneration)
      } else {
        setCheckFailed(true)
        feedback.error(errorMessage(failure, '未能读取登录状态，请检查连接后重试。'))
      }
    } finally {
      if (isCurrentGeneration(startedGeneration)) setChecking(false)
    }
  }

  return {
    identity, checking, checkFailed, csrf, needsResubmit,
    captureGeneration, isCurrentGeneration, captureKeyScope, isCurrentKeyScope,
    invalidateKeyScope, replaceIdentity, updateIdentity, loadToken, restoreIdentity,
  }
}

const SessionContext = createContext<ReturnType<typeof useSessionState> | null>(null)

export function SessionProvider({ children }: { children: ReactNode }) {
  const session = useSessionState()
  return <SessionContext.Provider value={session}>{children}</SessionContext.Provider>
}

export function useSession() {
  const session = useContext(SessionContext)
  if (!session) throw new Error('useSession requires SessionProvider')
  return session
}
