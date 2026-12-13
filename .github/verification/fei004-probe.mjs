// Temporary FE-I004 harness. Product checkout remains pinned and untouched.
import { createRequire } from 'node:module'
import { mkdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'
const require = createRequire(join(process.cwd(), 'package.json'))
const { chromium, request, expect } = require('@playwright/test')
const origin = 'http://127.0.0.1:4173', out = process.env.FEI004_OUTPUT
const adminCreds = { username: process.env.E2E_ADMIN_USERNAME, password: process.env.E2E_ADMIN_PASSWORD }
if (!out || !adminCreds.username || !adminCreds.password) throw Error('Missing isolated test environment')
await mkdir(out, { recursive: true })
const secrets = [adminCreds.password], results = []
const browser = await chromium.launch()
const admin = await request.newContext({ baseURL: origin })
let headers
function log(kind, data) { console.log('FEI004_' + kind + ' ' + JSON.stringify(data)) }
function sanitize(s) {
  for (const value of secrets) s = s.split(value).join('[redacted]')
  return s.replace(/\x1b\[[0-9;]*[A-Za-z]/g, '').slice(0, 1600)
}
function blocked(message) { const e = Error(message); e.blocked = true; throw e }
async function record(name, fn) {
  let item
  try { item = { name, status: 'PASS', detail: await fn() } }
  catch (e) { item = { name, status: e.blocked ? 'BLOCKED' : 'FAIL', error: sanitize(String(e?.message || e)) } }
  results.push(item); log('RESULT', item)
}
async function authFixture() {
  const token = await (await admin.get('/api/auth/csrf')).json()
  expect((await admin.post('/api/auth/login', { headers: { [token.headerName]: token.token }, form: adminCreds })).status()).toBe(200)
  const next = await (await admin.get('/api/auth/csrf')).json()
  headers = { [next.headerName]: next.token }
}
async function account() {
  const username = 'fei004-' + randomUUID(), password = randomUUID()
  secrets.push(password)
  expect((await admin.post('/api/admin/users', { headers, data: { username, password } })).status()).toBe(201)
  return { username, password }
}
async function published(name = 'FE-I004 文档 ' + randomUUID()) {
  const id = randomUUID()
  const responseExample = '{\n "count":9007199254740993, "html":"<b>原文</b>"\n}'
  const saved = await admin.post('/api/admin/api-drafts', { headers, data: {
    id, name, method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:9', upstreamPath: '/isolated',
    upstreamAuth: 'NONE', inputFields: [{ location: 'QUERY', name: 'warehouse_identifier_long_field', type: 'STRING', required: true }, { location: 'QUERY', name: 'sku', type: 'STRING', required: false }], requestExample: 'null', responseExample
  } })
  expect(saved.status()).toBe(201)
  const receipt = await admin.post('/api/admin/api-drafts/' + id + '/publication', { headers, data: { revision: 0 } })
  expect(receipt.status()).toBe(200)
  const v = await receipt.json()
  expect(v.versionNumber).toBe(1); expect(v.apiId).not.toBe(id)
  return { id: v.apiId, sourceId: id, name, path: '/api/invoke/' + v.apiId, responseExample }
}
async function context(width, dark = false, hasTouch = false) {
  const ctx = await browser.newContext({ baseURL: origin, viewport: { width, height: 900 }, reducedMotion: 'reduce', colorScheme: dark ? 'dark' : 'light', hasTouch })
  const page = await ctx.newPage(); page.setDefaultTimeout(12000)
  return { ctx, page }
}
async function theme(page, dark) {
  // Fixture applies existing CSS only, not evidence of a theme-switching feature.
  await page.evaluate(d => { document.documentElement.dataset.theme = 'claude'; document.documentElement.classList.toggle('dark', d) }, dark)
}
async function login(page, creds, hash = '', dark = false) {
  await page.goto('/' + hash); await theme(page, dark)
  await page.getByLabel('用户名', { exact: true }).fill(creds.username)
  await page.getByLabel('密码', { exact: true }).fill(creds.password)
  const button = page.getByRole('button', { name: '登录', exact: true })
  await expect(button).toBeEnabled()
  await button.press('Enter')
  await expect(page.getByRole('heading', { name: '控制台', exact: true })).toBeVisible({ timeout: 12000 })
}
const catalog = page => page.getByRole('region', { name: 'API 目录', exact: true })
const copy = page => catalog(page).getByRole('button', { name: '复制路径', exact: true })
async function detail(page, doc) {
  await expect(catalog(page).getByText(doc.path, { exact: true })).toBeVisible({ timeout: 12000 })
  await expect(catalog(page).locator('pre').filter({ hasText: '9007199254740993' })).toHaveJSProperty('textContent', doc.responseExample)
  await expect(catalog(page).locator('b')).toHaveCount(0)
}
async function capture(page, name) { await page.screenshot({ path: join(out, name + '.png'), fullPage: true, animations: 'disabled' }) }
async function geometry(page, scene, width, dark) {
  await page.evaluate(() => document.fonts.ready)
  await capture(page, scene + '-' + width + '-' + (dark ? 'dark' : 'light'))
  const g = await page.evaluate(() => ({ viewport: innerWidth, documentWidth: document.documentElement.scrollWidth, bodyWidth: document.body.scrollWidth, theme: document.documentElement.dataset.theme, dark: document.documentElement.classList.contains('dark') }))
  log('GEOMETRY', { scene, ...g })
  expect(g.viewport).toBe(width); expect(g.documentWidth).toBeLessThanOrEqual(width); expect(g.bodyWidth).toBeLessThanOrEqual(width)
  expect(g.dark).toBe(dark); expect(g.theme).toBe('claude')
  return g
}
async function tabTo(page, loc, max = 70) {
  for (let i = 0; i < max; i++) {
    if (await loc.evaluate(el => el === document.activeElement)) return i
    await page.keyboard.press('Tab')
  }
  throw Error('Control not reachable by sequential Tab: ' + await loc.evaluate(el => el.tagName + ':' + (el.getAttribute('aria-label') || el.textContent || '').trim().slice(0, 50)))
}
async function contrast(loc) {
  // Sample actual flat-background text. Canvas converts CSS colors (including OKLCH)
  // to sRGB and composites alpha; no claim for gradients/images/opacity or full AA.
  // Read the resting surface after the freshly mounted route has painted twice.
  // Never force opacity to 1 or bypass unsupported surfaces; persistent opacity remains BLOCKED.
  const r = await loc.evaluate(async el => {
    await document.fonts.ready
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))
    const chain = []; for (let p = el; p; p = p.parentElement) chain.unshift(p)
    const c = document.createElement('canvas'); c.width = c.height = 1
    const x = c.getContext('2d', { willReadFrequently: true })
    x.fillStyle = '#fff'; x.fillRect(0,0,1,1)
    for (const p of chain) {
      const s = getComputedStyle(p)
      if (s.backgroundImage !== 'none' || Number(s.opacity) !== 1) return { unsupported: 'image/opacity', node: p.tagName, classes: typeof p.className === 'string' ? p.className : '', opacity: s.opacity, hasImage: s.backgroundImage !== 'none', animations: p.getAnimations().map(a => a.playState) }
      x.fillStyle = s.backgroundColor; x.fillRect(0,0,1,1)
    }
    const bg = [...x.getImageData(0,0,1,1).data].slice(0,3)
    const s = getComputedStyle(el); x.fillStyle = s.color; x.fillRect(0,0,1,1)
    const fg = [...x.getImageData(0,0,1,1).data].slice(0,3)
    const lum = a => a.map(v => v/255).map(v => v <= .04045 ? v/12.92 : ((v+.055)/1.055)**2.4).reduce((s,v,i) => s + v*[.2126,.7152,.0722][i],0)
    const l = lum(fg), b = lum(bg), size = parseFloat(s.fontSize), weight = parseFloat(s.fontWeight)
    return { fg, bg, size, weight, ratio: (Math.max(l,b)+.05)/(Math.min(l,b)+.05), threshold: size >= 24 || size >= 18.667 && weight >= 700 ? 3 : 4.5 }
  })
  log('CONTRAST', r)
  if (r.unsupported) blocked('Unsupported contrast surface: ' + r.unsupported)
  expect(r.ratio).toBeGreaterThanOrEqual(r.threshold); return r
}

