import { expect, request, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { createServer } from 'node:http'

test.use({ trace: 'off', screenshot: 'off', video: 'off' })

const baseURL = 'http://127.0.0.1:4173'

// Never use Playwright's APIRequestContext for bearer-authenticated calls:
// its failure call log can include Authorization headers. Native fetch is not
// attached to Playwright request diagnostics; transport errors are redacted.
async function invokeWithSecret(apiId: string, secret: string) {
  try {
    return await fetch(baseURL + '/api/invoke/' + apiId, {
      headers: { Authorization: 'Bearer ' + secret }, redirect: 'error', cache: 'no-store',
    })
  } catch {
    throw new Error('Key invocation transport verification failed (credential omitted)')
  }
}

test('admin explicitly archives an unpublished API while identity, history and invocation boundaries remain intact', async ({ page, browser }) => {
  const username = process.env.E2E_ADMIN_USERNAME, password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Missing isolated E2E admin configuration')
  const admin = await request.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const reader = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  let secret = ''
  let upstreamCalls = 0
  const upstream = createServer((_incoming, outgoing) => {
    upstreamCalls += 1
    outgoing.setHeader('Content-Type', 'application/json')
    outgoing.end('{"accepted":true}')
  })
  await new Promise<void>(resolve => upstream.listen(0, '127.0.0.1', resolve))
  const upstreamAddress = upstream.address()
  if (!upstreamAddress || typeof upstreamAddress === 'string') throw new Error('Missing isolated upstream address')
  try {
    const loginToken = await (await admin.get('/api/auth/csrf')).json()
    expect((await admin.post('/api/auth/login', {
      headers: { [loginToken.headerName]: loginToken.token }, form: { username, password },
    })).status()).toBe(200)
    const csrf = await (await admin.get('/api/auth/csrf')).json()
    const headers = { [csrf.headerName]: csrf.token }
    const draftId = randomUUID()
    expect((await admin.post('/api/admin/api-drafts', { headers, data: {
      id: draftId, name: '归档验收-' + randomUUID(), method: 'GET',
      upstreamBaseUrl: 'http://127.0.0.1:' + upstreamAddress.port,
      upstreamPath: '/archive', upstreamAuth: 'NONE', inputFields: [],
    } })).status()).toBe(201)
    const publication = await admin.post('/api/admin/api-drafts/' + draftId + '/publication', {
      headers, data: { revision: 0 },
    })
    expect(publication.status()).toBe(200)
    const receipt = await publication.json()
    const apiId: string = receipt.apiId
    const apiPath = '/api/admin/apis/' + apiId

    const ordinary = 'archive-reader-' + randomUUID(), pass = randomUUID()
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
    const beforeArchive = await invokeWithSecret(apiId, secret)
    expect(beforeArchive.status()).toBe(200)
    expect(beforeArchive.headers()['x-api-response-source']).toBe('upstream')
    expect(upstreamCalls).toBe(1)

    const unpublish = await admin.post(apiPath + '/unpublish', { headers })
    expect(unpublish.status()).toBe(200)
    expect((await unpublish.json()).status).toBe('UNPUBLISHED')

    let archivePosts = 0
    page.on('request', outgoing => {
      if (outgoing.method() === 'POST' && new URL(outgoing.url()).pathname === apiPath + '/archive') archivePosts += 1
    })
    await page.goto('/#/apis/' + apiId)
    await page.getByLabel('用户名', { exact: true }).fill(username)
    await page.getByLabel('密码', { exact: true }).fill(password)
    await page.getByRole('button', { name: '登录', exact: true }).click()
    const management = page.getByRole('region', { name: 'API 管理详情' })
    await expect(management.getByText('已下架', { exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: '归档 API', exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: '下架 API', exact: true })).toHaveCount(0)
    await page.getByRole('button', { name: '归档 API', exact: true }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog.getByText(apiId, { exact: true })).toBeVisible()
    expect(archivePosts).toBe(0)
    await dialog.getByRole('button', { name: '确认归档 API', exact: true }).click()
    await expect(management.getByText('已归档', { exact: true })).toBeVisible()
    expect(archivePosts).toBe(1)
    await expect(page.getByRole('button', { name: '归档 API', exact: true })).toHaveCount(0)
    await expect(page.getByRole('button', { name: '下架 API', exact: true })).toHaveCount(0)
    const current = await admin.get(apiPath)
    expect(current.status()).toBe(200)
    expect((await current.json()).status).toBe('ARCHIVED')

    const oldReceipt = await admin.get('/api/admin/api-drafts/' + draftId + '/publication')
    expect(oldReceipt.status()).toBe(200)
    const retained = await oldReceipt.json()
    expect(retained.apiId).toBe(apiId)
    expect(retained.versionNumber).toBe(1)

    const catalogResponse = await reader.request.get('/api/catalog')
    expect(catalogResponse.status()).toBe(200)
    const items = (await catalogResponse.json()).items
    expect(Array.isArray(items)).toBe(true)
    expect(items.some((item: { apiId: string }) => item.apiId === apiId)).toBe(false)
    await catalog.reload()
    await expect(catalog.getByText('暂无已发布 API', { exact: true })).toBeVisible()
    const hidden = await reader.request.get('/api/catalog/' + apiId)
    expect(hidden.status()).toBe(404)
    expect((await hidden.json()).code).toBe('CATALOG_API_NOT_FOUND')
    const afterArchive = await invokeWithSecret(apiId, secret)
    expect(afterArchive.status()).toBe(404)
    expect((await afterArchive.json()).code).toBe('INVOCATION_API_NOT_FOUND')
    expect(afterArchive.headers()['x-api-response-source']).toBe('platform')
    expect(afterArchive.headers()['x-api-id']).toBeUndefined()
    expect(afterArchive.headers()['x-api-version']).toBeUndefined()
    expect(upstreamCalls).toBe(1)
  } finally {
    await reader.close()
    secret = ''
    await admin.dispose()
    await new Promise<void>(resolve => upstream.close(() => resolve()))
  }
})
