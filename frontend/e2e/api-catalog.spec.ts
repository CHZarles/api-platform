import { expect, request, test, type APIRequestContext, type Browser, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { createServer } from 'node:http'

let admin: APIRequestContext
let headers: Record<string, string>

// 通过独立管理员 Cookie 准备业务数据，不写数据库或调用内部服务。
test.beforeAll(async () => {
  const username = process.env.E2E_ADMIN_USERNAME
  const password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Set E2E_ADMIN_USERNAME and E2E_ADMIN_PASSWORD')
  admin = await request.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const csrf = await (await admin.get('/api/auth/csrf')).json()
  const login = await admin.post('/api/auth/login', { headers: { [csrf.headerName]: csrf.token }, form: { username, password } })
  expect(login.status()).toBe(200)
  const token = await (await admin.get('/api/auth/csrf')).json()
  headers = { [token.headerName]: token.token }
})

test.afterAll(async () => { await admin?.dispose() })

// 开立正常普通用户，供独立浏览器会话登录。
async function reader() {
  const username = `catalog-${randomUUID()}`
  const password = randomUUID()
  const created = await admin.post('/api/admin/users', { headers, data: { username, password } })
  expect(created.status()).toBe(201)
  return { ...(await created.json()), username, password }
}

// 保存并发布最小完整配置，平台编号只取发布回执，不从来源编号推断。
async function publish(name: string, optional: Record<string, unknown> = {}) {
  const id = randomUUID()
  const saved = await admin.post('/api/admin/api-drafts', { headers, data: {
    id, name, method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:9', upstreamPath: '/private-catalog-origin',
    upstreamAuth: 'NONE', inputFields: [], ...optional,
  } })
  expect(saved.status()).toBe(201)
  const published = await admin.post(`/api/admin/api-drafts/${id}/publication`, { headers, data: { revision: 0 } })
  expect(published.status()).toBe(200)
  return { sourceId: id, ...(await published.json()) }
}

// 保留详情 hash 完成登录，等待身份恢复后才断言目录内容。
async function login(page: Page, username: string, password: string, hash = '') {
  await page.goto(`/${hash}`)
  await page.getByLabel('用户名', { exact: true }).fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '控制台', exact: true })).toBeVisible()
}

// 每个普通用户使用独立 Cookie，不复用管理员上下文。
async function userPage(browser: Browser, account: Awaited<ReturnType<typeof reader>>, hash = '') {
  const context = await browser.newContext({ baseURL: 'http://127.0.0.1:4173' })
  const page = await context.newPage()
  await login(page, account.username, account.password, hash)
  return { context, page }
}

// 只通过可见分页链接寻找条目，允许在已有测试数据的独立库中重复验收。
async function openCatalogEntry(page: Page, name: string, apiId: string) {
  const catalog = page.getByRole('region', { name: 'API 目录', exact: true })
  const entry = catalog.getByRole('link', { name: `${name} · ${apiId}`, exact: true })
  await expect(catalog.getByRole('link', { name: / · / }).first()).toBeVisible()
  while (await entry.count() === 0) {
    const nextResponse = page.waitForResponse(response => new URL(response.url()).pathname === '/api/catalog')
    await catalog.getByRole('link', { name: '下一页', exact: true }).click()
    const next = await (await nextResponse).json()
    const first = next.items[0]
    expect(first).toBeDefined()
    await expect(catalog.getByRole('link', { name: `${first.name} · ${first.apiId}`, exact: true })).toBeVisible()
  }
  await entry.click()
}

