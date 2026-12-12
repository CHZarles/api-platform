import { expect, test, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'

async function login(page: Page, username = process.env.E2E_ADMIN_USERNAME, password = process.env.E2E_ADMIN_PASSWORD) {
  if (!username || !password) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')
  await page.goto('/#/drafts')
  await page.getByLabel('用户名', { exact: true }).fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '控制台' })).toBeVisible()
}

async function newDraft(page: Page, name: string, description?: string) {
  await page.getByRole('link', { name: '新建 API 草稿', exact: true }).click()
  await page.getByLabel('API 名称', { exact: true }).fill(name)
  if (description !== undefined) await page.getByLabel('说明', { exact: true }).fill(description)
}

async function save(page: Page) {
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(page.getByRole('heading', { name: '草稿详情', exact: true })).toBeVisible()
  const id = new URL(page.url()).hash.slice('#/drafts/'.length)
  expect(id).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
  return id
}

// 从当前已保存详情进入编辑，等待独立修订基线就绪。
async function editDraft(page: Page) {
  await page.getByRole('link', { name: '修改草稿', exact: true }).click()
  await expect(page.getByRole('form', { name: '修改 API 草稿', exact: true })).toBeVisible()
}

// 从可见分页查找指定草稿，不假定其他场景创建的数据少于五十项。
async function openListedDraft(page: Page, name: string, id: string) {
  const drafts = page.getByRole('region', { name: 'API 草稿', exact: true })
  const entry = drafts.getByRole('link', { name: `${name} · ${id}`, exact: true })
  await expect(drafts.getByRole('link', { name: / · / }).first()).toBeVisible()
  while (await entry.count() === 0) {
    const response = page.waitForResponse(reply => new URL(reply.url()).pathname === '/api/admin/api-drafts')
    await drafts.getByRole('button', { name: '下一页草稿', exact: true }).click()
    const list = await (await response).json()
    const first = list.items[0]
    expect(first).toBeDefined()
    await expect(drafts.getByRole('link', { name: `${first.name} · ${first.id}`, exact: true })).toBeVisible()
  }
  await entry.click()
}

test('仅名称和全部配置首次保存后刷新，仍按同一编号显示全部原文', async ({ page }) => {
  await login(page)
  const name = `库存-${randomUUID()}`
  await newDraft(page, name)
  const firstId = await save(page)
  await page.reload()
  await expect(page.getByText(name, { exact: true })).toBeVisible()
  await expect(page.getByText(firstId, { exact: true })).toBeVisible()

  await newDraft(page, name, '按仓库\n查库存')
  await page.getByLabel('HTTP 方法', { exact: true }).selectOption('GET')
  await page.getByLabel('上游地址', { exact: true }).fill('http://127.0.0.1:18082')
  await page.getByLabel('上游路径', { exact: true }).fill('/stock')
  await page.getByRole('button', { name: '添加输入字段', exact: true }).click()
  await page.getByLabel('位置', { exact: true }).selectOption('QUERY')
  await page.getByLabel('字段名称', { exact: true }).fill('warehouse')
  await page.getByLabel('类型', { exact: true }).selectOption('STRING')
  await page.getByLabel('必填', { exact: true }).selectOption('false')
  await page.getByRole('button', { name: '添加输入字段', exact: true }).click()
  await page.getByLabel('上游认证', { exact: true }).selectOption('NONE')
  await page.getByLabel('超时（秒）', { exact: true }).fill('5')
  await page.getByLabel('请求示例', { exact: true }).fill('null')
  const response = '{\n "count":9007199254740993, "html":"<b>库存</b>"\n}'
  await page.getByLabel('响应示例', { exact: true }).fill(response)
  const secondId = await save(page)
  expect(secondId).not.toBe(firstId)
  await page.reload()
  const detail = page.getByRole('region', { name: 'API 草稿', exact: true })
  await expect(detail.getByText(secondId, { exact: true })).toBeVisible()
  for (const value of [name, '按仓库 查库存', 'GET', 'http://127.0.0.1:18082', '/stock', 'QUERY', 'warehouse', 'STRING', 'false', 'NONE', '5', 'null']) {
    await expect(detail.getByText(value, { exact: true })).toBeVisible()
  }
  await expect(detail.getByText(/9007199254740993/)).toHaveText(response)
  await expect(detail.locator('b')).toHaveCount(0)
  await expect(detail.getByRole('heading', { name: '字段 2', exact: true })).toBeVisible()
  await page.getByRole('link', { name: '草稿列表', exact: true }).click()
  await openListedDraft(page, name, firstId)
  await expect(page.getByText(firstId, { exact: true })).toBeVisible()
  await page.getByRole('link', { name: '草稿列表', exact: true }).click()
  await openListedDraft(page, name, secondId)
  await expect(page.getByText('按仓库 查库存', { exact: true })).toBeVisible()
  await page.getByRole('link', { name: '草稿列表', exact: true }).click()
  await openListedDraft(page, name, firstId)
  await expect(page.getByText(firstId, { exact: true })).toBeVisible()
  await expect(page.getByText('按仓库 查库存', { exact: true })).toHaveCount(0)
})

test('创建已提交但回执丢失时按原编号核对，不自动重发 POST', async ({ page }) => {
  await login(page)
  const name = `回执-${randomUUID()}`
  await newDraft(page, name)
  let postCount = 0
  let original = ''
  await page.route('**/api/admin/api-drafts', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    postCount += 1
    original = route.request().postDataJSON().id
    const receipt = await route.fetch()
    expect(receipt.status()).toBe(201)
    await route.abort('failed')
  })
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(page.getByText('已查到此编号的草稿。', { exact: true })).toBeVisible()
  await expect(page.getByText(name, { exact: true })).toBeVisible()
  expect(new URL(page.url()).hash).toBe(`#/drafts/check/${original}`)
  await page.reload()
  await expect(page.getByText('已查到此编号的草稿。', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '重新核对', exact: true }).click()
  await expect(page.getByText(name, { exact: true })).toBeVisible()
  expect(postCount).toBe(1)
})

