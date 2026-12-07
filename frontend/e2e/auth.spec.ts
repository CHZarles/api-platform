import { expect, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'

test('管理员登录后可刷新恢复身份并退出', async ({ page }) => {
  const username = process.env.E2E_ADMIN_USERNAME
  const password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')

  await page.goto('/')
  await page.getByLabel('用户名').fill(username)
  await page.getByLabel('密码', { exact: true }).fill(`${password}-wrong`)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('alert')).toHaveText('无法登录，请检查用户名、密码或联系管理员')

  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '控制台' })).toBeVisible()
  await expect(page.locator('dl').getByText(username, { exact: true })).toBeVisible()
  await page.reload()
  await expect(page.locator('dl').getByText(username, { exact: true })).toBeVisible()

  await page.getByRole('button', { name: '退出登录' }).click()
  await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
  await page.reload()
  await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
})

test('管理员创建账号后，普通用户可在独立会话登录', async ({ page, browser }) => {
  const adminUsername = process.env.E2E_ADMIN_USERNAME
  const adminPassword = process.env.E2E_ADMIN_PASSWORD
  if (!adminUsername || !adminPassword) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')

  await page.goto('/')
  await page.getByLabel('用户名').fill(adminUsername)
  await page.getByLabel('密码', { exact: true }).fill(adminPassword)
  await page.getByRole('button', { name: '登录', exact: true }).click()

  const username = `colleague-${randomUUID()}`
  const password = randomUUID()
  const form = page.getByRole('form', { name: '创建普通用户' })
  await expect(form.getByLabel('密码')).toHaveValue('')
  await form.getByLabel('用户名').fill(username)
  await form.getByLabel('密码').fill(password)
  await form.getByRole('button', { name: '创建账号' }).click()
  await expect(page.getByRole('status')).toHaveText(`已创建普通用户 ${username}。`)
  await expect(form.getByLabel('密码')).toHaveValue('')

  const colleague = await browser.newContext()
  try {
    const colleaguePage = await colleague.newPage()
    await colleaguePage.goto(page.url())
    await expect(colleaguePage.getByRole('heading', { name: '登录' })).toBeVisible()
    await colleaguePage.getByLabel('用户名').fill(username)
    await colleaguePage.getByLabel('密码', { exact: true }).fill(password)
    await colleaguePage.getByRole('button', { name: '登录', exact: true }).click()
    await expect(colleaguePage.getByRole('heading', { name: '控制台' })).toBeVisible()
    await expect(colleaguePage.getByText(username, { exact: true })).toBeVisible()
    await expect(colleaguePage.getByText('普通用户', { exact: true })).toBeVisible()
    await expect(colleaguePage.getByRole('form', { name: '创建普通用户' })).toHaveCount(0)

    await page.reload()
    await expect(page.locator('dl').getByText(adminUsername, { exact: true })).toBeVisible()
    await expect(form).toBeVisible()
  } finally {
    await colleague.close()
  }
})