test('管理员网页发布后，普通用户找到文档、刷新与直接打开均保留同一版本，上游离线不影响读取', async ({ page, browser }, testInfo) => {
  let upstreamRequests = 0
  const upstream = createServer((_incoming, outgoing) => {
    upstreamRequests += 1
    outgoing.setHeader('Content-Type', 'application/json')
    outgoing.end('{"available":true}')
  })
  await new Promise<void>(resolve => upstream.listen(0, '127.0.0.1', resolve))
  const address = upstream.address()
  if (!address || typeof address === 'string') throw new Error('Missing upstream address')
  const origin = `http://127.0.0.1:${address.port}`
  // 正向探测计数器确实能收到请求，再验证平台阅读不会请求上游。
  expect((await admin.get(`${origin}/probe`)).status()).toBe(200)
  expect(upstreamRequests).toBe(1)
  upstreamRequests = 0
  const account = await reader()
  const name = `库存-${randomUUID()}`
  const responseExample = ' {\n "count": 9007199254740993, "html":"<b>库存</b>"\n} '
  try {
    await login(page, process.env.E2E_ADMIN_USERNAME!, process.env.E2E_ADMIN_PASSWORD!, '#/drafts')
    await page.getByRole('link', { name: '新建 API 草稿', exact: true }).click()
    await page.getByLabel('API 名称', { exact: true }).fill(name)
    await page.getByLabel('说明', { exact: true }).fill('按商品查询库存')
    await page.getByLabel('HTTP 方法', { exact: true }).selectOption('GET')
    await page.getByLabel('上游地址', { exact: true }).fill(origin)
    await page.getByLabel('上游路径', { exact: true }).fill('/private-catalog-origin')
    await page.getByLabel('上游认证', { exact: true }).selectOption('NONE')
    await page.getByRole('button', { name: '添加输入字段', exact: true }).click()
    await page.getByLabel('位置', { exact: true }).selectOption('QUERY')
    await page.getByLabel('字段名称', { exact: true }).fill('sku')
    await page.getByLabel('类型', { exact: true }).selectOption('STRING')
    await page.getByLabel('必填', { exact: true }).selectOption('true')
    await page.getByRole('button', { name: '添加输入字段', exact: true }).click()
    await page.getByLabel('位置', { exact: true }).nth(1).selectOption('QUERY')
    await page.getByLabel('字段名称', { exact: true }).nth(1).fill('includeEmpty')
    await page.getByLabel('类型', { exact: true }).nth(1).selectOption('BOOLEAN')
    await page.getByLabel('必填', { exact: true }).nth(1).selectOption('false')
    await page.getByLabel('请求示例', { exact: true }).fill('null')
    await page.getByLabel('响应示例', { exact: true }).fill(responseExample)
    await page.getByRole('button', { name: '保存草稿', exact: true }).click()
    await expect(page.getByRole('heading', { name: '草稿详情', exact: true })).toBeVisible()
    const sourceId = new URL(page.url()).hash.slice('#/drafts/'.length)
    await page.getByRole('link', { name: '首次发布检查', exact: true }).click()
    const receipt = page.waitForResponse(response => response.url().endsWith(`/api/admin/api-drafts/${sourceId}/publication`) && response.request().method() === 'POST')
    await page.getByRole('button', { name: '首次发布', exact: true }).click()
    const publication = await receipt
    expect(publication.status()).toBe(200)
    const version = await publication.json()
    expect(version.apiId).not.toBe(sourceId)
    const first = await userPage(browser, account)
    try {
      const forbidden: string[] = []
      first.page.on('request', incoming => {
        const path = new URL(incoming.url()).pathname
        if (path.startsWith('/api/invoke/') || path.startsWith('/api/admin/') || path.startsWith('/api/catalog') && incoming.method() !== 'GET') forbidden.push(`${incoming.method()} ${path}`)
      })
      await expect(first.page.getByRole('region', { name: 'API 目录', exact: true }).getByRole('link', { name: / · / }).first()).toBeVisible()
      await first.page.screenshot({ path: testInfo.outputPath('catalog-list.png'), fullPage: true })
      await openCatalogEntry(first.page, name, version.apiId)
      const catalog = first.page.getByRole('region', { name: 'API 目录', exact: true })
      await expect(catalog.getByText(name, { exact: true })).toBeVisible()
      await expect(catalog.getByText(version.apiId, { exact: true })).toBeVisible()
      await expect(catalog.getByText(`/api/invoke/${version.apiId}`, { exact: true })).toBeVisible()
      await expect(catalog.getByText('sku', { exact: true })).toBeVisible()
      await expect(catalog.getByText('includeEmpty', { exact: true })).toBeVisible()
      await expect(catalog.getByText('false', { exact: true })).toBeVisible()
      await expect(catalog.getByRole('table', { name: '输入字段定义', exact: true }).getByRole('row')).toHaveCount(3)
      await expect(catalog.getByRole('table', { name: '输入字段定义', exact: true }).getByRole('row').nth(1)).toContainText('sku')
      await expect(catalog.getByRole('table', { name: '输入字段定义', exact: true }).getByRole('row').nth(2)).toContainText('includeEmpty')
      await expect(catalog.locator('pre').filter({ hasText: '9007199254740993' })).toHaveJSProperty('textContent', responseExample)
      await expect(catalog.locator('b')).toHaveCount(0)
      await expect(catalog.getByText(/当前仅供查阅/)).toBeVisible()
      expect(await catalog.textContent()).not.toContain(origin)
      expect(await catalog.textContent()).not.toContain('/private-catalog-origin')
      await expect(catalog.getByRole('button', { name: /保存|发布|调用/ })).toHaveCount(0)
      await first.page.screenshot({ path: testInfo.outputPath('catalog-detail.png'), fullPage: true })
      const url = first.page.url()
      await first.page.reload()
      await expect(catalog.getByText(version.apiId, { exact: true })).toBeVisible()
      await expect(catalog.locator('pre').filter({ hasText: '9007199254740993' })).toHaveJSProperty('textContent', responseExample)
      await new Promise<void>(resolve => upstream.close(() => resolve()))
      await first.page.reload()
      await expect(catalog.getByText(name, { exact: true })).toBeVisible()
      const second = await userPage(browser, await reader(), new URL(url).hash)
      try {
        await expect(second.page.getByRole('region', { name: 'API 目录', exact: true }).getByText(version.apiId, { exact: true })).toBeVisible()
      } finally { await second.context.close() }
      const denied = await first.context.request.get(`/api/admin/api-drafts/${sourceId}`)
      expect(denied.status()).toBe(403)
      expect((await denied.json()).code).toBe('ADMIN_REQUIRED')
      expect(forbidden).toEqual([])
      expect(upstreamRequests).toBe(0)
    } finally { await first.context.close() }
  } finally { if (upstream.listening) await new Promise<void>(resolve => upstream.close(() => resolve())) }
})

