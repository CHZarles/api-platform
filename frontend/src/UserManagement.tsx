import { useEffect, useState } from 'react'
import { AuthError, changeAccountStatus, listAccounts, type Account, type Token } from './auth'
import { Button } from './components/ui/button'

type Props = {
  currentUserId: string
  csrf: Token | null
  recoverSession: (failure: unknown) => Promise<boolean>
  refreshToken: () => Promise<void>
  clearNotice: () => void
}

// 管理账号列表与状态操作，复用外层的登录失效和令牌恢复流程。
export function UserManagement({ currentUserId, csrf, recoverSession, refreshToken, clearNotice }: Props) {
  const [users, setUsers] = useState<Account[]>([])
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [needsCheck, setNeedsCheck] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  // 首次加载、手动刷新和未知结果核对都只读取列表，不重发写请求。
  async function loadUsers() {
    setLoading(true)
    setError('')
    try {
      setUsers((await listAccounts()).users)
      setNeedsCheck(false)
    } catch (failure) {
      if (!await recoverSession(failure)) {
        setError(failure instanceof AuthError ? failure.message : '未能读取用户列表，请检查连接后重试。')
      }
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => { void loadUsers() }, [])

  // 成功后更新当前行；结果未知先读列表，CSRF 恢复后等待用户重新提交。
  async function changeStatus(account: Account) {
    if (!csrf || busy || loading || needsCheck) return
    setBusy(true)
    clearNotice()
    setError('')
    setNotice('')
    try {
      const updated = await changeAccountStatus(account.id, !account.enabled, csrf)
      setUsers(current => current.map(user => user.id === updated.id ? updated : user))
      setNotice(`已${updated.enabled ? '重新启用' : '禁用'}用户 ${updated.username}。`)
    } catch (failure) {
      if (await recoverSession(failure)) return
      if (failure instanceof AuthError && failure.problem.code === 'CSRF_TOKEN_INVALID') {
        await refreshToken()
      } else if (!(failure instanceof AuthError) || failure.problem.code === 'ACCOUNT_STATUS_OUTCOME_UNKNOWN') {
        setNeedsCheck(true)
        setNotice('暂时无法确认操作结果，请先核对账号状态。列表只反映读取时的当前状态。')
        await loadUsers()
      } else {
        setError(failure.message)
      }
    } finally {
      setBusy(false)
    }
  }

  return (
    <section aria-labelledby="users-title" className="space-y-4 border-t border-input pt-5">
      <h2 id="users-title" className="text-lg font-semibold">用户管理</h2>
      <p className="text-sm text-muted-foreground">禁用会使该用户的全部旧会话失效。重新启用后需要重新登录。</p>
      {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
      {notice && <p role="status" className="text-sm text-muted-foreground">{notice}</p>}
      <Button disabled={loading || busy} onClick={() => void loadUsers()}>刷新用户列表</Button>
      {loading && <p role="status">正在读取用户列表…</p>}
      <div className="overflow-x-auto">
        <table className="w-full text-left text-sm" aria-labelledby="users-title">
          <thead><tr className="border-b border-input">
            <th scope="col" className="py-3 pr-3">用户名</th>
            <th scope="col" className="py-3 pr-3">角色</th>
            <th scope="col" className="py-3 pr-3">状态</th>
            <th scope="col" className="py-3">操作</th>
          </tr></thead>
          <tbody>{users.map(account => (
            <tr key={account.id} className="border-b border-input">
              <th scope="row" className="break-all py-3 pr-3 font-medium">
                {account.username}{account.id === currentUserId && <span className="block text-xs text-muted-foreground">当前账号</span>}
              </th>
              <td className="whitespace-nowrap py-3 pr-3">{account.role === 'ADMIN' ? '管理员' : '普通用户'}</td>
              <td className="whitespace-nowrap py-3 pr-3">{account.enabled ? '已启用' : '已禁用'}</td>
              <td className="min-w-24 py-3">
                <Button disabled={!csrf || busy || loading || needsCheck || account.id === currentUserId}
                  onClick={() => void changeStatus(account)}>{account.enabled ? '禁用' : '重新启用'}</Button>
              </td>
            </tr>
          ))}</tbody>
        </table>
      </div>
      {!loading && !users.length && !error && <p className="text-sm text-muted-foreground">暂无用户。</p>}
    </section>
  )
}