test('刷新读取失败后可手动恢复，普通用户不能读取复制的草稿地址', async ({ page, browser }) => {
  await login(page)
  const name = `读取-${randomUUID()}`
  await newDraft(page, name, '只读恢复')
  const id = await save(page)
  const url = page.url()
  let interrupted = false
  await page.route(`**/api/admin/api-drafts/${id}`, async route => {
    if (!interrupted) { interrupted = true; return route.abort('failed') }
    await route.continue()
  })
  await page.reload()
  await expect(page.getByText('暂时无法读取草稿，请重试。', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '重新读取草稿', exact: true }).click()
  await expect(page.getByText(name, { exact: true })).toBeVisible()

  const username = `draft-user-${randomUUID()}`
  const password = randomUUID()
  await page.getByRole('link', { name: '用户管理', exact: true }).click()
  await page.getByRole('button', { name: '创建用户', exact: true }).click()
  const form = page.getByRole('form', { name: '创建普通用户', exact: true })
  await form.getByLabel('用户名', { exact: true }).fill(username)
  await form.getByLabel('密码', { exact: true }).fill(password)
  await form.getByRole('button', { name: '创建账号', exact: true }).click()
  await expect(page.getByText(`已创建普通用户 ${username}。`, { exact: true })).toBeVisible()
  const context = await browser.newContext({ baseURL: new URL(page.url()).origin })
  try {
    const colleague = await context.newPage()
    await login(colleague, username, password)
    await colleague.goto(url)
    await expect(colleague.getByText('普通用户', { exact: true })).toBeVisible()
    await expect(colleague.getByRole('heading', { name: 'API 草稿', exact: true })).toHaveCount(0)
    await expect(colleague.getByText(name, { exact: true })).toHaveCount(0)
    const response = await context.request.get(`/api/admin/api-drafts/${id}`)
    expect(response.status()).toBe(403)
    expect((await response.json()).code).toBe('ADMIN_REQUIRED')
    await page.goto(url)
    await expect(page.getByText(name, { exact: true })).toBeVisible()
  } finally { await context.close() }
})

test('缺少名称和地址格式错误均定位字段，清空地址后手动保存沿用编号', async ({ page }) => {
  await login(page)
  await newDraft(page, '')
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(page.getByLabel('API 名称', { exact: true })).toHaveAttribute('aria-invalid', 'true')
  expect(new URL(page.url()).hash).toBe('#/drafts/new')
  const name = `字段-${randomUUID()}`
  await page.getByLabel('API 名称', { exact: true }).fill(name)
  await page.getByLabel('上游地址', { exact: true }).fill('not-an-origin')
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(page.getByLabel('上游地址', { exact: true })).toHaveAttribute('aria-invalid', 'true')
  await expect(page.getByLabel('上游地址', { exact: true })).toHaveValue('not-an-origin')
  await page.getByLabel('上游地址', { exact: true }).fill('')
  const id = await save(page)
  await page.reload()
  await expect(page.getByText(name, { exact: true })).toBeVisible()
  await expect(page.getByText(id, { exact: true })).toBeVisible()
})