test('真实目录分页按原地址返回，同名 API 按编号区分且可选文档保持缺省', async ({ browser }) => {
  test.setTimeout(90_000)
  const name = `同名-${randomUUID()}`
  const first = await publish(name)
  const second = await publish(name, { requestExample: 'null', responseExample: ' 9007199254740993 ' })
  for (let index = 0; index < 49; index += 1) await publish(`分页-${index}-${randomUUID()}`)
  const user = await userPage(browser, await reader())
  try {
    const catalog = user.page.getByRole('region', { name: 'API 目录', exact: true })
    const response = await user.context.request.get('/api/catalog')
    expect(response.status()).toBe(200)
    const list = await response.json()
    expect(list.items).toHaveLength(50)
    for (const item of list.items) await expect(catalog.getByRole('link', { name: `${item.name} · ${item.apiId}`, exact: true })).toBeVisible()
    await catalog.getByRole('link', { name: '下一页', exact: true }).click()
    await expect(user.page).toHaveURL(`http://127.0.0.1:4173/#/catalog?after=${list.nextAfter}`)
    const next = await (await user.context.request.get(`/api/catalog?after=${list.nextAfter}`)).json()
    for (const item of next.items) await expect(catalog.getByRole('link', { name: `${item.name} · ${item.apiId}`, exact: true })).toBeVisible()
    await user.page.reload()
    for (const item of next.items) await expect(catalog.getByRole('link', { name: `${item.name} · ${item.apiId}`, exact: true })).toBeVisible()
    await user.page.goBack()
    for (const item of list.items) await expect(catalog.getByRole('link', { name: `${item.name} · ${item.apiId}`, exact: true })).toBeVisible()
    for (const version of [first, second]) {
      await user.page.goto(`/#/catalog/${version.apiId}`)
      await expect(catalog.getByText(version.apiId, { exact: true })).toBeVisible()
      await expect(catalog.getByText(name, { exact: true })).toBeVisible()
      await expect(catalog.getByText('无输入字段', { exact: true })).toBeVisible()
      await expect(catalog.getByText('说明', { exact: true })).toHaveCount(0)
      if (version === first) {
        await expect(catalog.getByText('请求示例', { exact: true })).toHaveCount(0)
        await expect(catalog.getByText('响应示例', { exact: true })).toHaveCount(0)
      } else {
        await expect(catalog.getByText('null', { exact: true })).toBeVisible()
        await expect(catalog.locator('pre').filter({ hasText: '9007199254740993' })).toHaveJSProperty('textContent', ' 9007199254740993 ')
      }
    }
  } finally { await user.context.close() }
})

