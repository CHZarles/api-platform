import { expect, request, test, type APIRequestContext, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { createServer } from 'node:http'

// No credential-bearing screenshots, traces, videos, logs or failure diagnostics.
// The test only extracts the actual ephemeral secret into process memory for invocation.
test.use({ trace: 'off', screenshot: 'off', video: 'off' })

let admin: APIRequestContext
let headers: Record<string, string>
const baseURL = 'http://127.0.0.1:4173'

test.beforeAll(async () => {
  const username = process.env.E2E_ADMIN_USERNAME, password = process.env.E2E_ADMIN_PASSWORD
  if (!username || !password) throw new Error('Missing isolated E2E admin configuration')
  admin = await request.newContext({ baseURL })
  const csrf = await (await admin.get('/api/auth/csrf')).json()
  expect((await admin.post('/api/auth/login', { headers: { [csrf.headerName]: csrf.token }, form: { username, password } })).status()).toBe(200)
  const token = await (await admin.get('/api/auth/csrf')).json()
  headers = { [token.headerName]: token.token }
})
test.afterAll(async () => { await admin?.dispose() })

async function account() {
  const username = 'key-' + randomUUID(), password = randomUUID()
  expect((await admin.post('/api/admin/users', { headers, data: { username, password } })).status()).toBe(201)
  return { username, password }
}
async function login(page: Page, identity: Awaited<ReturnType<typeof account>>, hash: string) {
  await page.goto('/'+hash)
  await page.getByLabel('用户名', {exact:true}).fill(identity.username)
  await page.getByLabel('密码', {exact:true}).fill(identity.password)
  await page.getByRole('button', {name:'登录',exact:true}).click()
  await expect(page.getByRole('heading',{name:'控制台',exact:true})).toBeVisible()
}
async function publication(origin: string) {
  const id = randomUUID(), name = '真实密钥调用-' + randomUUID()
  expect((await admin.post('/api/admin/api-drafts', {headers, data:{
    id,name,method:'GET',upstreamBaseUrl:origin,upstreamPath:'/stock',upstreamAuth:'NONE',inputFields:[],
  }})).status()).toBe(201)
  const result = await admin.post('/api/admin/api-drafts/'+id+'/publication',{headers,data:{revision:0}})
  expect(result.status()).toBe(200)
  const value = await result.json()
  return { apiId: String(value.apiId), name }
}
async function confirmCreate(page: Page) {
  await page.getByRole('button',{name:'创建 API Key',exact:true}).click()
  await page.getByRole('dialog').getByRole('button',{name:'确认创建',exact:true}).click()
}
function publicId(page: Page) {
  const id=new URL(page.url()).hash.slice('#/keys/'.length)
  expect(id).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
  return id
}
async function revoke(page: Page) {
  await page.getByRole('button',{name:'撤销 Key',exact:true}).click()
  await page.getByRole('dialog').getByRole('button',{name:'确认撤销',exact:true}).click()
  await expect(page.getByText('已撤销',{exact:true})).toBeVisible()
}
async function noVisibleSecret(page: Page) {
  expect(await page.evaluate(()=>!document.querySelector('[aria-label="一次性完整密钥"]')?.textContent)).toBe(true)
}

test('Key UI creates one-time credential, external GET succeeds, refresh is metadata-only and revoke rejects new calls', async ({ browser }) => {
  let upstreamCalls = 0, upstreamAuth = false
  const upstream = createServer((incoming,outgoing)=>{
    upstreamCalls += 1; upstreamAuth ||= !!incoming.headers.authorization
    outgoing.setHeader('Content-Type','application/json');outgoing.end('{"available":true}')
  })
  await new Promise<void>(resolve=>upstream.listen(0,'127.0.0.1',resolve))
  const address=upstream.address()
  if(!address||typeof address==='string')throw new Error('Missing isolated upstream address')
  const alice=await account(), bob=await account()
  const published=await publication('http://127.0.0.1:'+address.port)
  const context=await browser.newContext({baseURL,permissions:['clipboard-read','clipboard-write']})
  const other=await browser.newContext({baseURL})
  let material=''
  try {
    const page=await context.newPage()
    await login(page,alice,'#/catalog/'+published.apiId)
    await expect(page.getByText(published.name,{exact:true})).toBeVisible()
    const path='/api/invoke/'+published.apiId
    await expect(page.getByText(path,{exact:true})).toBeVisible()
    await page.getByRole('link',{name:'管理 API Keys',exact:true}).click()
    await expect(page.getByText('暂无 API Key',{exact:true})).toBeVisible()
    let posts=0
    page.on('request',r=>{if(r.method()==='POST'&&new URL(r.url()).pathname==='/api/keys')posts++})

    // During the sensitive interval, errors report only a fixed failure label, never a locator dump.
    try {
      await confirmCreate(page)
      await expect.poll(()=>page.evaluate(()=>/^apk_[A-Za-z0-9_-]{43}$/.test(document.querySelector('[aria-label="一次性完整密钥"]')?.textContent??''))).toBe(true)
      material=await page.evaluate(()=>document.querySelector('[aria-label="一次性完整密钥"]')?.textContent??'')
      expect(material.length===47).toBe(true)
      const publicAddress=new URL(page.url()).hash
      expect(publicAddress.startsWith('#/keys/')&&!publicAddress.includes(material)).toBe(true)
      const beforeCopy=await page.evaluate(()=>navigator.clipboard.readText())
      expect(beforeCopy!==material).toBe(true)
      await page.getByRole('button',{name:'复制密钥',exact:true}).click()
      await expect.poll(async()=>await page.evaluate(()=>navigator.clipboard.readText())===material).toBe(true)
      await page.evaluate(()=>navigator.clipboard.writeText(''))
      await page.getByRole('button',{name:'我已安全保存',exact:true}).click()
      await noVisibleSecret(page)
    } catch {
      try { await page.evaluate(()=>navigator.clipboard.writeText('')) } catch {}
      throw new Error('One-time secret presentation/copy/clear verification failed (credential omitted)')
    }

    const id=publicId(page)
    expect(posts).toBe(1)
    const invoked=await fetch(baseURL+path,{headers:{Authorization:'Bearer '+material},redirect:'error',cache:'no-store'})
    expect(invoked.status).toBe(200)
    expect(invoked.headers.get('x-api-response-source')).toBe('upstream')
    expect(invoked.headers.get('x-api-id')).toBe(published.apiId)
    expect(invoked.headers.get('x-api-version')).toBe('1')
    expect(await invoked.text()).toBe('{"available":true}')
    expect(upstreamCalls).toBe(1)
    expect(upstreamAuth).toBe(false)

    await page.reload()
    await expect(page.getByText('有效',{exact:true})).toBeVisible()
    await noVisibleSecret(page)
    expect(posts).toBe(1)
    const otherPage=await other.newPage()
    await login(otherPage,bob,'#/keys/'+id)
    await expect(otherPage.getByText('本次未查到 Key，不代表原操作最终失败。',{exact:true})).toBeVisible()
    await noVisibleSecret(otherPage)
    await revoke(page)
    const rejected=await fetch(baseURL+path,{headers:{Authorization:'Bearer '+material},redirect:'error',cache:'no-store'})
    expect(rejected.status).toBe(401)
    expect((await rejected.json()).code).toBe('API_KEY_INVALID')
    expect(rejected.headers.get('x-api-version')).toBeNull()
    expect(upstreamCalls).toBe(1)
    await page.reload()
    await expect(page.getByText('已撤销',{exact:true})).toBeVisible()
    await noVisibleSecret(page)
    expect(posts).toBe(1)
  } finally {
    material=''
    await context.close();await other.close()
    await new Promise<void>(resolve=>upstream.close(()=>resolve()))
  }
})

test('Key create response lost after actual commit: recover original ID read-only and revoke without secret replay',async({browser})=>{
  const user=await account(),context=await browser.newContext({baseURL})
  try{
    const page=await context.newPage()
    await login(page,user,'#/keys')
    await expect(page.getByText('暂无 API Key',{exact:true})).toBeVisible()
    let posts=0,committed=false
    await page.route('**/api/keys',async route=>{
      if(route.request().method()!=='POST'){await route.continue();return}
      posts++
      try{
        const receipt=await route.fetch()
        committed=receipt.status()===201
        await receipt.dispose()
      }finally{await route.abort('failed')}
    })
    await confirmCreate(page)
    await expect(page.getByText('暂时无法确认此次创建，请按原编号核对。',{exact:true})).toBeVisible()
    await expect(page.getByText('有效',{exact:true})).toBeVisible()
    const id=publicId(page)
    expect(committed).toBe(true);expect(posts).toBe(1)
    await noVisibleSecret(page)
    await page.reload()
    expect(publicId(page)).toBe(id)
    await expect(page.getByText('有效',{exact:true})).toBeVisible()
    await noVisibleSecret(page)
    expect(posts).toBe(1)
    await revoke(page)
  }finally{await context.close()}
})