test('管理员被撤权后保存被拒绝并清空输入，旧草稿保留但未保存编号不存在', async ({ page, browser }) => {
  await login(page)
  const csrfResponse = await page.request.get('/api/auth/csrf')
  expect(csrfResponse.status()).toBe(200)
  const csrf = await csrfResponse.json()
  const headers = { [csrf.headerName]: csrf.token }
  const username = `draft-admin-${randomUUID()}`
  const password = randomUUID()
  const created = await page.request.post('/api/admin/users', { headers, data: { username, password } })
  expect(created.status()).toBe(201)
  const account = await created.json()
  const granted = await page.request.put(`/api/admin/users/${account.id}/role`, { headers, data: { role: 'ADMIN' } })
  expect(granted.status()).toBe(200)

  const context = await browser.newContext({ baseURL: new URL(page.url()).origin })
  try {
    const administrator = await context.newPage()
    await login(administrator, username, password)
    const retainedName = `已保存-${randomUUID()}`
    await newDraft(administrator, retainedName, '撤权前已保存的内容')
    const retainedId = await save(administrator)
    await newDraft(administrator, `未保存-${randomUUID()}`, '撤权后必须清除的输入')
    const number = await administrator.getByRole('form', { name: '新建 API 草稿', exact: true }).getByText(/^本次编号 /).innerText()
    const unsavedId = number.replace('本次编号 ', '')
    expect(unsavedId).toMatch(/^[0-9a-f-]{36}$/)

    const revoked = await page.request.put(`/api/admin/users/${account.id}/role`, { headers, data: { role: 'USER' } })
    expect(revoked.status()).toBe(200)
    const rejected = administrator.waitForResponse(response => response.url().endsWith('/api/admin/api-drafts') && response.request().method() === 'POST')
    await administrator.getByRole('button', { name: '保存草稿', exact: true }).click()
    const response = await rejected
    expect(response.status()).toBe(401)
    expect(['AUTHENTICATION_REQUIRED', 'SESSION_EXPIRED']).toContain((await response.json()).code)
    await expect(administrator.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await expect(administrator.getByRole('heading', { name: 'API 草稿', exact: true })).toHaveCount(0)
    await expect(administrator.getByLabel('API 名称', { exact: true })).toHaveCount(0)
    await expect(administrator.getByText('撤权后必须清除的输入', { exact: true })).toHaveCount(0)
    const absent = await page.request.get(`/api/admin/api-drafts/${unsavedId}`)
    expect(absent.status()).toBe(404)
    expect((await absent.json()).code).toBe('DRAFT_NOT_FOUND')
    const retained = await page.request.get(`/api/admin/api-drafts/${retainedId}`)
    expect(retained.status()).toBe(200)
    expect(await retained.json()).toMatchObject({ id: retainedId, name: retainedName, description: '撤权前已保存的内容', status: 'DRAFT' })

    await login(administrator, username, password)
    await expect(administrator.getByText('普通用户', { exact: true })).toBeVisible()
    await expect(administrator.getByRole('heading', { name: 'API 草稿', exact: true })).toHaveCount(0)
    const denied = await context.request.get(`/api/admin/api-drafts/${retainedId}`)
    expect(denied.status()).toBe(403)
    expect((await denied.json()).code).toBe('ADMIN_REQUIRED')
  } finally { await context.close() }
})

test('超长超时不发送保存，修正为 120 后保存并刷新读取', async ({ page }, testInfo) => {
  await login(page)
  const name = `超时修正-${randomUUID()}`
  await newDraft(page, name, '本地验收示例')
  let postCount = 0
  page.on('request', request => {
    if (request.url().endsWith('/api/admin/api-drafts') && request.method() === 'POST') postCount += 1
  })
  const timeout = page.getByLabel('超时（秒）', { exact: true })
  const invalid = '9'.repeat(400)
  await timeout.fill(invalid)
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(timeout).toHaveAttribute('aria-invalid', 'true')
  await expect(timeout).toHaveValue(invalid)
  await expect(page.getByText('请输入 1 至 120 的整数。', { exact: true })).toBeVisible()
  expect(postCount).toBe(0)
  await timeout.fill('120')
  const created = page.waitForResponse(response => response.url().endsWith('/api/admin/api-drafts') && response.request().method() === 'POST')
  const id = await save(page)
  expect((await created).status()).toBe(201)
  const read = page.waitForResponse(response => response.url().endsWith(`/api/admin/api-drafts/${id}`))
  await page.reload()
  expect((await read).status()).toBe(200)
  const detail = page.getByRole('region', { name: 'API 草稿', exact: true })
  for (const value of [id, name, '本地验收示例', '120']) await expect(detail.getByText(value, { exact: true })).toBeVisible()
  expect(postCount).toBe(1)
  await detail.screenshot({ path: testInfo.outputPath('draft-saved-detail.png') })
})

for (const outcome of ['收到回执', '回执丢失'] as const) {
  test(`真实 CSRF 拒绝后手动重提，${outcome}均清除旧提示并沿用编号`, async ({ page }) => {
    await login(page)
    const name = `验证恢复-${randomUUID()}`
    await newDraft(page, name, '修复后手动保存')
    const ids: string[] = []
    const oldNotice = page.getByText('页面验证信息已更新，请重新提交', { exact: true })
    await page.route('**/api/admin/api-drafts', async route => {
      if (route.request().method() !== 'POST') return route.continue()
      ids.push(route.request().postDataJSON().id)
      if (ids.length === 1) {
        const headers = { ...route.request().headers() }
        delete headers['x-csrf-token']
        const rejected = await route.fetch({ headers: { ...headers, 'X-CSRF-TOKEN': 'invalid' } })
        expect(rejected.status()).toBe(403)
        expect((await rejected.json()).code).toBe('CSRF_TOKEN_INVALID')
        return route.fulfill({ response: rejected })
      }
      await expect(oldNotice).toHaveCount(0)
      const receipt = await route.fetch()
      expect(receipt.status()).toBe(201)
      expect(await receipt.json()).toMatchObject({ id: ids[0], name, description: '修复后手动保存' })
      if (outcome === '回执丢失') return route.abort('failed')
      await route.fulfill({ response: receipt })
    })
    const refreshedToken = page.waitForResponse(response => response.url().endsWith('/api/auth/csrf') && response.request().method() === 'GET')
    await page.getByRole('button', { name: '保存草稿', exact: true }).click()
    expect((await refreshedToken).status()).toBe(200)
    await expect(page.getByText('页面验证信息已更新或待重试获取，请手动保存。', { exact: true })).toBeVisible()
    await expect(oldNotice).toBeVisible()
    await expect(page.getByLabel('API 名称', { exact: true })).toHaveValue(name)
    await expect(page.getByLabel('说明', { exact: true })).toHaveValue('修复后手动保存')
    expect(ids).toHaveLength(1)
    await page.getByRole('button', { name: '保存草稿', exact: true }).click()
    await expect(page.getByRole('heading', { name: outcome === '收到回执' ? '草稿详情' : '核对草稿', exact: true })).toBeVisible()
    if (outcome === '回执丢失') await expect(page.getByText('已查到此编号的草稿。', { exact: true })).toBeVisible()
    await expect(oldNotice).toHaveCount(0)
    expect(ids).toEqual([ids[0], ids[0]])
    const id = ids[0]
    expect(new URL(page.url()).hash).toBe(`#/drafts/${outcome === '回执丢失' ? 'check/' : ''}${id}`)
    const saved = await page.request.get(`/api/admin/api-drafts/${id}`)
    expect(saved.status()).toBe(200)
    expect(await saved.json()).toMatchObject({ id, name, description: '修复后手动保存', status: 'DRAFT' })
    const read = page.waitForResponse(response => response.url().endsWith(`/api/admin/api-drafts/${id}`))
    await page.reload()
    expect((await read).status()).toBe(200)
    await expect(page.getByText(name, { exact: true })).toBeVisible()
    await expect(page.getByText('修复后手动保存', { exact: true })).toBeVisible()
    if (outcome === '回执丢失') {
      await page.getByRole('button', { name: '重新核对', exact: true }).click()
      await expect(page.getByText('已查到此编号的草稿。', { exact: true })).toBeVisible()
    }
    await expect(oldNotice).toHaveCount(0)
    expect(ids).toEqual([id, id])
  })
}

test('原编号修改全部配置、相同内容再次保存及清除后刷新，另一同名草稿不变', async ({ page }) => {
  await login(page)
  const name = `修改-${randomUUID()}`
  await newDraft(page, name)
  const otherId = await save(page)
  await newDraft(page, name)
  const id = await save(page)
  const endpoint = `/api/admin/api-drafts/${id}`
  const initial = await page.request.get(`${endpoint}/edit`)
  expect(await initial.json()).toEqual({ draft: { id, name, status: 'DRAFT' }, revision: 0 })
  let putCount = 0
  page.on('request', request => { if (request.url().endsWith(endpoint) && request.method() === 'PUT') putCount += 1 })
  await editDraft(page)
  const updatedName = `${name}-修改`
  await page.getByLabel('API 名称', { exact: true }).fill(updatedName)
  await page.getByLabel('说明', { exact: true }).fill('完整配置\n保留原文')
  await page.getByLabel('HTTP 方法', { exact: true }).selectOption('GET')
  await page.getByLabel('上游地址', { exact: true }).fill('http://127.0.0.1:18082')
  await page.getByLabel('上游路径', { exact: true }).fill('/stock')
  await page.getByRole('button', { name: '添加输入字段', exact: true }).click()
  await page.getByLabel('位置', { exact: true }).selectOption('QUERY')
  await page.getByLabel('字段名称', { exact: true }).fill('warehouse')
  await page.getByLabel('类型', { exact: true }).selectOption('STRING')
  await page.getByLabel('必填', { exact: true }).selectOption('false')
  await page.getByRole('button', { name: '添加输入字段', exact: true }).click()
  await page.getByLabel('上游认证', { exact: true }).selectOption('NONE')
  await page.getByLabel('请求示例', { exact: true }).fill('null')
  const response = '{\n "count":9007199254740993, "html":"<b>库存</b>"\n}'
  await page.getByLabel('响应示例', { exact: true }).fill(response)
  const timeout = page.getByLabel('超时（秒）', { exact: true })
  await timeout.fill('9'.repeat(400))
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(timeout).toHaveAttribute('aria-invalid', 'true')
  await expect(timeout).toHaveValue('9'.repeat(400))
  expect(putCount).toBe(0)
  await timeout.fill('120')
  expect(await save(page)).toBe(id)
  expect(putCount).toBe(1)
  const complete = { id, name: updatedName, status: 'DRAFT', description: '完整配置\n保留原文', method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:18082', upstreamPath: '/stock', inputFields: [{ location: 'QUERY', name: 'warehouse', type: 'STRING', required: false }, {}], upstreamAuth: 'NONE', timeoutSeconds: 120, requestExample: 'null', responseExample: response }
  expect(await (await page.request.get(`${endpoint}/edit`)).json()).toEqual({ draft: complete, revision: 1 })
  expect(await (await page.request.get(endpoint)).json()).toEqual(complete)
  await page.reload()
  await expect(page.getByRole('heading', { name: '草稿详情', exact: true })).toBeVisible()
  await expect(page.getByText(/9007199254740993/)).toHaveText(response)
  await expect(page.getByText(/暂时无法确认此次修改/)).toHaveCount(0)
  expect(new URL(page.url()).hash).toBe(`#/drafts/${id}`)
  await editDraft(page)
  await expect(page.getByLabel('响应示例', { exact: true })).toHaveValue(response)
  expect(await save(page)).toBe(id)
  expect(await (await page.request.get(`${endpoint}/edit`)).json()).toEqual({ draft: complete, revision: 2 })
  await editDraft(page)
  for (const field of ['说明', '上游地址', '上游路径', '超时（秒）', '请求示例', '响应示例']) await page.getByLabel(field, { exact: true }).fill('')
  await page.getByLabel('HTTP 方法', { exact: true }).selectOption('')
  await page.getByLabel('上游认证', { exact: true }).selectOption('')
  await page.getByRole('button', { name: '移除字段 2', exact: true }).click()
  await page.getByRole('button', { name: '移除字段 1', exact: true }).click()
  expect(await save(page)).toBe(id)
  await page.reload()
  await expect(page.getByText('空定义（0 项）', { exact: true })).toBeVisible()
  expect(await (await page.request.get(`${endpoint}/edit`)).json()).toEqual({ draft: { id, name: updatedName, status: 'DRAFT', inputFields: [] }, revision: 3 })
  expect(await (await page.request.get(`/api/admin/api-drafts/${otherId}/edit`)).json()).toEqual({ draft: { id: otherId, name, status: 'DRAFT' }, revision: 0 })
  expect(putCount).toBe(3)
})

test('两个标签读取同一修订，旧修订冲突后必须对照并显式采用最新内容', async ({ page }) => {
  await login(page)
  await newDraft(page, `并发-${randomUUID()}`, '初始说明')
  const id = await save(page)
  const colleague = await page.context().newPage()
  try {
    await colleague.goto(`/#/drafts/${id}/edit`)
    await expect(colleague.getByLabel('API 名称', { exact: true })).toBeVisible()
    await editDraft(page)
    await page.getByLabel('API 名称', { exact: true }).fill('先保存的内容')
    await colleague.getByLabel('API 名称', { exact: true }).fill('冲突的本地输入')
    expect(await save(page)).toBe(id)
    let writes = 0
    colleague.on('request', request => { if (request.url().endsWith(`/api/admin/api-drafts/${id}`) && request.method() === 'PUT') writes += 1 })
    const rejected = colleague.waitForResponse(response => response.url().endsWith(`/api/admin/api-drafts/${id}`) && response.request().method() === 'PUT')
    await colleague.getByRole('button', { name: '保存草稿', exact: true }).click()
    expect((await rejected).status()).toBe(409)
    expect((await (await rejected).json()).code).toBe('DRAFT_REVISION_CONFLICT')
    await expect(colleague.getByText('草稿已被修改，请重新读取后再保存。', { exact: true })).toBeVisible()
    await expect(colleague.getByRole('button', { name: '保存草稿', exact: true })).toBeDisabled()
    await expect(colleague.getByLabel('API 名称', { exact: true })).toHaveValue('冲突的本地输入')
    await colleague.getByRole('button', { name: '重新读取草稿', exact: true }).click()
    await expect(colleague.getByText('先保存的内容', { exact: true })).toBeVisible()
    await expect(colleague.getByLabel('API 名称', { exact: true })).toHaveValue('冲突的本地输入')
    expect(writes).toBe(1)
    await colleague.getByRole('button', { name: '按最新内容重新编辑', exact: true }).click()
    await expect(colleague.getByLabel('API 名称', { exact: true })).toHaveValue('先保存的内容')
    await colleague.getByLabel('API 名称', { exact: true }).fill('对照后重新编辑')
    expect(await save(colleague)).toBe(id)
    expect(writes).toBe(2)
    expect(await (await page.request.get(`/api/admin/api-drafts/${id}/edit`)).json()).toEqual({ draft: { id, name: '对照后重新编辑', description: '初始说明', status: 'DRAFT' }, revision: 2 })
  } finally { await colleague.close() }
})

test('真实修改 200 回执丢失且之后又被修改，核对只展示当前内容并且刷新不重发', async ({ page }) => {
  await login(page)
  await newDraft(page, `未知修改-${randomUUID()}`)
  const id = await save(page)
  await editDraft(page)
  await page.getByLabel('API 名称', { exact: true }).fill('本次原始输入')
  const csrf = await (await page.request.get('/api/auth/csrf')).json()
  let writes = 0
  await page.route(`**/api/admin/api-drafts/${id}`, async route => {
    if (route.request().method() !== 'PUT') return route.continue()
    writes += 1
    const receipt = await route.fetch()
    expect(receipt.status()).toBe(200)
    expect(await receipt.json()).toMatchObject({ draft: { id, name: '本次原始输入' }, revision: 1 })
    const later = await page.request.put(`/api/admin/api-drafts/${id}`, { headers: { [csrf.headerName]: csrf.token }, data: { revision: 1, name: '之后另一管理员的保存', description: '当前内容不证明原请求结果' } })
    expect(later.status()).toBe(200)
    expect((await later.json()).revision).toBe(2)
    await route.abort('failed')
  })
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(page.getByRole('heading', { name: '核对修改结果', exact: true })).toBeVisible()
  await expect(page.getByText('之后另一管理员的保存', { exact: true })).toBeVisible()
  await expect(page.getByText(/不能据此判定此次请求结果/)).toBeVisible()
  await expect(page.getByLabel('API 名称', { exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '保存草稿', exact: true })).toHaveCount(0)
  expect(new URL(page.url()).hash).toBe(`#/drafts/${id}/check-update`)
  await page.reload()
  await expect(page.getByText('之后另一管理员的保存', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '重新核对', exact: true }).click()
  await expect(page.getByText('之后另一管理员的保存', { exact: true })).toBeVisible()
  expect(writes).toBe(1)
  await page.unroute(`**/api/admin/api-drafts/${id}`)
  await editDraft(page)
  await expect(page.getByLabel('API 名称', { exact: true })).toHaveValue('之后另一管理员的保存')
})

for (const outcome of ['收到回执', '回执丢失'] as const) {
  test(`真实修改 CSRF 拒绝后等待手动保存，${outcome}都清除旧提示并沿用修订`, async ({ page }) => {
    await login(page)
    await newDraft(page, `修改验证恢复-${randomUUID()}`)
    const id = await save(page)
    await editDraft(page)
    const name = `修订恢复-${randomUUID()}`
    await page.getByLabel('API 名称', { exact: true }).fill(name)
    const revisions: number[] = []
    const oldNotice = page.getByText('页面验证信息已更新，请重新提交', { exact: true })
    await page.route(`**/api/admin/api-drafts/${id}`, async route => {
      if (route.request().method() !== 'PUT') return route.continue()
      revisions.push(route.request().postDataJSON().revision)
      if (revisions.length === 1) {
        const headers = { ...route.request().headers() }
        delete headers['x-csrf-token']
        const rejected = await route.fetch({ headers: { ...headers, 'X-CSRF-TOKEN': 'invalid' } })
        expect(rejected.status()).toBe(403)
        expect((await rejected.json()).code).toBe('CSRF_TOKEN_INVALID')
        return route.fulfill({ response: rejected })
      }
      await expect(oldNotice).toHaveCount(0)
      const receipt = await route.fetch()
      expect(receipt.status()).toBe(200)
      expect(await receipt.json()).toEqual({ draft: { id, name, status: 'DRAFT' }, revision: 1 })
      if (outcome === '回执丢失') return route.abort('failed')
      await route.fulfill({ response: receipt })
    })
    await page.getByRole('button', { name: '保存草稿', exact: true }).click()
    await expect(page.getByText('页面验证信息已更新或待重试获取，请手动保存。', { exact: true })).toBeVisible()
    await expect(oldNotice).toBeVisible()
    await expect(page.getByLabel('API 名称', { exact: true })).toHaveValue(name)
    expect(revisions).toEqual([0])
    expect((await (await page.request.get(`/api/admin/api-drafts/${id}/edit`)).json()).revision).toBe(0)
    await page.getByRole('button', { name: '保存草稿', exact: true }).click()
    await expect(page.getByRole('heading', { name: outcome === '收到回执' ? '草稿详情' : '核对修改结果', exact: true })).toBeVisible()
    await expect(page.getByText(name, { exact: true })).toBeVisible()
    await expect(oldNotice).toHaveCount(0)
    expect(revisions).toEqual([0, 0])
    expect(new URL(page.url()).hash).toBe(`#/drafts/${id}${outcome === '回执丢失' ? '/check-update' : ''}`)
    await page.reload()
    await expect(page.getByText(name, { exact: true })).toBeVisible()
    await expect(oldNotice).toHaveCount(0)
    expect(revisions).toEqual([0, 0])
  })
}

test('编辑期间管理员撤权，真实 PUT 拒绝并清除输入，已保存原内容和修订不变', async ({ page, browser }) => {
  await login(page)
  const csrf = await (await page.request.get('/api/auth/csrf')).json()
  const headers = { [csrf.headerName]: csrf.token }
  const username = `edit-admin-${randomUUID()}`
  const password = randomUUID()
  const account = await (await page.request.post('/api/admin/users', { headers, data: { username, password } })).json()
  expect((await page.request.put(`/api/admin/users/${account.id}/role`, { headers, data: { role: 'ADMIN' } })).status()).toBe(200)
  const context = await browser.newContext({ baseURL: new URL(page.url()).origin })
  try {
    const administrator = await context.newPage()
    await login(administrator, username, password)
    const name = `撤权前-${randomUUID()}`
    await newDraft(administrator, name, '撤权前内容')
    const id = await save(administrator)
    await editDraft(administrator)
    await administrator.getByLabel('API 名称', { exact: true }).fill('撤权后不得保存的输入')
    expect((await page.request.put(`/api/admin/users/${account.id}/role`, { headers, data: { role: 'USER' } })).status()).toBe(200)
    const rejected = administrator.waitForResponse(response => response.url().endsWith(`/api/admin/api-drafts/${id}`) && response.request().method() === 'PUT')
    await administrator.getByRole('button', { name: '保存草稿', exact: true }).click()
    expect((await rejected).status()).toBe(401)
    await expect(administrator.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await expect(administrator.getByLabel('API 名称', { exact: true })).toHaveCount(0)
    await expect(administrator.getByText('撤权后不得保存的输入', { exact: true })).toHaveCount(0)
    expect(await (await page.request.get(`/api/admin/api-drafts/${id}/edit`)).json()).toEqual({ draft: { id, name, description: '撤权前内容', status: 'DRAFT' }, revision: 0 })
    await login(administrator, username, password)
    await administrator.goto(`/#/drafts/${id}/edit`)
    await expect(administrator.getByText('普通用户', { exact: true })).toBeVisible()
    await expect(administrator.getByRole('heading', { name: 'API 草稿', exact: true })).toHaveCount(0)
    expect((await context.request.get(`/api/admin/api-drafts/${id}/edit`)).status()).toBe(403)
  } finally { await context.close() }
})

// 补齐发布必填项但不保存，由调用者明确选择保存时机。
async function completePublication(page: Page, explicitTimeout = false) {
  await page.getByLabel('HTTP 方法', { exact: true }).selectOption('GET')
  await page.getByLabel('上游地址', { exact: true }).fill('http://127.0.0.1:18082')
  await page.getByLabel('上游路径', { exact: true }).fill('/stock')
  await page.getByLabel('填写输入字段定义', { exact: true }).check()
  await page.getByLabel('上游认证', { exact: true }).selectOption('NONE')
  if (explicitTimeout) await page.getByLabel('超时（秒）', { exact: true }).fill('30')
}

// 发布检查必须完成来源与版本状态读取，不能只等待页面标题。
async function publicationCheck(page: Page, id: string) {
  await page.goto(`/#/drafts/${id}/publish`)
  await expect(page.getByRole('heading', { name: '首次发布检查', exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '首次发布', exact: true })).toBeEnabled()
}

// 回执的技术信息默认收起；显式展开后保留全部原始数据断言。
async function expandReceipt(page: Page, label: '完整配置快照' | '来源与修订信息') {
  const summary = page.locator('summary').filter({ hasText: label })
  await expect(summary).toBeVisible()
  if (!await summary.evaluate(element => element.parentElement instanceof HTMLDetailsElement && element.parentElement.open)) {
    await summary.click()
  }
  await expect(summary.locator('..')).toHaveAttribute('open', '')
}

test('完整配置手动发布、同名来源分别发布、重复请求稳定且结果刷新只 GET', async ({ page }) => {
  await login(page)
  const name = `首次发布-${randomUUID()}`
  const versions: { apiId: string; sourceDraftId: string }[] = []
  for (const explicit of [false, true]) {
    await newDraft(page, name, '发布保留的说明')
    await completePublication(page, explicit)
    await page.getByLabel('请求示例', { exact: true }).fill('null')
    await page.getByLabel('响应示例', { exact: true }).fill('{"count":9007199254740993}')
    const id = await save(page)
    const endpoint = `/api/admin/api-drafts/${id}/publication`
    expect((await page.request.get(endpoint)).status()).toBe(404)
    let posts = 0
    page.on('request', request => { if (request.url().endsWith(endpoint) && request.method() === 'POST') posts += 1 })
    await publicationCheck(page, id)
    expect(posts).toBe(0)
    const receipt = page.waitForResponse(response => response.url().endsWith(endpoint) && response.request().method() === 'POST')
    await page.getByRole('button', { name: '首次发布', exact: true }).dblclick()
    expect((await receipt).status()).toBe(200)
    const version = await (await receipt).json()
    versions.push(version)
    expect(version).toMatchObject({ sourceDraftId: id, sourceRevision: 0, versionNumber: 1, configuration: { name, timeoutSeconds: 30, timeoutDefaulted: !explicit, inputFields: [] } })
    await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
    await expect(page.getByRole('heading', { name: '发布回执', exact: true })).toBeVisible()
    await expect(page.getByText('发布版本已确认', { exact: true })).toBeVisible()
    await expect(page.getByText('已确认版本存在，不代表 API 当前仍可调用。', { exact: true })).toBeVisible()
    await expect(page.getByRole('link', { name: '新建 API 草稿', exact: true })).toHaveCount(0)
    await expect(page.getByText(version.apiId, { exact: true })).toBeHidden()
    await expandReceipt(page, '完整配置快照')
    await expandReceipt(page, '来源与修订信息')
    for (const value of [id, version.apiId, name, '发布保留的说明', 'null', '{"count":9007199254740993}', explicit ? '30 秒（显式配置）' : '30 秒（默认值）']) await expect(page.getByText(value, { exact: true })).toBeVisible()
    expect(posts).toBe(1)
    expect(new URL(page.url()).hash).toBe(`#/drafts/${id}/publication`)
    await page.reload()
    await expandReceipt(page, '来源与修订信息')
    await expect(page.getByText(version.apiId, { exact: true })).toBeVisible()
    await page.getByRole('button', { name: '重新核对发布结果', exact: true }).click()
    await expandReceipt(page, '来源与修订信息')
    await expect(page.getByText(version.apiId, { exact: true })).toBeVisible()
    expect(posts).toBe(1)
    const csrf = await (await page.request.get('/api/auth/csrf')).json()
    const duplicate = await page.request.post(endpoint, { headers: { [csrf.headerName]: csrf.token }, data: { revision: 9 } })
    expect(duplicate.status()).toBe(200)
    expect(await duplicate.json()).toEqual(version)
    await page.goto(`/#/drafts/${id}`)
    await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
    await expect(page.getByRole('link', { name: '修改草稿', exact: true })).toHaveCount(0)
    await page.goto(`/#/drafts/${id}/edit`)
    await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
    await expect(page.getByLabel('API 名称', { exact: true })).toHaveCount(0)
  }
  expect(versions[0].apiId).not.toBe(versions[1].apiId)
  expect(versions[0].sourceDraftId).not.toBe(versions[1].sourceDraftId)
})

test('部分配置发布 422 后在原来源修复并保存，未保存编辑不能发布', async ({ page }) => {
  await login(page)
  const name = `发布修复-${randomUUID()}`
  await newDraft(page, name)
  const id = await save(page)
  const endpoint = `/api/admin/api-drafts/${id}`
  await publicationCheck(page, id)
  const rejected = page.waitForResponse(response => response.url().endsWith(`${endpoint}/publication`) && response.request().method() === 'POST')
  await page.getByRole('button', { name: '首次发布', exact: true }).click()
  expect((await rejected).status()).toBe(422)
  expect((await (await rejected).json()).code).toBe('DRAFT_NOT_PUBLISHABLE')
  await expect(page.getByRole('alert').filter({ hasText: 'method' })).toBeVisible()
  expect((await page.request.get(`${endpoint}/publication`)).status()).toBe(404)
  await page.getByRole('link', { name: '修改来源草稿', exact: true }).click()
  await expect(page.getByLabel('API 名称', { exact: true })).toHaveValue(name)
  await completePublication(page)
  await expect(page.getByRole('button', { name: '首次发布', exact: true })).toHaveCount(0)
  expect(await save(page)).toBe(id)
  await publicationCheck(page, id)
  const receipt = page.waitForResponse(response => response.url().endsWith(`${endpoint}/publication`) && response.request().method() === 'POST')
  await page.getByRole('button', { name: '首次发布', exact: true }).click()
  expect((await receipt).status()).toBe(200)
  expect(await (await receipt).json()).toMatchObject({ sourceDraftId: id, sourceRevision: 1 })
  await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
})

test('旧发布修订须重读主动确认，发布先完成时旧编辑 PUT 冻结', async ({ page }) => {
  await login(page)
  await newDraft(page, `发布并发-${randomUUID()}`)
  await completePublication(page)
  const id = await save(page)
  const endpoint = `/api/admin/api-drafts/${id}`
  const editor = await page.context().newPage()
  try {
    await editor.goto(`/#/drafts/${id}/edit`)
    await expect(editor.getByLabel('API 名称', { exact: true })).toBeVisible()
    await publicationCheck(page, id)
    await editor.getByLabel('说明', { exact: true }).fill('先保存的新修订')
    expect(await save(editor)).toBe(id)
    const conflict = page.waitForResponse(response => response.url().endsWith(`${endpoint}/publication`) && response.request().method() === 'POST')
    await page.getByRole('button', { name: '首次发布', exact: true }).click()
    expect((await conflict).status()).toBe(409)
    expect((await (await conflict).json()).code).toBe('DRAFT_REVISION_CONFLICT')
    await expect(page.getByText('草稿已修改，请重新查看已保存内容后再发布。', { exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: '首次发布', exact: true })).toBeDisabled()
    await page.getByRole('button', { name: '重新查看已保存内容', exact: true }).click()
    await expect(page.getByText('先保存的新修订', { exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: '首次发布', exact: true })).toBeEnabled()
    await editDraft(editor)
    await editor.getByLabel('说明', { exact: true }).fill('冻结后不得写入')
    await page.getByRole('button', { name: '首次发布', exact: true }).click()
    await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
    const frozen = editor.waitForResponse(response => response.url().endsWith(endpoint) && response.request().method() === 'PUT')
    await editor.getByRole('button', { name: '保存草稿', exact: true }).click()
    expect((await frozen).status()).toBe(409)
    expect((await (await frozen).json()).code).toBe('DRAFT_ALREADY_PUBLISHED')
    await expect(editor.getByText('此来源已形成配置版本，不能继续修改。', { exact: true })).toBeVisible()
    await expect(editor.getByRole('button', { name: '保存草稿', exact: true })).toBeDisabled()
    await editor.getByRole('link', { name: '查看配置版本', exact: true }).click()
    await expandReceipt(editor, '完整配置快照')
    await expect(editor.getByText('先保存的新修订', { exact: true })).toBeVisible()
    await expect(editor.getByText('冻结后不得写入', { exact: true })).toHaveCount(0)
    expect(await (await page.request.get(`${endpoint}/edit`)).json()).toMatchObject({ revision: 1, draft: { description: '先保存的新修订' } })
  } finally { await editor.close() }
})

test('真实发布 200 回执丢失后只 GET 原来源版本，刷新不重发', async ({ page }) => {
  await login(page)
  await newDraft(page, `发布未知-${randomUUID()}`)
  await completePublication(page)
  const id = await save(page)
  const endpoint = `/api/admin/api-drafts/${id}/publication`
  let posts = 0
  let apiId = ''
  await page.route(`**${endpoint}`, async route => {
    if (route.request().method() !== 'POST') return route.continue()
    posts += 1
    const receipt = await route.fetch()
    expect(receipt.status()).toBe(200)
    apiId = (await receipt.json()).apiId
    return route.abort('failed')
  })
  await publicationCheck(page, id)
  await page.getByRole('button', { name: '首次发布', exact: true }).click()
  await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
  await expect(page.getByText(/暂时无法确认此次发布/)).toBeVisible()
  await expandReceipt(page, '来源与修订信息')
  await expect(page.getByText(apiId, { exact: true })).toBeVisible()
  await page.reload()
  await expandReceipt(page, '来源与修订信息')
  await expect(page.getByText(apiId, { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '重新核对发布结果', exact: true }).click()
  await expandReceipt(page, '来源与修订信息')
  await expect(page.getByText(apiId, { exact: true })).toBeVisible()
  expect(posts).toBe(1)
})

test('真实发布 CSRF 403 恢复后等待主动发布，沿用原保存修订', async ({ page }) => {
  await login(page)
  await newDraft(page, `发布验证-${randomUUID()}`)
  await completePublication(page)
  const id = await save(page)
  const endpoint = `/api/admin/api-drafts/${id}/publication`
  const revisions: number[] = []
  await page.route(`**${endpoint}`, async route => {
    if (route.request().method() !== 'POST') return route.continue()
    revisions.push(route.request().postDataJSON().revision)
    if (revisions.length !== 1) return route.continue()
    const headers = { ...route.request().headers(), 'x-csrf-token': 'invalid' }
    const rejected = await route.fetch({ headers })
    expect(rejected.status()).toBe(403)
    expect((await rejected.json()).code).toBe('CSRF_TOKEN_INVALID')
    return route.fulfill({ response: rejected })
  })
  await publicationCheck(page, id)
  await page.getByRole('button', { name: '首次发布', exact: true }).click()
  await expect(page.getByText('页面验证信息已更新或待重试获取，请手动发布。', { exact: true })).toBeVisible()
  expect(revisions).toEqual([0])
  expect((await page.request.get(endpoint)).status()).toBe(404)
  await page.getByRole('button', { name: '首次发布', exact: true }).click()
  await expect(page.getByText('此来源已有配置版本 1', { exact: true })).toBeVisible()
  await expect(page.getByText('页面验证信息已更新，请重新提交', { exact: true })).toHaveCount(0)
  expect(revisions).toEqual([0, 0])
})

test('发布检查后管理员撤权，真实拒绝清空来源配置且不形成版本', async ({ page, browser }) => {
  await login(page)
  const csrf = await (await page.request.get('/api/auth/csrf')).json()
  const headers = { [csrf.headerName]: csrf.token }
  const username = `publish-admin-${randomUUID()}`
  const password = randomUUID()
  const account = await (await page.request.post('/api/admin/users', { headers, data: { username, password } })).json()
  expect((await page.request.put(`/api/admin/users/${account.id}/role`, { headers, data: { role: 'ADMIN' } })).status()).toBe(200)
  const context = await browser.newContext({ baseURL: new URL(page.url()).origin })
  try {
    const administrator = await context.newPage()
    await login(administrator, username, password)
    const name = `受保护发布-${randomUUID()}`
    await newDraft(administrator, name, '失权后清除的配置')
    await completePublication(administrator)
    const id = await save(administrator)
    await publicationCheck(administrator, id)
    expect((await page.request.put(`/api/admin/users/${account.id}/role`, { headers, data: { role: 'USER' } })).status()).toBe(200)
    const rejected = administrator.waitForResponse(response => response.url().endsWith(`/api/admin/api-drafts/${id}/publication`) && response.request().method() === 'POST')
    await administrator.getByRole('button', { name: '首次发布', exact: true }).click()
    expect((await rejected).status()).toBe(401)
    await expect(administrator.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
    await expect(administrator.getByText(name, { exact: true })).toHaveCount(0)
    await expect(administrator.getByText('失权后清除的配置', { exact: true })).toHaveCount(0)
    expect((await page.request.get(`/api/admin/api-drafts/${id}/publication`)).status()).toBe(404)
    expect(await (await page.request.get(`/api/admin/api-drafts/${id}/edit`)).json()).toMatchObject({ revision: 0, draft: { name } })
  } finally { await context.close() }
})
