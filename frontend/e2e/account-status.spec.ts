import { expect, test, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'

// 每个浏览器上下文通过页面登录，避免用接口直接构造认证状态。
async function login(page: Page, username: string, password: string) {
  await page.goto('/')
  await page.getByLabel('用户名').fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '控制台' })).toBeVisible()
}

test('管理员网页禁用与启用用户，已访问和未访问的旧会话均失效', async ({ page, browser }, testInfo) => {
  const adminUsername = process.env.E2E_ADMIN_USERNAME
  const adminPassword = process.env.E2E_ADMIN_PASSWORD
  if (!adminUsername || !adminPassword) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')
  await login(page, adminUsername, adminPassword)
  const management = page.getByRole('region', { name: '用户管理' })
  const ownRow = management.getByRole('row').filter({ has: page.getByRole('rowheader', { name: `${adminUsername} 当前账号`, exact: true }) })
  await expect(ownRow.getByRole('button', { name: '禁用', exact: true })).toBeDisabled()

  const username = `status-${randomUUID()}`
  const password = randomUUID()
  await page.getByRole('button', { name: '创建用户' }).click()
  const form = page.getByRole('form', { name: '创建普通用户' })
  await form.getByLabel('用户名').fill(username)
  await form.getByLabel('密码', { exact: true }).fill(password)
  await form.getByRole('button', { name: '创建账号' }).click()
  await expect(page.getByRole('status')).toHaveText(`已创建普通用户 ${username}。`)
  const row = management.getByRole('row').filter({ hasText: username })
  await expect(row.getByText('已启用', { exact: true })).toBeVisible()

  const active = await browser.newContext()
  const dormant = await browser.newContext()
  const fresh = await browser.newContext()
  try {
    const activePage = await active.newPage()
    const dormantPage = await dormant.newPage()
    await login(activePage, username, password)
    await login(dormantPage, username, password)
    await expect(activePage.getByRole('region', { name: '用户管理' })).toHaveCount(0)
    await expect(activePage.getByRole('form', { name: '创建普通用户' })).toHaveCount(0)

    await row.getByRole('button', { name: '禁用', exact: true }).click()
    await expect(management.getByRole('status')).toHaveText(`已禁用用户 ${username}。`)
    await expect(row.getByText('已禁用', { exact: true })).toBeVisible()
    await page.screenshot({ path: testInfo.outputPath('administrator-disabled.png'), fullPage: true })
    await activePage.reload()
    await expect(activePage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await activePage.getByLabel('用户名').fill(username)
    await activePage.getByLabel('密码', { exact: true }).fill(password)
    await activePage.getByRole('button', { name: '登录', exact: true }).click()
    await expect(activePage.getByRole('alert')).toHaveText('无法登录，请检查用户名、密码或联系管理员')

    await row.getByRole('button', { name: '重新启用', exact: true }).click()
    await expect(management.getByRole('status')).toHaveText(`已重新启用用户 ${username}。`)
    await dormantPage.reload()
    await expect(dormantPage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    const freshPage = await fresh.newPage()
    await login(freshPage, username, password)
    await expect(freshPage.locator('dl').getByText(username, { exact: true })).toBeVisible()
    await page.setViewportSize({ width: 390, height: 844 })
    await page.screenshot({ path: testInfo.outputPath('administrator-mobile-enabled.png'), fullPage: true })
  } finally {
    await active.close()
    await dormant.close()
    await fresh.close()
  }
})
