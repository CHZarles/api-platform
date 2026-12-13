import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from './App'
import { AppShell } from './components/AppShell'

const identity = { user: { id: '1', username: 'admin', role: 'ADMIN' as const }, expiresAt: '2027-01-01T00:00:00Z', mustChangePassword: false }
const token = { headerName: 'X-CSRF-TOKEN', token: 'workspace-test-token' }

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', '/')
})

test('管理员打开草稿工作区时不挂载开户表单或用户列表，切回用户管理后才读取账号', async () => {
  window.history.replaceState(null, '', '/#/drafts')
  const fetchMock = vi.fn((path: string) => {
    if (path === '/api/auth/me') return Promise.resolve(Response.json(identity))
    if (path === '/api/auth/csrf') return Promise.resolve(Response.json(token))
    if (path === '/api/admin/api-drafts') return Promise.resolve(Response.json({ items: [], nextAfter: null }))
    if (path === '/api/admin/users') return Promise.resolve(Response.json({ users: [] }))
    throw new Error(`Unexpected request ${path}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  render(<App />)
  await screen.findByRole('heading', { name: 'API 草稿' })
  expect(screen.queryByRole('heading', { name: '创建普通用户' })).toBeNull()
  expect(screen.queryByRole('heading', { name: '用户管理' })).toBeNull()
  expect(fetchMock.mock.calls.some(([path]) => path === '/api/admin/users')).toBe(false)
  await userEvent.setup().click(screen.getByRole('link', { name: '用户管理' }))
  await screen.findByRole('heading', { name: '用户管理' })
  await userEvent.setup().click(screen.getByRole('button', { name: '创建用户' }))
  await screen.findByRole('heading', { name: '创建普通用户' })
  await waitFor(() => expect(fetchMock.mock.calls.some(([path]) => path === '/api/admin/users')).toBe(true))
  expect(screen.queryByRole('heading', { name: 'API 草稿' })).toBeNull()
})

test('普通用户的控制台提供目录与个人 Key 导航', () => {
  const ordinary = { ...identity, user: { id: '2', username: 'reader', role: 'USER' as const } }
  render(<AppShell identity={ordinary} activeSection="catalog" logoutDisabled={false} onLogout={() => {}}><p>目录内容</p></AppShell>)
  expect(screen.getByRole('link', { name: 'API 目录' }).getAttribute('href')).toBe('#/catalog')
  expect(screen.getByRole('link', { name: 'API Keys' }).getAttribute('href')).toBe('#/keys')
  expect(screen.queryByRole('link', { name: '用户管理' })).toBeNull()
  expect(screen.queryByRole('link', { name: 'API 草稿管理' })).toBeNull()
})

test('导航弹层可由键盘关闭，选择工作区后关闭并更新地址', async () => {
  const user = userEvent.setup()
  render(<AppShell identity={identity} activeSection="drafts" logoutDisabled={false} onLogout={() => {}}><p>草稿内容</p></AppShell>)
  await user.click(screen.getByRole('button', { name: '打开导航' }))
  await screen.findByRole('dialog')
  await user.keyboard('{Escape}')
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  await user.click(screen.getByRole('button', { name: '打开导航' }))
  await user.click(within(await screen.findByRole('dialog')).getByRole('link', { name: '用户管理' }))
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  expect(window.location.hash).toBe('#/users')
})

test('退出按钮保留调用方的禁用约束', async () => {
  const logout = vi.fn()
  const view = render(<AppShell identity={identity} activeSection="users" logoutDisabled onLogout={logout}><p>用户内容</p></AppShell>)
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: '退出登录' }))
  expect(logout).not.toHaveBeenCalled()
  view.rerender(<AppShell identity={identity} activeSection="users" logoutDisabled={false} onLogout={logout}><p>用户内容</p></AppShell>)
  await user.click(screen.getByRole('button', { name: '退出登录' }))
  expect(logout).toHaveBeenCalledTimes(1)
})

test.each([
  ['ADMIN', '运营管理中心', '平台管理', ['API 草稿管理', '用户管理', 'API 目录']],
  ['USER', '开发者中心', '开发者服务', ['API 目录', 'API Keys']],
] as const)('角色工作区 %s 只展示已交付导航及正确分组', (role, title, group, labels) => {
  const current = { ...identity, user: { ...identity.user, role } }
  render(<AppShell identity={current} activeSection="catalog" logoutDisabled={false} onLogout={() => {}}><p>目录内容</p></AppShell>)
  const nav = screen.getByRole('navigation', { name: '主导航' })
  expect(screen.getByText(title)).toBeTruthy()
  expect(within(nav).getByText(group)).toBeTruthy()
  expect(within(nav).getAllByRole('link').map(link => link.textContent?.trim())).toEqual(labels)
  expect(within(nav).getByRole('link', { name: 'API 目录' }).getAttribute('aria-current')).toBe('page')
  if (role === 'ADMIN') expect(within(nav).queryByRole('link', { name: 'API Keys' })).toBeNull()
  else expect(within(nav).getByRole('link', { name: 'API Keys' }).getAttribute('href')).toBe('#/keys')
})