test('真实未找到和未发布来源不泄漏草稿，读取中断须手动重试，非法地址不发请求', async ({ browser }, testInfo) => {
  const version = await publish(`恢复-${randomUUID()}`)
  const hiddenId = randomUUID()
  const hiddenName = `未发布-${randomUUID()}`
  expect((await admin.post('/api/admin/api-drafts', { headers, data: { id: hiddenId, name: hiddenName } })).status()).toBe(201)
  const user = await userPage(browser, await reader(), `#/catalog/${version.apiId}`)
  try {
    const catalog = user.page.getByRole('region', { name: 'API 目录', exact: true })
    await expect(catalog.getByText(version.apiId, { exact: true })).toBeVisible()
    await user.page.route(`**/api/catalog/${version.apiId}`, route => route.abort('failed'), { times: 1 })
    await user.page.reload()
    await expect(catalog.getByRole('button', { name: '重新读取 API 文档', exact: true })).toBeVisible()
    await expect(catalog.getByText(version.apiId, { exact: true })).toHaveCount(0)
    await user.page.screenshot({ path: testInfo.outputPath('catalog-read-failure.png'), fullPage: true })
    await catalog.getByRole('button', { name: '重新读取 API 文档', exact: true }).click()
    await expect(catalog.getByText(version.apiId, { exact: true })).toBeVisible()
    for (const id of [hiddenId, randomUUID()]) {
      const missing = user.page.waitForResponse(response => response.url().endsWith(`/api/catalog/${id}`))
      await user.page.goto(`/#/catalog/${id}`)
      expect((await missing).status()).toBe(404)
      expect((await (await missing).json()).code).toBe('CATALOG_API_NOT_FOUND')
      await expect(catalog.getByText('本次未查到此 API。', { exact: true })).toBeVisible()
      await expect(catalog.getByText(hiddenName, { exact: true })).toHaveCount(0)
    }
    const catalogRequests: string[] = []
    user.page.on('request', incoming => { if (new URL(incoming.url()).pathname.startsWith('/api/catalog')) catalogRequests.push(incoming.url()) })
    await user.page.goto('/#/catalog/not-an-id')
    await expect(catalog.getByRole('alert')).toBeVisible()
    expect(catalogRequests).toEqual([])
  } finally { await user.context.close() }
})

test('账号禁用后目录撤下，重置密码后旧会话失效且临时密码只进入改密页', async ({ browser }) => {
  const version = await publish(`会话-${randomUUID()}`)
  for (const action of ['disable', 'reset'] as const) {
    const account = await reader()
    const user = await userPage(browser, account, `#/catalog/${version.apiId}`)
    try {
      const catalog = user.page.getByRole('region', { name: 'API 目录', exact: true })
      await expect(catalog.getByText(version.apiId, { exact: true })).toBeVisible()
      const temporaryPassword = randomUUID()
      const changed = action === 'disable'
        ? await admin.put(`/api/admin/users/${account.id}/enabled`, { headers, data: { enabled: false } })
        : await admin.post(`/api/admin/users/${account.id}/reset-password`, { headers, data: { temporaryPassword } })
      expect(changed.status()).toBe(action === 'disable' ? 200 : 204)
      // 不刷新 App 的身份读取，直接让现有目录请求遇到真实旧会话拒绝。
      await user.page.evaluate(() => { window.location.hash = '#/catalog' })
      await expect(user.page.getByRole('heading', { name: '登录', exact: true })).toBeVisible()
      await expect(user.page.getByRole('region', { name: 'API 目录', exact: true })).toHaveCount(0)
      if (action === 'reset') {
        await user.page.getByLabel('用户名', { exact: true }).fill(account.username)
        await user.page.getByLabel('密码', { exact: true }).fill(temporaryPassword)
        await user.page.getByRole('button', { name: '登录', exact: true }).click()
        await expect(user.page.getByRole('heading', { name: '设置新密码', exact: true })).toBeVisible()
        await expect(user.page.getByRole('region', { name: 'API 目录', exact: true })).toHaveCount(0)
        await user.page.reload()
        await expect(user.page.getByRole('heading', { name: '设置新密码', exact: true })).toBeVisible()
      }
    } finally { await user.context.close() }
  }
})

