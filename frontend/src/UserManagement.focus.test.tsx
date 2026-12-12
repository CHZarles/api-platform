import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import { UserManagement } from './UserManagement'

const administrator = { id: '1', username: 'admin', role: 'ADMIN' as const, enabled: true }
const colleague = { id: '2', username: 'alice', role: 'USER' as const, enabled: true }
const token = { headerName: 'X-CSRF-TOKEN', token: 'focus-test-token' }
const dialogs = [
  {
    action: '授予管理员', title: '修改 alice 的角色', confirmation: '确认修改角色',
    returnedAction: '撤销管理员', method: 'PUT', path: '/api/admin/users/2/role', body: { role: 'ADMIN' },
  },
  {
    action: '重置密码', title: '重置 alice 的密码', confirmation: '确认重置密码',
    returnedAction: '重置密码', method: 'POST', path: '/api/admin/users/2/reset-password',
    body: { temporaryPassword: 'temporary-for-focus' },
  },
] as const

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

function managementPage() {
  const fetchMock = vi.fn(async (path: string, options?: RequestInit) => {
    if (path === '/api/admin/users' && !options) return Response.json({ users: [administrator, colleague] })
    if (path === '/api/admin/users/2/role' && options?.method === 'PUT') {
      return Response.json({ ...colleague, role: 'ADMIN' })
    }
    if (path === '/api/admin/users/2/reset-password' && options?.method === 'POST') {
      return new Response(null, { status: 204 })
    }
    throw new Error(`Unexpected request: ${options?.method ?? 'GET'} ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  const props = {
    currentUserId: administrator.id,
    csrf: token,
    externalBusy: false,
    recoverSession: vi.fn(async () => false),
    refreshToken: vi.fn(async () => {}),
    clearNotice: vi.fn(),
    onWriteBlockedChange: vi.fn(),
  }
  return { fetchMock, props, ...render(<UserManagement {...props} />) }
}

test.each(dialogs.flatMap(dialog => ['Escape', '取消', '关闭'].map(close => ({ ...dialog, close }))))(
  '$action 确认框通过 $close 关闭后返回键盘触发按钮且不写入',
  async ({ action, title, close }) => {
    const { fetchMock } = managementPage()
    const user = userEvent.setup()
    const row = within(await screen.findByRole('row', { name: /alice/ }))
    const trigger = row.getByRole('button', { name: action })
    for (let i = 0; i < 10 && document.activeElement !== trigger; i += 1) await user.tab()
    expect(document.activeElement).toBe(trigger)
    await user.keyboard('{Enter}')
    const dialog = await screen.findByRole('dialog', { name: title })
    expect(dialog.contains(document.activeElement)).toBe(true)
    if (close === 'Escape') await user.keyboard('{Escape}')
    else await user.click(within(dialog).getByRole('button', { name: close }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: title })).toBeNull())
    await waitFor(() => expect(document.activeElement).toBe(trigger))
    expect(fetchMock.mock.calls.filter(([, options]) => options?.method)).toHaveLength(0)
  },
)

test.each(dialogs)('$action 确认成功后聚焦当前行操作且只发送一次写入', async dialog => {
  const { fetchMock } = managementPage()
  const user = userEvent.setup()
  const row = within(await screen.findByRole('row', { name: /alice/ }))
  await user.click(row.getByRole('button', { name: dialog.action }))
  if (dialog.method === 'POST') await user.type(screen.getByLabelText('临时密码'), dialog.body.temporaryPassword)
  await user.click(screen.getByRole('button', { name: dialog.confirmation }))
  await waitFor(() => expect(screen.queryByRole('dialog', { name: dialog.title })).toBeNull())
  await waitFor(() => expect(document.activeElement).toBe(row.getByRole('button', { name: dialog.returnedAction })))
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method)).toEqual([
    [dialog.path, expect.objectContaining({
      method: dialog.method,
      body: JSON.stringify(dialog.body),
      headers: { 'Content-Type': 'application/json', [token.headerName]: token.token },
    })],
  ])
})

test.each(dialogs)('$action 打开期间切换窄屏后，关闭返回账号搜索框', async ({ action, title }) => {
  const media = { matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }
  vi.stubGlobal('matchMedia', vi.fn(() => media))
  const { fetchMock } = managementPage()
  const user = userEvent.setup()
  const row = within(await screen.findByRole('row', { name: /alice/ }))
  const trigger = row.getByRole('button', { name: action })
  await user.click(trigger)
  await screen.findByRole('dialog', { name: title })
  act(() => {
    media.matches = true
    media.addEventListener.mock.calls[0][1]()
  })
  expect(trigger.isConnected).toBe(false)
  await user.keyboard('{Escape}')
  await waitFor(() => expect(screen.queryByRole('dialog', { name: title })).toBeNull())
  await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('searchbox', { name: '搜索用户名' })))
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method)).toHaveLength(0)
})

test.each(dialogs)('$action 触发按钮变为禁用后，Escape 返回账号搜索框', async ({ action, title }) => {
  const { fetchMock, props, rerender } = managementPage()
  const user = userEvent.setup()
  const row = within(await screen.findByRole('row', { name: /alice/ }))
  const trigger = row.getByRole<HTMLButtonElement>('button', { name: action })
  await user.click(trigger)
  await screen.findByRole('dialog', { name: title })
  rerender(<UserManagement {...props} externalBusy />)
  expect(trigger.disabled).toBe(true)
  await user.keyboard('{Escape}')
  await waitFor(() => expect(screen.queryByRole('dialog', { name: title })).toBeNull())
  await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('searchbox', { name: '搜索用户名' })))
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method)).toHaveLength(0)
})

test('轮流关闭角色和密码弹窗时，各自返回本次触发按钮', async () => {
  const { fetchMock } = managementPage()
  const user = userEvent.setup()
  const row = within(await screen.findByRole('row', { name: /alice/ }))
  for (const dialog of [dialogs[0], dialogs[1], dialogs[0]]) {
    const trigger = row.getByRole('button', { name: dialog.action })
    await user.click(trigger)
    await screen.findByRole('dialog', { name: dialog.title })
    await user.keyboard('{Escape}')
    await waitFor(() => expect(screen.queryByRole('dialog', { name: dialog.title })).toBeNull())
    await waitFor(() => expect(document.activeElement).toBe(trigger))
  }
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method)).toHaveLength(0)
})

test.each(dialogs)('$action 确认后登录失效，关闭弹窗不抢走新页面焦点', async dialog => {
  const { fetchMock, props, rerender } = managementPage()
  const user = userEvent.setup()
  const row = within(await screen.findByRole('row', { name: /alice/ }))
  fetchMock.mockResolvedValueOnce(Response.json({ code: 'AUTHENTICATION_REQUIRED', message: '请重新登录' }, { status: 401 }))
  props.recoverSession.mockImplementation(async () => {
    rerender(<><button autoFocus>重新登录</button><button>帮助</button></>)
    return true
  })
  await user.click(row.getByRole('button', { name: dialog.action }))
  if (dialog.method === 'POST') await user.type(screen.getByLabelText('临时密码'), dialog.body.temporaryPassword)
  await user.click(screen.getByRole('button', { name: dialog.confirmation }))
  await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('button', { name: '重新登录' })))
  await user.tab()
  expect(document.activeElement).toBe(screen.getByRole('button', { name: '帮助' }))
  expect(props.recoverSession).toHaveBeenCalledTimes(1)
  expect(fetchMock.mock.calls.filter(([, options]) => options?.method)).toHaveLength(1)
})