async function checkConsoleLayout(reader, doc) {
  const themes = ['claude','supabase','vercel','zen','mono','discord']
  async function apply(page, themeName, dark) {
    await page.evaluate(({themeName,dark})=>{
      document.documentElement.dataset.theme=themeName
      document.documentElement.classList.toggle('dark',dark)
    },{themeName,dark})
    await page.evaluate(()=>document.fonts.ready)
  }
  async function dimensions(page,width,themeName,dark) {
    const g=await page.evaluate(()=>({viewport:innerWidth,document:document.documentElement.scrollWidth,body:document.body.scrollWidth,theme:document.documentElement.dataset.theme,dark:document.documentElement.classList.contains('dark'),primary:getComputedStyle(document.documentElement).getPropertyValue('--primary').trim()}))
    expect(g.viewport).toBe(width);expect(g.document).toBeLessThanOrEqual(width);expect(g.body).toBeLessThanOrEqual(width)
    expect(g.theme).toBe(themeName);expect(g.dark).toBe(dark);expect(g.primary.length).toBeGreaterThan(0)
    return g
  }
  async function screenshot(page,file,fullPage=false) {
    await page.screenshot({path:join(out,file+'.png'),fullPage,animations:'disabled'})
  }
  async function navigation(page,width,role,tag) {
    const title=role==='admin'?'运营管理中心':'开发者中心'
    const group=role==='admin'?'平台管理':'开发者服务'
    const names=role==='admin'?['API 草稿管理','用户管理','API 目录']:['API 目录','API Keys']
    const trigger=page.getByRole('button',{name:'打开导航',exact:true})
    let surface=page.locator('aside').first()
    if(width<768){
      await trigger.focus();await trigger.press('Enter')
      surface=page.getByRole('dialog',{name:'主导航',exact:true})
      await expect(surface).toBeVisible()
    }
    await expect(surface.getByText(title,{exact:true})).toBeVisible()
    const nav=surface.getByRole('navigation',{name:'主导航',exact:true})
    await expect(nav.getByText(group,{exact:true})).toBeVisible()
    await expect(nav.getByRole('link')).toHaveCount(names.length)
    expect((await nav.getByRole('link').allTextContents()).map(s=>s.trim())).toEqual(names)
    await expect(nav.getByRole('link',{name:names[0],exact:true})).toHaveAttribute('aria-current','page')
    if(width<768)await screenshot(page,'console-'+role+'-nav-'+tag)
    const groupContrast=await contrast(nav.getByText(group,{exact:true}))
    const activeContrast=await contrast(nav.getByRole('link',{name:names[0],exact:true}))
    if(width<768){await page.keyboard.press('Escape');await expect(surface).toHaveCount(0);await expect(trigger).toBeFocused()}
    return {groupContrast,activeContrast}
  }
  for(const width of [1440,390,320]) for(const themeName of (width===320?['claude']:themes)) for(const dark of [false,true]){
    const tag=width+'-'+themeName+'-'+(dark?'dark':'light')
    await record('console-layout-'+tag,async()=>{
      const a=await context(width,dark),u=await context(width,dark)
      try{
        const page=a.page
        await login(page,adminCreds,'#/drafts/'+doc.sourceId+'/publication',dark)
        await apply(page,themeName,dark)
        await expect(page.getByRole('heading',{name:'发布回执',exact:true})).toBeVisible()
        await expect(page.getByText(doc.name,{exact:true})).toBeVisible()
        const state=page.getByText('发布版本已确认',{exact:true})
        await expect(state).toBeVisible()
        await expect(page.getByText('已确认版本存在，不代表 API 当前仍可调用。',{exact:true})).toBeVisible()
        await expect(page.getByRole('link',{name:'新建 API 草稿',exact:true})).toHaveCount(0)
        await expect(page.getByRole('button',{name:'首次发布',exact:true})).toHaveCount(0)
        const snap=page.locator('summary').filter({hasText:'完整配置快照'})
        const meta=page.locator('summary').filter({hasText:'来源与修订信息'})
        for(const summary of [snap,meta]){await expect(summary).toBeVisible();expect(await summary.evaluate(el=>el.parentElement.open)).toBe(false)}
        await expect(page.getByText(doc.id,{exact:true})).toBeHidden()
        await page.evaluate(()=>window.scrollTo(0,0))
        const receipt=await dimensions(page,width,themeName,dark)
        await screenshot(page,'console-receipt-viewport-'+tag)
        await screenshot(page,'console-receipt-full-'+tag,true)
        const adminNav=await navigation(page,width,'admin',tag)
        const statusContrast=await contrast(state)
        const returnContrast=await contrast(page.getByRole('link',{name:'返回草稿列表',exact:true}))
        const requests=[]
        const observe=r=>{const path=new URL(r.url()).pathname;if(path.startsWith('/api/admin/api-drafts')||r.method()!=='GET'&&path.startsWith('/api/'))requests.push(r.method()+' '+path)}
        page.on('request',observe)
        try{
          for(const summary of [snap,meta]){
            await summary.focus();await summary.press('Enter')
            await expect(summary.locator('xpath=..')).toHaveAttribute('open','')
            await expect(summary).toBeFocused()
          }
          await expect(page.getByText(doc.id,{exact:true})).toBeVisible()
          await expect(page.getByText(doc.sourceId,{exact:true})).toBeVisible()
          await expect(page.locator('pre').filter({hasText:'9007199254740993'})).toHaveJSProperty('textContent',doc.responseExample)
          expect(requests).toEqual([])
          await dimensions(page,width,themeName,dark)
          await page.evaluate(()=>window.scrollTo(0,0))
          await screenshot(page,'console-receipt-expanded-full-'+tag,true)
          await page.evaluate(()=>window.scrollTo(0,document.documentElement.scrollHeight))
          const scroll=await page.evaluate(()=>{const header=document.querySelector('header').getBoundingClientRect();const aside=document.querySelector('aside').getBoundingClientRect();return {scrollY,scrollHeight:document.documentElement.scrollHeight,viewportHeight:innerHeight,headerTop:header.top,headerHeight:header.height,sidebarTop:aside.top}})
          if(scroll.scrollHeight>scroll.viewportHeight+2)expect(scroll.scrollY).toBeGreaterThan(0)
          expect(Math.abs(scroll.headerTop)).toBeLessThanOrEqual(2)
          if(width>=768)expect(Math.abs(scroll.sidebarTop)).toBeLessThanOrEqual(2)
          await screenshot(page,'console-receipt-scrolled-viewport-'+tag)
          expect(requests).toEqual([])
          const readerPage=u.page
          await login(readerPage,reader,'#/catalog',dark)
          await apply(readerPage,themeName,dark)
          await expect(catalog(readerPage).getByRole('link',{name:/ · /}).first()).toBeVisible()
          const list=await dimensions(readerPage,width,themeName,dark)
          await screenshot(readerPage,'console-catalog-viewport-'+tag)
          const developerNav=await navigation(readerPage,width,'user',tag)
          await readerPage.goto('/#/catalog/'+doc.id);await apply(readerPage,themeName,dark);await detail(readerPage,doc)
          const path=catalog(readerPage).getByText(doc.path,{exact:true})
          const pathGeometry=await path.evaluate(el=>({width:el.clientWidth,scrollWidth:el.scrollWidth}))
          expect(pathGeometry.width).toBeGreaterThan(0);expect(pathGeometry.scrollWidth).toBeLessThanOrEqual(pathGeometry.width)
          const docGeometry=await dimensions(readerPage,width,themeName,dark)
          await screenshot(readerPage,'console-document-viewport-'+tag)
          const copyContrast=await contrast(copy(readerPage))
          return {receipt,scroll,list,docGeometry,pathGeometry,adminNav,developerNav,statusContrast,returnContrast,copyContrast,readOnlyExpansion:true}
        }finally{page.off('request',observe)}
      }finally{await a.ctx.close();await u.ctx.close()}
    })
  }
}


