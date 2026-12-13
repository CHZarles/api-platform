import { expect, request, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'

test('admin current API status from historical receipt, deep link, downline and role denial', async ({ page, browser }, testInfo) => {
  const username = process.env.E2E_ADMIN_USERNAME, password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Missing isolated E2E admin configuration')
  const admin = await request.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const reader = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  try {
    const loginToken = await (await admin.get('/api/auth/csrf')).json()
    expect((await admin.post('/api/auth/login', { headers: { [loginToken.headerName]: loginToken.token }, form: { username, password } })).status()).toBe(200)
    const csrf = await (await admin.get('/api/auth/csrf')).json()
    const headers = { [csrf.headerName]: csrf.token }
    const id = randomUUID(), name = '状态核对-' + randomUUID()
    expect((await admin.post('/api/admin/api-drafts', { headers, data: {
      id, name, method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:9', upstreamPath: '/stock',
      upstreamAuth: 'NONE', inputFields: [],
    } })).status()).toBe(201)
    const publication = await admin.post('/api/admin/api-drafts/' + id + '/publication', { headers, data: { revision: 0 } })
    expect(publication.status()).toBe(200)
    const receipt = await publication.json()
    const apiId: string = receipt.apiId
    expect(apiId).not.toBe(id)
    const path = '/api/admin/apis/' + apiId
    const hash = '#/apis/' + apiId
    const historical = '#/drafts/' + id + '/publication'
    const operations: string[] = []
    page.on('request', req => {
      const pathname = new URL(req.url()).pathname
      if (pathname.startsWith('/api/admin/apis/') || pathname.startsWith('/api/invoke/')) operations.push(req.method() + ' ' + pathname)
    })

    await page.goto('/' + historical)
    await page.getByLabel('用户名', { exact: true }).fill(username)
    await page.getByLabel('密码', { exact: true }).fill(password)
    await page.getByRole('button', { name: '登录', exact: true }).click()
    const link = page.getByRole('link', { name: '查看 API 当前状态', exact: true })
    await expect(link).toHaveAttribute('href', hash)
    expect(operations).toEqual([])
    await link.click()
    const management = page.getByRole('region', { name: 'API 管理详情' })
    await expect(management.getByText('提供中', { exact: true })).toBeVisible()
    await expect(management.getByText('V1', { exact: true })).toBeVisible()
    await expect(management.getByText('/api/invoke/' + apiId, { exact: true })).toBeVisible()
    await expect(management.getByText(id, { exact: true })).toBeVisible()
    await expect(management.getByRole('link', { name: '查看首次发布回执' })).toHaveAttribute('href', historical)
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.screenshot({ path: testInfo.outputPath('management-published-desktop.png'), fullPage: true })
    await page.reload()
    await expect(management.getByText('提供中', { exact: true })).toBeVisible()
    await page.goBack()
    await expect(link).toBeVisible()
    await page.goForward()
    await expect(management.getByText('提供中', { exact: true })).toBeVisible()

    // This slice has no downline UI. Provision the change via real admin HTTP.
    const downline = await admin.post(path + '/unpublish', { headers })
    expect(downline.status()).toBe(200)
    expect((await downline.json()).status).toBe('UNPUBLISHED')
    await management.getByRole('button', { name: '重新读取状态' }).click()
    await expect(management.getByText('已下架', { exact: true })).toBeVisible()
    await expect(management.getByText('V1', { exact: true })).toBeVisible()
    await expect(management.getByRole('link', { name: '查看调用文档' })).toHaveCount(0)
    for (const width of [390, 320]) {
      await page.setViewportSize({ width, height: 844 })
      await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
      await page.screenshot({ path: testInfo.outputPath('management-unpublished-' + width + '.png'), fullPage: true })
    }
    expect(operations.length).toBeGreaterThanOrEqual(4)
    expect(operations.every(item => item === 'GET ' + path)).toBe(true)

    const account = 'status-reader-' + randomUUID(), pass = randomUUID()
    expect((await admin.post('/api/admin/users', { headers, data: { username: account, password: pass } })).status()).toBe(201)
    const other = await reader.newPage()
    const forbidden: string[] = []
    other.on('request', req => { if (new URL(req.url()).pathname.startsWith('/api/admin/')) forbidden.push(req.url()) })
    await other.goto('/' + hash)
    await other.getByLabel('用户名', { exact: true }).fill(account)
    await other.getByLabel('密码', { exact: true }).fill(pass)
    await other.getByRole('button', { name: '登录', exact: true }).click()
    await expect(other.getByText('当前账号不能管理 API。', { exact: true })).toBeVisible()
    expect(forbidden).toEqual([])
    const denied = await reader.request.get(path)
    expect(denied.status()).toBe(403)
    expect((await denied.json()).code).toBe('ADMIN_REQUIRED')
  } finally {
    await reader.close()
    await admin.dispose()
  }
})