test('旧详情迟到的真实响应不能覆盖新编号或把新页面当成旧内容', async ({ browser }) => {
  const first = await publish(`旧页-${randomUUID()}`)
  const second = await publish(`新页-${randomUUID()}`)
  const user = await userPage(browser, await reader())
  let release = () => {}
  const held = new Promise<void>(resolve => { release = resolve })
  let received = () => {}
  const intercepted = new Promise<void>(resolve => { received = resolve })
  try {
    await user.page.route(`**/api/catalog/${first.apiId}`, async route => {
      const actual = await route.fetch()
      expect(actual.status()).toBe(200)
      received()
      await held
      await route.fulfill({ response: actual })
    })
    await user.page.evaluate(id => { window.location.hash = `#/catalog/${id}` }, first.apiId)
    await intercepted
    await user.page.evaluate(id => { window.location.hash = `#/catalog/${id}` }, second.apiId)
    const catalog = user.page.getByRole('region', { name: 'API 目录', exact: true })
    await expect(catalog.getByText(second.apiId, { exact: true })).toBeVisible()
    release()
    await user.page.unrouteAll({ behavior: 'wait' })
    await expect(catalog.getByText(second.apiId, { exact: true })).toBeVisible()
    await expect(catalog.getByText(first.apiId, { exact: true })).toHaveCount(0)
  } finally { release(); await user.context.close() }
})

test('真实目录在桌面及移动视口展示并复制精确路径，不发起调用', async ({ browser }, testInfo) => {
  const version = await publish(`路径-${randomUUID()}`, { inputFields: [{ location: 'QUERY', name: 'sku', type: 'STRING', required: true }] })
  const path = `/api/invoke/${version.apiId}`
  const account = await reader()
  const user = await userPage(browser, account, `#/catalog/${version.apiId}`)
  try {
    await user.context.grantPermissions(['clipboard-read', 'clipboard-write'])
    const catalog = user.page.getByRole('region', { name: 'API 目录', exact: true })
    const response = await user.context.request.get(`/api/catalog/${version.apiId}`)
    expect(response.status()).toBe(200)
    expect((await response.json()).invocationPath).toBe(path)
    await expect(catalog.getByText(path, { exact: true })).toBeVisible()
    const requests: string[] = []
    user.page.on('request', incoming => {
      const pathname = new URL(incoming.url()).pathname
      if (pathname.startsWith('/api/')) requests.push(`${incoming.method()} ${pathname}`)
    })
    const url = user.page.url()
    for (const width of [1440, 390]) {
      await user.page.setViewportSize({ width, height: 900 })
      const text = catalog.getByText(path, { exact: true })
      await expect(text).toBeVisible()
      const geometry = await text.evaluate(element => ({
        viewport: innerWidth, documentWidth: document.documentElement.scrollWidth,
        pathWidth: element.clientWidth, pathScrollWidth: element.scrollWidth,
      }))
      console.log('FEI003_LAYOUT ' + JSON.stringify(geometry))
      expect(geometry.documentWidth).toBeLessThanOrEqual(width)
      expect(geometry.pathScrollWidth).toBeLessThanOrEqual(geometry.pathWidth)
      await user.page.evaluate(() => navigator.clipboard.writeText('sentinel'))
      const copy = catalog.getByRole('button', { name: '复制路径', exact: true })
      await copy.focus()
      await copy.press('Enter')
      await expect(catalog.getByText('路径已复制。', { exact: true })).toBeVisible()
      await expect.poll(() => user.page.evaluate(() => navigator.clipboard.readText())).toBe(path)
      await expect(copy).toBeFocused()
      await expect(user.page).toHaveURL(url)
      await user.page.screenshot({ path: testInfo.outputPath(`catalog-path-${width}.png`), fullPage: true })
    }
    expect(requests).toEqual([])
    await user.page.setViewportSize({ width: 320, height: 900 })
    const narrow = await catalog.getByText(path, { exact: true }).evaluate(element => ({
      viewport: innerWidth, documentWidth: document.documentElement.scrollWidth,
      pathWidth: element.clientWidth, pathScrollWidth: element.scrollWidth,
    }))
    console.log('FEI003_320_REFLOW ' + JSON.stringify(narrow))
    expect(narrow.pathScrollWidth).toBeLessThanOrEqual(narrow.pathWidth)
  } finally { await user.context.close() }
})