async function keyDangerContrast(page, button) {
  await expect(button).toBeEnabled()
  async function sample(state) {
    // Await relevant transitions; sample actual paint, never override theme/opacity.
    await button.evaluate(async el=>{
      const nodes=[];for(let p=el;p;p=p.parentElement)nodes.push(p)
      await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
      const animations=nodes.flatMap(n=>n.getAnimations()).filter(a=>a.pending||a.playState==='running')
      await Promise.all(animations.map(a=>a.finished.catch(e=>{if(e?.name!=='AbortError')throw e})))
    })
    const measured=await contrast(button)
    return {state,...measured}
  }
  const result=[]
  await page.mouse.move(0,0);await button.evaluate(el=>el.blur())
  result.push(await sample('normal'))
  await button.hover();result.push(await sample('hover'))
  await page.mouse.move(0,0)
  for(let index=0;index<60;index++){
    if(await button.evaluate(el=>el===document.activeElement))break
    await page.keyboard.press('Tab')
  }
  await expect(button).toBeFocused()
  expect(await button.evaluate(el=>el.matches(':focus-visible'))).toBe(true)
  result.push(await sample('keyboard focus'))
  await button.hover();await page.mouse.down()
  try{
    expect(await button.evaluate(el=>el.matches(':active'))).toBe(true)
    result.push(await sample('active'))
  }finally{await page.mouse.move(0,0);await page.mouse.up()}
  return result
}

