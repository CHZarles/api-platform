import { expect, test, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'

// 每份身份由实际登录页面和独立 Cookie 容器建立。
async function login(page: Page, username: string, password: string) {
  await page.goto('/')
  await page.getByLabel('用户名').fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '控制台' })).toBeVisible()
}

test('授予和撤销管理员均撤销两份旧会话，新登录使用当前角色', async ({ page, browser }, testInfo) => {
  const adminUsername = process.env.E2E_ADMIN_USERNAME
  const adminPassword = process.env.E2E_ADMIN_PASSWORD
  if (!adminUsername || !adminPassword) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')
  await login(page, adminUsername, adminPassword)
  const management = page.getByRole('region', { name: '用户管理' })
  const ownRow = management.getByRole('row').filter({ hasText: adminUsername })
  await expect(ownRow.getByRole('button', { name: '撤销管理员', exact: true })).toBeDisabled()
  const username = `role-${randomUUID()}`
  const password = randomUUID()
  await page.getByRole('button', { name: '创建用户' }).click()
  const form = page.getByRole('form', { name: '创建普通用户' })
  await form.getByLabel('用户名').fill(username)
  await form.getByLabel('密码', { exact: true }).fill(password)
  await form.getByRole('button', { name: '创建账号' }).click()
  await expect(page.getByRole('status')).toHaveText(`已创建普通用户 ${username}。`)
  const row = management.getByRole('row').filter({ hasText: username })
  const writes: { method: string; path: string; body: string | null }[] = []
  page.on('request', request => {
    if (['POST', 'PUT', 'PATCH', 'DELETE'].includes(request.method())) {
      writes.push({ method: request.method(), path: new URL(request.url()).pathname, body: request.postData() })
    }
  })
  const first = await browser.newContext()
  const second = await browser.newContext()
  try {
    const firstPage = await first.newPage()
    const secondPage = await second.newPage()
    await login(firstPage, username, password)
    await login(secondPage, username, password)
    const grantButton = row.getByRole('button', { name: '授予管理员', exact: true })
    const roleDialog = page.getByRole('dialog', { name: `修改 ${username} 的角色` })
    await grantButton.click()
    const confirmation = page.getByRole('form', { name: `修改 ${username} 的角色` })
    for (const close of ['取消', 'Escape', '关闭']) {
      await expect(confirmation.getByText('普通用户 → 管理员')).toBeVisible()
      if (close === 'Escape') await page.keyboard.press('Escape')
      else await roleDialog.getByRole('button', { name: close, exact: true }).click()
      await expect(roleDialog).toHaveCount(0)
      await expect(grantButton).toBeFocused()
      await expect(row.getByText('普通用户', { exact: true })).toBeVisible()
      expect(writes).toEqual([])
      await page.keyboard.press('Enter')
    }
    await confirmation.getByRole('button', { name: '确认修改角色' }).click()
    await expect(row.getByText('管理员', { exact: true })).toBeVisible()
    await expect(roleDialog).toHaveCount(0)
    await expect(row.getByRole('button', { name: '撤销管理员', exact: true })).toBeFocused()
    expect(writes).toEqual([{
      method: 'PUT', path: expect.stringMatching(/^\/api\/admin\/users\/[^/]+\/role$/), body: JSON.stringify({ role: 'ADMIN' }),
    }])
    for (const target of [firstPage, secondPage]) {
      await target.reload()
      await expect(target.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
      await login(target, username, password)
      await expect(target.getByRole('region', { name: '用户管理' })).toBeVisible()
    }
    await row.getByRole('button', { name: '撤销管理员' }).click()
    await expect(confirmation.getByText('管理员 → 普通用户')).toBeVisible()
    await confirmation.getByRole('button', { name: '确认修改角色' }).click()
    await expect(row.getByText('普通用户', { exact: true })).toBeVisible()
    await expect(roleDialog).toHaveCount(0)
    await expect(grantButton).toBeFocused()
    expect(writes).toHaveLength(2)
    expect(writes[1]).toEqual({ method: 'PUT', path: writes[0].path, body: JSON.stringify({ role: 'USER' }) })
    for (const target of [firstPage, secondPage]) {
      await target.reload()
      await expect(target.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
      await login(target, username, password)
      await expect(target.getByRole('region', { name: '用户管理' })).toHaveCount(0)
      await expect(target.getByRole('form', { name: '创建普通用户' })).toHaveCount(0)
    }
    await page.reload()
    await expect(management).toBeVisible()
    await page.screenshot({ path: testInfo.outputPath('role-revoked.png'), fullPage: true })
  } finally {
    await first.close()
    await second.close()
  }
})
