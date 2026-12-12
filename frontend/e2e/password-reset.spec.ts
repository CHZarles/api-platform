import { expect, test, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'

// 登录使用实际表单，不在测试中直接写身份或会话存储。
async function signIn(page: Page, username: string, password: string) {
  await page.getByLabel('用户名').fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
}

test('管理员重置后旧会话失效，用户完成强制改密并用新密码重新登录', async ({ page, browser }, testInfo) => {
  const adminUsername = process.env.E2E_ADMIN_USERNAME
  const adminPassword = process.env.E2E_ADMIN_PASSWORD
  if (!adminUsername || !adminPassword) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')
  await page.goto('/')
  await signIn(page, adminUsername, adminPassword)
  // 开户表单位于“创建用户”弹窗内，先打开弹窗再定位表单。
  await page.getByRole('button', { name: '创建用户' }).click()
  const form = page.getByRole('form', { name: '创建普通用户' })
  const username = `reset-${randomUUID()}`
  const original = randomUUID()
  const temporary = randomUUID()
  const newPassword = randomUUID()
  await form.getByLabel('用户名').fill(username)
  await form.getByLabel('密码', { exact: true }).fill(original)
  await form.getByRole('button', { name: '创建账号' }).click()
  await expect(page.getByRole('status')).toHaveText(`已创建普通用户 ${username}。`)
  const management = page.getByRole('region', { name: '用户管理' })
  const row = management.getByRole('row').filter({ hasText: username })
  // 重置表单在弹窗内，弹窗由 portal 渲染到 body，不在“用户管理”区域里，需按弹窗名称定位。
  const resetDialog = page.getByRole('dialog', { name: `重置 ${username} 的密码` })
  const writes: { method: string; path: string; body: string | null }[] = []
  page.on('request', request => {
    if (['POST', 'PUT', 'PATCH', 'DELETE'].includes(request.method())) {
      writes.push({ method: request.method(), path: new URL(request.url()).pathname, body: request.postData() })
    }
  })
  const first = await browser.newContext()
  const second = await browser.newContext()
  try {
    const userPage = await first.newPage()
    const otherPage = await second.newPage()
    await userPage.goto('/')
    await otherPage.goto('/')
    await signIn(userPage, username, original)
    await signIn(otherPage, username, original)
    await expect(userPage.getByRole('heading', { name: '控制台' })).toBeVisible()
    const resetButton = row.getByRole('button', { name: '重置密码', exact: true })
    await resetButton.click()
    for (const close of ['取消', 'Escape', '关闭']) {
      await expect(resetDialog.getByLabel('临时密码')).toHaveValue('')
      await resetDialog.getByLabel('临时密码').fill(temporary)
      if (close === 'Escape') await page.keyboard.press('Escape')
      else await resetDialog.getByRole('button', { name: close, exact: true }).click()
      await expect(resetDialog).toHaveCount(0)
      await expect(resetButton).toBeFocused()
      expect(writes).toEqual([])
      await page.keyboard.press('Enter')
    }
    await expect(resetDialog.getByLabel('临时密码')).toHaveValue('')
    await resetDialog.getByLabel('临时密码').fill(temporary)
    await resetDialog.getByRole('button', { name: '确认重置密码' }).click()
    await expect(management.getByRole('status')).toContainText(`已重置用户 ${username}`)
    await expect(resetDialog).toHaveCount(0)
    await expect(resetButton).toBeFocused()
    expect(writes).toEqual([{
      method: 'POST', path: expect.stringMatching(/^\/api\/admin\/users\/[^/]+\/reset-password$/),
      body: JSON.stringify({ temporaryPassword: temporary }),
    }])
    await userPage.reload()
    await otherPage.reload()
    await expect(userPage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await expect(otherPage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await signIn(userPage, username, original)
    await expect(userPage.getByRole('alert')).toHaveText('无法登录，请检查用户名、密码或联系管理员')
    await signIn(userPage, username, temporary)
    await signIn(otherPage, username, temporary)
    await expect(userPage.getByRole('heading', { name: '设置新密码' })).toBeVisible()
    await userPage.reload()
    await expect(userPage.getByRole('heading', { name: '设置新密码' })).toBeVisible()
    await expect(userPage.getByRole('region', { name: '用户管理' })).toHaveCount(0)
    await userPage.screenshot({ path: testInfo.outputPath('forced-password-change.png'), fullPage: true })
    await userPage.getByLabel('新密码', { exact: true }).fill(newPassword)
    await userPage.getByRole('button', { name: '设置新密码' }).click()
    await expect(userPage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await otherPage.reload()
    await expect(otherPage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await signIn(otherPage, username, temporary)
    await expect(otherPage.getByRole('alert')).toHaveText('无法登录，请检查用户名、密码或联系管理员')
    await signIn(userPage, username, newPassword)
    await expect(userPage.getByRole('heading', { name: '控制台' })).toBeVisible()
    await expect(userPage.locator('dl').getByText(username, { exact: true })).toBeVisible()
    await expect(page.getByRole('region', { name: '用户管理' })).toBeVisible()
    if (process.env.E2E_SESSION_FAULTS === 'true') {
      const nextTemporary = randomUUID()
      const nextPassword = randomUUID()
      await row.getByRole('button', { name: '重置密码', exact: true }).click()
      await resetDialog.getByLabel('临时密码').fill(nextTemporary)
      await resetDialog.getByRole('button', { name: '确认重置密码' }).click()
      await expect(management.getByRole('status')).toContainText(`已重置用户 ${username}`)
      await userPage.reload()
      await signIn(userPage, username, nextTemporary)
      await expect(userPage.getByRole('heading', { name: '设置新密码' })).toBeVisible()
      const originalCookie = (await first.cookies()).find(cookie => cookie.name === 'SESSION')?.value
      await userPage.route('**/api/auth/change-password', async route => {
        await route.continue({ headers: { ...route.request().headers(), 'X-Test-Session-Fault': 'DELETE' } })
      }, { times: 1 })
      await userPage.getByLabel('新密码', { exact: true }).fill(nextPassword)
      await userPage.getByRole('button', { name: '设置新密码' }).click()
      await expect(userPage.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
      expect((await first.cookies()).find(cookie => cookie.name === 'SESSION')?.value).toBe(originalCookie)
      let loginCount = 0
      userPage.on('request', request => { if (request.url().endsWith('/api/auth/login')) loginCount += 1 })
      // 不刷新或访问 /me，直接使用残留 Cookie 登录；页面不得自动重试密码写入。
      const rejected = userPage.waitForResponse(response => response.url().endsWith('/api/auth/login'))
      await signIn(userPage, username, nextPassword)
      expect((await rejected).status()).toBe(401)
      await expect(userPage.getByRole('status')).toHaveText('登录已失效，请重新登录')
      await expect(userPage.getByLabel('密码', { exact: true })).toHaveValue('')
      expect(loginCount).toBe(1)
      await signIn(userPage, username, nextPassword)
      await expect(userPage.getByRole('heading', { name: '控制台' })).toBeVisible()
      expect(loginCount).toBe(2)
    }
  } finally {
    await first.close()
    await second.close()
  }
})
