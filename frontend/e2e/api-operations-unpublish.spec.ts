import { expect, request, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'

test('admin explicitly unpublishes API from management detail and ordinary catalog hides it', async ({ page, browser }) => {
  const username = process.env.E2E_ADMIN_USERNAME, password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Missing isolated E2E admin configuration')
  const admin = await request.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const reader = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  try {
    const loginToken = await (await admin.get('/api/auth/csrf')).json()
    expect((await admin.post('/api/auth/login', { headers: { [loginToken.headerName]: loginToken.token }, form: { username, password } })).status()).toBe(200)
    const csrf = await (await admin.get('/api/auth/csrf')).json()
    const headers = { [csrf.headerName]: csrf.token }
    const id = randomUUID()
    expect((await admin.post('/api/admin/api-drafts', { headers, data: {
      id, name: '下架验收-' + randomUUID(), method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:9',
      upstreamPath: '/unpublish', upstreamAuth: 'NONE', inputFields: [],
    } })).status()).toBe(201)
    const publication = await admin.post('/api/admin/api-drafts/' + id + '/publication', { headers, data: { revision: 0 } })
    expect(publication.status()).toBe(200)
    const receipt = await publication.json()
    const apiId: string = receipt.apiId
    const path = '/api/admin/apis/' + apiId
    const hash = '#/apis/' + apiId
    let unpublishPosts = 0
    page.on('request', request => {
      if (request.method() === 'POST' && new URL(request.url()).pathname === path + '/unpublish') unpublishPosts += 1
    })

    await page.goto('/#/drafts/' + id + '/publication')
    await page.getByLabel('用户名', { exact: true }).fill(username)
    await page.getByLabel('密码', { exact: true }).fill(password)
    await page.getByRole('button', { name: '登录', exact: true }).click()
    await page.getByRole('link', { name: '查看 API 当前状态', exact: true }).click()
    const management = page.getByRole('region', { name: 'API 管理详情' })
    await expect(management.getByText('提供中', { exact: true })).toBeVisible()
    await page.getByRole('button', { name: '下架 API', exact: true }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog.getByText(apiId, { exact: true })).toBeVisible()
    expect(unpublishPosts).toBe(0)
    await dialog.getByRole('button', { name: '确认下架 API', exact: true }).click()
    await expect(management.getByText('已下架', { exact: true })).toBeVisible()
    expect(unpublishPosts).toBe(1)
    await expect(management.getByRole('button', { name: '下架 API' })).toHaveCount(0)
    const current = await admin.get(path)
    expect(current.status()).toBe(200)
    expect((await current.json()).status).toBe('UNPUBLISHED')

    const ordinary = 'unpublish-reader-' + randomUUID(), pass = randomUUID()
    expect((await admin.post('/api/admin/users', { headers, data: { username: ordinary, password: pass } })).status()).toBe(201)
    const catalog = await reader.newPage()
    await catalog.goto('/#/catalog')
    await catalog.getByLabel('用户名', { exact: true }).fill(ordinary)
    await catalog.getByLabel('密码', { exact: true }).fill(pass)
    await catalog.getByRole('button', { name: '登录', exact: true }).click()
    await expect(catalog.getByRole('region', { name: 'API 目录' }).getByText(apiId, { exact: true })).toHaveCount(0)
    const hidden = await reader.request.get('/api/catalog/' + apiId)
    expect(hidden.status()).toBe(404)
    expect((await hidden.json()).code).toBe('CATALOG_API_NOT_FOUND')
  } finally {
    await reader.close()
    await admin.dispose()
  }
})
