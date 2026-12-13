import { expect, request, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { createServer } from 'node:http'

test.use({ trace: 'off', screenshot: 'off', video: 'off' })

test('admin explicitly unpublishes API from management detail and ordinary catalog hides it', async ({ page, browser }) => {
  const username = process.env.E2E_ADMIN_USERNAME, password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Missing isolated E2E admin configuration')
  const admin = await request.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const reader = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  let secret = ''
  let upstreamCalls = 0
  const upstream = createServer((_incoming, outgoing) => {
    upstreamCalls += 1
    outgoing.setHeader('Content-Type', 'application/json')
    outgoing.end('{\"accepted\":true}')
  })
  await new Promise<void>(resolve => upstream.listen(0, '127.0.0.1', resolve))
  const upstreamAddress = upstream.address()
  if (!upstreamAddress || typeof upstreamAddress === 'string') throw new Error('Missing isolated upstream address')
  try {
    const loginToken = await (await admin.get('/api/auth/csrf')).json()
    expect((await admin.post('/api/auth/login', { headers: { [loginToken.headerName]: loginToken.token }, form: { username, password } })).status()).toBe(200)
    const csrf = await (await admin.get('/api/auth/csrf')).json()
    const headers = { [csrf.headerName]: csrf.token }
    const id = randomUUID()
    expect((await admin.post('/api/admin/api-drafts', { headers, data: {
      id, name: '下架验收-' + randomUUID(), method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:' + upstreamAddress.port,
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

    const ordinary = 'unpublish-reader-' + randomUUID(), pass = randomUUID()
    expect((await admin.post('/api/admin/users', { headers, data: { username: ordinary, password: pass } })).status()).toBe(201)
    const catalog = await reader.newPage()
    await catalog.goto('/#/catalog')
    await catalog.getByLabel('用户名', { exact: true }).fill(ordinary)
    await catalog.getByLabel('密码', { exact: true }).fill(pass)
    await catalog.getByRole('button', { name: '登录', exact: true }).click()
    await expect(catalog.getByRole('region', { name: 'API 目录' }).getByText(apiId, { exact: true })).toBeVisible()
    const keyCsrf = await (await reader.request.get('/api/auth/csrf')).json()
    const keyId = randomUUID()
    const createdKey = await reader.request.post('/api/keys', {
      headers: { [keyCsrf.headerName]: keyCsrf.token }, data: { id: keyId },
    })
    expect(createdKey.status()).toBe(201)
    const keyResult = await createdKey.json()
    expect(keyResult.key.id).toBe(keyId)
    expect(typeof keyResult.secret === 'string' && /^apk_[A-Za-z0-9_-]{43}$/.test(keyResult.secret)).toBe(true)
    secret = keyResult.secret
    const beforeUnpublish = await reader.request.get('/api/invoke/' + apiId, {
      headers: { Authorization: 'Bearer ' + secret },
    })
    expect(beforeUnpublish.status()).toBe(200)
    expect(beforeUnpublish.headers()['x-api-response-source']).toBe('upstream')
    expect(upstreamCalls).toBe(1)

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

    const refreshedCatalog = await reader.request.get('/api/catalog')
    expect(refreshedCatalog.status()).toBe(200)
    const refreshedItems = (await refreshedCatalog.json()).items
    expect(Array.isArray(refreshedItems)).toBe(true)
    expect(refreshedItems.some((item: { apiId: string }) => item.apiId === apiId)).toBe(false)
    await catalog.reload()
    await expect(catalog.getByText('暂无已发布 API', { exact: true })).toBeVisible()
    await expect(catalog.getByRole('region', { name: 'API 目录' }).getByText(apiId, { exact: true })).toHaveCount(0)
    const hidden = await reader.request.get('/api/catalog/' + apiId)
    expect(hidden.status()).toBe(404)
    expect((await hidden.json()).code).toBe('CATALOG_API_NOT_FOUND')
    const afterUnpublish = await reader.request.get('/api/invoke/' + apiId, {
      headers: { Authorization: 'Bearer ' + secret },
    })
    expect(afterUnpublish.status()).toBe(404)
    expect((await afterUnpublish.json()).code).toBe('INVOCATION_API_NOT_FOUND')
    expect(afterUnpublish.headers()['x-api-response-source']).toBe('platform')
    expect(afterUnpublish.headers()['x-api-id']).toBeUndefined()
    expect(afterUnpublish.headers()['x-api-version']).toBeUndefined()
    expect(upstreamCalls).toBe(1)
  } finally {
    await reader.close()
    secret = ''
    await admin.dispose()
    await new Promise<void>(resolve => upstream.close(() => resolve()))
  }
})
