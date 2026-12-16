import { expect, request, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'

test.use({ trace: 'off', screenshot: 'off', video: 'off' })

test('admin creates, edits and refreshes one shared working source without changing published V1', async ({ browser }) => {
  const adminUsername = process.env.E2E_ADMIN_USERNAME, adminPassword = process.env.E2E_ADMIN_PASSWORD
  if (!adminUsername || !adminPassword) throw new Error('Missing isolated E2E admin configuration')
  const admin = await request.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const adminPageContext = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const reader = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  try {
    const loginToken = await (await admin.get('/api/auth/csrf')).json()
    expect((await admin.post('/api/auth/login', {
      headers: { [loginToken.headerName]: loginToken.token }, form: { username: adminUsername, password: adminPassword },
    })).status()).toBe(200)
    const csrf = await (await admin.get('/api/auth/csrf')).json()
    const headers = { [csrf.headerName]: csrf.token }

    const initialDraftId = randomUUID()
    const originalName = '工作草稿验收-' + randomUUID()
    expect((await admin.post('/api/admin/api-drafts', { headers, data: {
      id: initialDraftId, name: originalName, method: 'GET',
      upstreamBaseUrl: 'http://127.0.0.1:9', upstreamPath: '/stock',
      upstreamAuth: 'NONE', inputFields: [],
    } })).status()).toBe(201)
    const publication = await admin.post('/api/admin/api-drafts/' + initialDraftId + '/publication', {
      headers, data: { revision: 0 },
    })
    expect(publication.status()).toBe(200)
    const receipt = await publication.json()
    const apiId: string = receipt.apiId
    expect(receipt.versionNumber).toBe(1)
    expect(receipt.sourceDraftId).toBe(initialDraftId)

    const before = await admin.get('/api/admin/apis/' + apiId)
    expect(before.status()).toBe(200)
    const originalStatus = await before.json()
    expect(originalStatus).toMatchObject({
      apiId, versionNumber: 1, sourceDraftId: initialDraftId, status: 'PUBLISHED',
    })

    const page = await adminPageContext.newPage()
    await page.goto('/#/apis/' + apiId)
    await page.getByLabel('用户名', { exact: true }).fill(adminUsername)
    await page.getByLabel('密码', { exact: true }).fill(adminPassword)
    await page.getByRole('button', { name: '登录', exact: true }).click()

    const management = page.getByRole('region', { name: 'API 管理详情' })
    const working = page.getByRole('region', { name: 'API 工作草稿' })
    await expect(management.getByText('V1', { exact: true })).toBeVisible()
    await expect(management.getByText('提供中', { exact: true })).toBeVisible()
    await expect(working.getByText('当前没有活动工作草稿')).toBeVisible()
    await working.getByRole('button', { name: '建立工作草稿', exact: true }).click()
    await expect(working.getByText('EDITABLE', { exact: true })).toBeVisible()
    await expect(working.getByText(/基准 V1 · 修订 0/)).toBeVisible()

    const editedName = originalName + '（已保存）'
    const rawExample = '{ "原始顺序": [3, 2, 1], "unicode": "库存", "enabled": false }'
    await working.getByLabel('API 名称').fill(editedName)
    await working.getByLabel('请求示例（原文保存）').fill(rawExample)
    await working.getByRole('button', { name: '保存工作草稿', exact: true }).click()
    await expect(working.getByText('已保存工作草稿。', { exact: true })).toBeVisible()
    await expect(working.getByText(/基准 V1 · 修订 1/)).toBeVisible()

    const currentWorking = await admin.get('/api/admin/apis/' + apiId + '/working-draft')
    expect(currentWorking.status()).toBe(200)
    const saved = await currentWorking.json()
    expect(saved).toMatchObject({
      apiId, baseVersionNumber: 1, revision: 1, state: 'EDITABLE',
      configuration: { name: editedName, requestExample: rawExample },
    })

    await page.reload()
    const refreshedManagement = page.getByRole('region', { name: 'API 管理详情' })
    const refreshedWorking = page.getByRole('region', { name: 'API 工作草稿' })
    await expect(refreshedManagement.getByText('V1', { exact: true })).toBeVisible()
    await expect(refreshedManagement.getByText('提供中', { exact: true })).toBeVisible()
    await expect(refreshedWorking.getByText('EDITABLE', { exact: true })).toBeVisible()
    await expect(refreshedWorking.getByText(/基准 V1 · 修订 1/)).toBeVisible()
    await expect(refreshedWorking.getByLabel('API 名称')).toHaveValue(editedName)
    await expect(refreshedWorking.getByLabel('请求示例（原文保存）')).toHaveValue(rawExample)

    const after = await admin.get('/api/admin/apis/' + apiId)
    expect(after.status()).toBe(200)
    expect(await after.json()).toEqual(originalStatus)
    const originalReceipt = await admin.get('/api/admin/apis/' + apiId + '/publications/' + initialDraftId)
    expect(originalReceipt.status()).toBe(200)
    expect(await originalReceipt.json()).toEqual(receipt)

    const ordinaryUsername = 'working-reader-' + randomUUID(), ordinaryPassword = randomUUID()
    expect((await admin.post('/api/admin/users', {
      headers, data: { username: ordinaryUsername, password: ordinaryPassword },
    })).status()).toBe(201)
    const readerPage = await reader.newPage()
    await readerPage.goto('/#/apis/' + apiId)
    await readerPage.getByLabel('用户名', { exact: true }).fill(ordinaryUsername)
    await readerPage.getByLabel('密码', { exact: true }).fill(ordinaryPassword)
    await readerPage.getByRole('button', { name: '登录', exact: true }).click()
    await expect(readerPage.getByRole('alert').getByText('当前账号不能管理 API。', { exact: true })).toBeVisible()
    await expect(readerPage.getByRole('region', { name: 'API 管理详情' })).toHaveCount(0)
    const denied = await reader.request.get('/api/admin/apis/' + apiId + '/working-draft')
    expect(denied.status()).toBe(403)
    expect((await denied.json()).code).toBe('ADMIN_REQUIRED')

    const publicDetail = await reader.request.get('/api/catalog/' + apiId)
    expect(publicDetail.status()).toBe(200)
    expect(await publicDetail.json()).toMatchObject({ apiId, name: originalName, versionNumber: 1 })
  } finally {
    await adminPageContext.close()
    await reader.close()
    await admin.dispose()
  }
})