async function keyLayouts() {
  for(const width of [1440,390,320])for(const dark of [false,true]) {
    const tag=width+'-'+(dark?'dark':'light')
    await record('key-layout-'+tag,async()=>{
      const reader=await account(),{ctx,page}=await context(width,dark)
      try {
        await login(page,reader,'#/keys',dark)
        const region=page.getByRole('region',{name:'API Keys',exact:true})
        await expect(region.getByText('暂无 API Key',{exact:true})).toBeVisible()
        const create=region.getByRole('button',{name:'创建 API Key',exact:true})
        await expect(create).toBeEnabled()
        const empty=await geometry(page,'key-empty',width,dark)
        const createContrast=await contrast(create)
        await create.focus();await create.press('Enter')
        await expect(page.getByRole('dialog',{name:'创建 API Key',exact:true})).toBeVisible()
        await capture(page,'key-create-confirm-'+tag)
        await page.keyboard.press('Escape');await expect(page.getByRole('dialog')).toHaveCount(0);await expect(create).toBeFocused()
        // Fixture creation uses the real current-user cookie and CSRF; discard the receipt
        // without reading the secret, and never open the one-time result in a screenshot probe.
        const id=randomUUID()
        const tokenResponse=await page.request.get('/api/auth/csrf')
        const token=await tokenResponse.json()
        secrets.push(token.token)
        const created=await page.request.post('/api/keys',{headers:{[token.headerName]:token.token},data:{id}})
        const status=created.status();await created.dispose();expect(status).toBe(201)
        await region.getByRole('button',{name:'重新读取 Key 列表',exact:true}).click()
        await expect(region.getByText(id,{exact:true})).toBeVisible()
        await expect(region.getByText('有效',{exact:true})).toBeVisible()
        const list=await geometry(page,'key-list',width,dark)
        await region.getByRole('link',{name:'查看 Key '+id,exact:true}).click()
        await expect(region.getByText(id,{exact:true})).toBeVisible()
        await expect(region.getByText('完整密钥不会再次显示。',{exact:true})).toBeVisible()
        expect(await page.evaluate(()=>!document.querySelector('[aria-label="一次性完整密钥"]'))).toBe(true)
        const detail=await geometry(page,'key-detail',width,dark)
        const revoke=region.getByRole('button',{name:'撤销 Key',exact:true})
        const revokeContrast=await keyDangerContrast(page,revoke)
        await revoke.focus();await revoke.press('Enter')
        const dialog=page.getByRole('dialog',{name:'撤销 API Key？',exact:true})
        await expect(dialog).toBeVisible()
        await capture(page,'key-revoke-confirm-'+tag)
        const confirmContrast=await keyDangerContrast(page,dialog.getByRole('button',{name:'确认撤销',exact:true}))
        await page.keyboard.press('Escape');await expect(dialog).toHaveCount(0);await expect(revoke).toBeFocused()
        await revoke.click();await dialog.getByRole('button',{name:'确认撤销',exact:true}).click()
        await expect(region.getByText('已撤销',{exact:true})).toBeVisible()
        const revoked=await geometry(page,'key-revoked',width,dark)
        return {empty,list,detail,revoked,createContrast,revokeContrast,confirmContrast,noSecretScreenshots:true}
      } finally { await ctx.close() }
    })
  }
}

async function main() {
  await authFixture()
  const reader = await account(), managed = await account(), first = await published(), second = await published()
  log('ENV', { browser: browser.version(), theme: 'Claude light/dark CSS fixture', backend: 'real isolated matching service' })
  for (const width of [1440,390,320]) for (const dark of [false,true]) {
    const tag = width + '-' + (dark ? 'dark' : 'light')
    const {ctx,page} = await context(width,dark)
    try {
      await record('login-layout-' + tag, async () => {
        await page.goto('/'); await theme(page,dark)
        await expect(page.getByRole('button',{name:'登录',exact:true})).toBeEnabled()
        await expect(page.getByLabel('用户名',{exact:true})).toBeVisible()
        await expect(page.getByLabel('密码',{exact:true})).toBeVisible()
        const n = await tabTo(page,page.getByLabel('用户名',{exact:true}))
        const focused = await page.getByLabel('用户名',{exact:true}).evaluate(e => ({ outline: getComputedStyle(e).outlineStyle, shadow: getComputedStyle(e).boxShadow, focusVisible: e.matches(':focus-visible') }))
        expect(focused.focusVisible).toBe(true)
        await page.keyboard.press('Shift+Tab')
        await page.keyboard.press('Tab')
        await expect(page.getByLabel('用户名',{exact:true})).toBeFocused()
        return { ...(await geometry(page,'login',width,dark)), tabs:n, focused }
      })
      await record('login-button-contrast-' + tag, async () => contrast(page.getByRole('button',{name:'登录',exact:true})))
      await record('admin-account-layout-' + tag, async () => {
        await login(page,adminCreds,'#/users',dark)
        await expect(page.getByRole('region',{name:'用户管理'})).toBeVisible()
        await page.getByRole('searchbox',{name:'搜索用户名'}).fill(managed.username)
        await expect(page.getByText(managed.username,{exact:true})).toBeVisible()
        return geometry(page,'accounts',width,dark)
      })
      await record('account-dialog-keyboard-' + tag, async () => {
        const trigger = page.getByRole('button',{name:'创建用户',exact:true})
        await tabTo(page,trigger); await page.keyboard.press('Enter')
        const dialog = page.getByRole('dialog',{name:'创建普通用户',exact:true})
        await expect(dialog).toBeVisible()
        await expect(dialog.getByLabel('用户名',{exact:true})).toBeVisible()
        await expect(dialog.getByLabel('密码',{exact:true})).toBeVisible()
        await geometry(page,'account-dialog',width,dark)
        await page.keyboard.press('Escape'); await expect(dialog).toHaveCount(0); await expect(trigger).toBeFocused()
      })
      await record('dangerous-confirmation-focus-' + tag, async () => {
        const trigger = page.getByRole('button',{name:'授予管理员',exact:true})
        await expect(trigger).toBeEnabled()
        await tabTo(page,trigger); await page.keyboard.press('Enter')
        const dialog = page.getByRole('dialog',{name:'修改 '+managed.username+' 的角色'})
        await expect(dialog).toBeVisible()
        await expect(dialog.getByText('普通用户 → 管理员')).toBeVisible()
        await geometry(page,'role-dialog',width,dark)
        await page.keyboard.press('Escape'); await expect(dialog).toHaveCount(0); await expect(trigger).toBeFocused()
      })
      if (width < 768) await record('mobile-navigation-keyboard-' + tag, async () => {
        const trigger = page.getByRole('button',{name:'打开导航',exact:true})
        await tabTo(page,trigger); await page.keyboard.press('Enter')
        const dialog = page.getByRole('dialog',{name:'主导航',exact:true})
        await expect(dialog).toBeVisible(); await geometry(page,'nav',width,dark)
        await page.keyboard.press('Escape'); await expect(dialog).toHaveCount(0); await expect(trigger).toBeFocused()
        await page.keyboard.press('Enter'); await tabTo(page,dialog.getByRole('link',{name:'API 草稿管理',exact:true})); await page.keyboard.press('Enter')
        await expect(dialog).toHaveCount(0); await expect(page.getByRole('region',{name:'API 草稿',exact:true})).toBeVisible()
      })
      await record('draft-form-layout-' + tag, async () => {
        await page.goto('/#/drafts/new'); await theme(page,dark)
        const name = page.getByLabel('API 名称',{exact:true})
        await expect(name).toBeVisible(); await name.fill('FE-I004 layout ' + randomUUID())
        await page.getByLabel('HTTP 方法',{exact:true}).selectOption('GET')
        await page.getByLabel('上游地址',{exact:true}).fill('http://127.0.0.1:9')
        await page.getByLabel('上游路径',{exact:true}).fill('/stock')
        await page.getByLabel('填写输入字段定义',{exact:true}).check()
        await page.getByLabel('上游认证',{exact:true}).selectOption('NONE')
        await page.getByRole('button',{name:'添加输入字段',exact:true}).click()
        await page.getByLabel('位置',{exact:true}).selectOption('QUERY')
        await page.getByLabel('字段名称',{exact:true}).fill('warehouse_identifier_long_field')
        await page.getByLabel('类型',{exact:true}).selectOption('STRING')
        await page.getByLabel('必填',{exact:true}).selectOption('true')
        const g = await geometry(page,'draft-form',width,dark)
        await page.getByRole('button',{name:'保存草稿',exact:true}).click()
        await expect(page.getByRole('heading',{name:'草稿详情',exact:true})).toBeVisible()
        const id = new URL(page.url()).hash.slice('#/drafts/'.length)
        expect(id).toMatch(/^[0-9a-f-]{36}$/)
        await geometry(page,'draft-detail',width,dark)
        await page.getByRole('link',{name:'首次发布检查',exact:true}).click()
        const publish = page.getByRole('button',{name:'首次发布',exact:true})
        await expect(publish).toBeEnabled()
        await geometry(page,'publish-check',width,dark)
        const received = page.waitForResponse(r => r.url().endsWith('/api/admin/api-drafts/'+id+'/publication') && r.request().method()==='POST')
        await publish.press('Enter'); const r=await received; expect(r.status()).toBe(200)
        const v=await r.json(); expect(v.sourceDraftId).toBe(id); expect(v.versionNumber).toBe(1)
        await expect(page.getByText('此来源已有配置版本 1',{exact:true})).toBeVisible()
        await geometry(page,'publish-receipt',width,dark)
        return { ...g, publishedV1:true }
      })
    } finally { await ctx.close() }
    const user = await context(width,dark)
    try {
      await record('catalog-list-detail-layout-' + tag, async () => {
        await login(user.page,reader,'#/catalog',dark)
        await expect(catalog(user.page).getByRole('link',{name:/ · /}).first()).toBeVisible()
        await geometry(user.page,'catalog-list',width,dark)
        await user.page.goto('/#/catalog/'+first.id); await theme(user.page,dark); await detail(user.page,first)
        const g=await geometry(user.page,'catalog-detail',width,dark)
        await user.page.reload(); await theme(user.page,dark); await detail(user.page,first)
        return g
      })
      await record('copy-button-contrast-' + tag, async () => contrast(copy(user.page)))
      await record('clipboard-keyboard-' + tag, async () => {
        await user.ctx.grantPermissions(['clipboard-read','clipboard-write'],{origin})
        const page=user.page, button=copy(page); await page.evaluate(()=>navigator.clipboard.writeText('sentinel'))
        const requests=[]; const onRequest=r=>{if(new URL(r.url()).pathname.startsWith('/api/')) requests.push(r.method()+' '+new URL(r.url()).pathname)}
        page.on('request',onRequest); const address=page.url()
        try {
          await tabTo(page,button); await page.keyboard.press('Enter')
          await expect(catalog(page).getByRole('status')).toHaveText('路径已复制。')
          await expect.poll(()=>page.evaluate(()=>navigator.clipboard.readText())).toBe(first.path)
          await expect(button).toBeFocused()
          await page.evaluate(()=>navigator.clipboard.writeText('sentinel2')); await page.keyboard.press('Space')
          await expect.poll(()=>page.evaluate(()=>navigator.clipboard.readText())).toBe(first.path)
          await expect(button).toBeFocused(); await expect(page).toHaveURL(address); expect(requests).toEqual([])
          const box=await button.boundingBox(); expect(box.width).toBeGreaterThanOrEqual(24); expect(box.height).toBeGreaterThanOrEqual(24)
          await capture(page,'copy-success-'+tag); return { realClipboard:true, keys:['Enter','Space'], requests, target:{width:box.width,height:box.height} }
        } finally { page.off('request',onRequest) }
      })
      if(width<768) await record('table-keyboard-scroll-'+tag,async()=>{
        const page=user.page, table=catalog(page).getByRole('table',{name:'输入字段定义',exact:true})
        const scroll=table.locator('xpath=..')
        const dimensions=await scroll.evaluate(el=>({client:el.clientWidth,scroll:el.scrollWidth,tabIndex:el.tabIndex}))
        log('TABLE',dimensions)
        if(dimensions.scroll>dimensions.client){
          await tabTo(page,scroll)
          for(let i=0;i<30;i++)await page.keyboard.press('ArrowRight')
          await expect.poll(()=>scroll.evaluate(el=>el.scrollLeft+el.clientWidth>=el.scrollWidth-2)).toBe(true)
          const visible=await scroll.evaluate(el=>{const a=el.getBoundingClientRect(),b=el.querySelector('thead th:last-child').getBoundingClientRect();return b.left>=a.left-2&&b.right<=a.right+2})
          expect(visible).toBe(true)
        }
        await capture(page,'table-keyboard-'+tag);return dimensions
      })
    }finally{await user.ctx.close()}
  }
  for(const mode of ['native-denial','injected-rejection','unavailable','stale-navigation','stale-reread']){
    const {ctx,page}=await context(390,false)
    try{
      await record('clipboard-'+mode,async()=>{
        await login(page,reader,'#/catalog/'+first.id); await detail(page,first)
        if(mode==='native-denial'){
          const session=await ctx.newCDPSession(page)
          const browserSession=await browser.newBrowserCDPSession()
          try{
            const info=(await session.send('Target.getTargetInfo')).targetInfo
            if(!info.browserContextId)blocked('No isolated context ID for CDP permission')
            try{await browserSession.send('Browser.setPermission',{permission:{name:'clipboard-write',allowWithoutSanitization:false},setting:'denied',origin,browserContextId:info.browserContextId})}
            catch(e){blocked('Native permission configuration unavailable: '+String(e.message))}
            const permission=await page.evaluate(()=>navigator.permissions.query({name:'clipboard-write'}).then(x=>x.state))
            log('PERMISSION',{mode,permission});if(permission!=='denied')blocked('Browser permission is not denied: '+permission)
          }finally{await session.detach();await browserSession.detach()}
        }else if(mode==='injected-rejection'){
          await page.evaluate(()=>{Object.defineProperty(navigator.clipboard,'writeText',{configurable:true,value:()=>Promise.reject(new DOMException('Injected denial','NotAllowedError'))})})
        }else if(mode==='unavailable'){
          await page.evaluate(()=>{Object.defineProperty(navigator,'clipboard',{configurable:true,value:undefined})})
        }else{
          await page.evaluate(()=>{window.__fei004Writes=0;Object.defineProperty(navigator.clipboard,'writeText',{configurable:true,value:()=>{window.__fei004Writes++;return new Promise(resolve=>{window.__fei004Resolve=resolve})}})})
        }
        const requests=[];const url=page.url();const listener=r=>{if(new URL(r.url()).pathname.startsWith('/api/'))requests.push(r.method()+' '+new URL(r.url()).pathname)}
        page.on('request',listener)
        await copy(page).press('Enter')
        if(mode.startsWith('stale')){
          await expect(catalog(page).getByRole('status')).toHaveText('正在复制…')
          await copy(page).press('Enter');expect(await page.evaluate(()=>window.__fei004Writes)).toBe(1)
          expect(requests).toEqual([]);await expect(page).toHaveURL(url);page.off('request',listener)
          if(mode==='stale-navigation'){await page.evaluate(id=>{location.hash='#/catalog/'+id},second.id);await detail(page,second)}
          else{await catalog(page).getByRole('button',{name:'重新读取 API 文档',exact:true}).click();await detail(page,first)}
          await page.evaluate(()=>window.__fei004Resolve())
          await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))))
          await expect(catalog(page).getByRole('status')).toHaveText('')
          return {mode:'injected delayed clipboard',feedbackIsolated:true}
        }
        await expect(catalog(page).getByRole('status')).toHaveText('复制失败，请手动选择路径复制。')
        await expect(copy(page)).toBeFocused();await expect(page).toHaveURL(url);expect(requests).toEqual([])
        await capture(page,'clipboard-'+mode);return {mode,requests,feedback:'failure'}
      })
    }finally{await ctx.close()}
  }
  await record('narrow-table-touch-scroll',async()=>{
    const {ctx,page}=await context(390,false,true)
    try{
      await login(page,reader,'#/catalog/'+first.id);await detail(page,first)
      const scroll=catalog(page).getByRole('table',{name:'输入字段定义',exact:true}).locator('xpath=..')
      await scroll.scrollIntoViewIfNeeded();const box=await scroll.boundingBox()
      const before=await scroll.evaluate(el=>({client:el.clientWidth,scroll:el.scrollWidth,x:el.scrollLeft}))
      if(before.scroll<=before.client)return {...before,overflow:false}
      const s=await ctx.newCDPSession(page);const x=box.x+box.width-20,y=box.y+Math.min(30,box.height/2)
      try{
        await s.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x,y}]})
        for(let i=1;i<=8;i++)await s.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[{x:x-i*(box.width-40)/8,y}]})
        await s.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]})
      }finally{await s.detach()}
      await expect.poll(()=>scroll.evaluate(el=>el.scrollLeft+el.clientWidth>=el.scrollWidth-2)).toBe(true)
      await capture(page,'table-touch');return{...before,after:await scroll.evaluate(el=>el.scrollLeft)}
    }finally{await ctx.close()}
  })
  for(const width of [1440,390,320])await record('forced-password-change-layout-'+width,async()=>{
    const target=await account(),{ctx,page}=await context(width)
    try{
      const a=await context(width)
      const temporary=randomUUID(),newPassword=randomUUID();secrets.push(temporary,newPassword)
      try{
        await login(a.page,adminCreds,'#/users')
        await a.page.getByRole('searchbox',{name:'搜索用户名'}).fill(target.username)
        await a.page.getByRole('button',{name:'重置密码',exact:true}).click()
        const d=a.page.getByRole('dialog',{name:'重置 '+target.username+' 的密码'})
        await expect(d).toBeVisible();await d.getByLabel('临时密码').fill(temporary);await d.getByRole('button',{name:'确认重置密码'}).click()
        await expect(a.page.getByRole('region',{name:'用户管理'}).getByRole('status')).toContainText('已重置用户 '+target.username)
      }finally{await a.ctx.close()}
      await page.goto('/');await page.getByLabel('用户名',{exact:true}).fill(target.username);await page.getByLabel('密码',{exact:true}).fill(temporary);await page.getByRole('button',{name:'登录',exact:true}).press('Enter')
      await expect(page.getByRole('heading',{name:'设置新密码',exact:true})).toBeVisible()
      await expect(page.getByLabel('新密码',{exact:true})).toBeVisible();const g=await geometry(page,'forced-password',width,false)
      await page.getByLabel('新密码',{exact:true}).fill(newPassword);await page.getByRole('button',{name:'设置新密码',exact:true}).press('Enter')
      await expect(page.getByRole('heading',{name:'登录',exact:true})).toBeVisible()
      await login(page,{username:target.username,password:newPassword});return g
    }finally{await ctx.close()}
  })
  const consoleDoc=await published('库存查询')
  await checkConsoleLayout(reader,consoleDoc)
  await keyLayouts()
}
try { await main() } catch(e){results.push({name:'harness-setup-or-unhandled',status:'BLOCKED',error:sanitize(String(e?.message||e))});log('RESULT',results.at(-1))}
finally{
  await admin.dispose();await browser.close()
  const counts=Object.fromEntries(['PASS','FAIL','BLOCKED'].map(s=>[s,results.filter(x=>x.status===s).length]))
  await writeFile(join(out,'results.json'),JSON.stringify({results,counts,limitations:['Original 71 probes use Claude CSS; 26 additional console probes cover all six theme tokens in light/dark at 1440/390 plus Claude 320, no theme-switch feature claim; 6 additional Key metadata layout cases, no one-time credential screenshots','Flat surface sampled text contrast only, not full WCAG AA','Chromium only','Optional backend session fault fixture not enabled','Conflict/recovery and permission regressions additionally covered by unchanged real E2E; no claim of every scenario at every viewport']},null,2))
  log('SUMMARY',counts)
  if(!results.length||counts.FAIL||counts.BLOCKED)process.exitCode=1
}

