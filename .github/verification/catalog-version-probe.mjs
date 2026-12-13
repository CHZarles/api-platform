import { createRequire } from 'node:module'
import { randomUUID } from 'node:crypto'
import { join } from 'node:path'
import { writeFile, readFile } from 'node:fs/promises'
const { chromium, request, expect } = createRequire(join(process.cwd(),'package.json'))('@playwright/test')
const origin='http://127.0.0.1:4173'
const stage=process.argv[2], statePath=process.argv[3]
if(!['enabled','disabled'].includes(stage)||!statePath)throw Error('Missing isolated version stage')
const credentials={username:process.env.E2E_ADMIN_USERNAME,password:process.env.E2E_ADMIN_PASSWORD}
const admin=await request.newContext({baseURL:origin})
const browser=await chromium.launch()
const context=await browser.newContext({baseURL:origin,viewport:{width:1440,height:900},reducedMotion:'reduce'})
const page=await context.newPage()
const summary={stage,checks:[]}
function pass(name){summary.checks.push(name)}
let headers
async function loginAdmin(){
 const csrf=await(await admin.get('/api/auth/csrf')).json()
 expect((await admin.post('/api/auth/login',{headers:{[csrf.headerName]:csrf.token},form:credentials})).status()).toBe(200)
 const token=await(await admin.get('/api/auth/csrf')).json()
 headers={[token.headerName]:token.token}
}
async function userLogin(apiId){
 const user={username:'catalog-version-'+randomUUID(),password:randomUUID()}
 expect((await admin.post('/api/admin/users',{headers,data:user})).status()).toBe(201)
 await page.goto('/#/catalog/'+apiId)
 await page.getByLabel('用户名',{exact:true}).fill(user.username)
 await page.getByLabel('密码',{exact:true}).fill(user.password)
 await page.getByRole('button',{name:'登录',exact:true}).click()
 await expect(page.getByRole('heading',{name:'控制台',exact:true})).toBeVisible()
}
const name1='多版本验收 V1', name2='多版本验收 V2', example1='{"stock":1}',example2='{ "stock":9007199254740993 }'
async function visibleVersion(apiId,version,name,example,field){
 const region=page.getByRole('region',{name:'API 目录',exact:true})
 await expect(region.getByRole('heading',{name:'API 文档',exact:true})).toBeVisible()
 await expect(region.getByText(name,{exact:true})).toBeVisible()
 await expect(region.getByText('/api/invoke/'+apiId,{exact:true})).toBeVisible()
 await expect(region.getByText('版本号',{exact:true}).locator('..').getByText(String(version),{exact:true})).toBeVisible()
 await expect(region.locator('pre').filter({hasText:'"stock"'})).toHaveJSProperty('textContent',example)
 if(field)await expect(region.getByText(field,{exact:true})).toBeVisible()
 const actual=await page.request.get('/api/catalog/'+apiId)
 expect(actual.status()).toBe(200)
 const value=await actual.json()
 expect(value.versionNumber).toBe(version)
 expect(value.invocationPath).toBe('/api/invoke/'+apiId)
 expect(value.name).toBe(name)
 expect(value.responseExample).toBe(example)
 expect(Object.keys(value).sort()).toEqual(['apiId','inputFields','invocationPath','method','name','responseExample','versionNumber'].sort())
}
try{
 await loginAdmin()
 if(stage==='enabled'){
  const sourceId=randomUUID(), config={name:name1,method:'GET',upstreamBaseUrl:'http://127.0.0.1:9',upstreamPath:'/isolated',upstreamAuth:'NONE',inputFields:[],responseExample:example1}
  expect((await admin.post('/api/admin/api-drafts',{headers,data:{id:sourceId,...config}})).status()).toBe(201)
  const initial=await admin.post('/api/admin/api-drafts/'+sourceId+'/publication',{headers,data:{revision:0}})
  expect(initial.status()).toBe(200)
  const v1=await initial.json(),apiId=v1.apiId
  expect(v1.versionNumber).toBe(1)
  await userLogin(apiId);await visibleVersion(apiId,1,name1,example1);pass('actual V1 public UI')
  const workId=randomUUID(), root='/api/admin/apis/'+apiId+'/working-drafts', path=root+'/'+workId
  const created=await admin.post(root,{headers,data:{id:workId,baseVersionNumber:1}})
  expect(created.status()).toBe(201);expect(created.headers().location).toBe(path)
  const changed={...config,name:name2,inputFields:[{location:'QUERY',name:'warehouse',type:'STRING',required:false}],responseExample:example2}
  const saved=await admin.put(path,{headers,data:{revision:0,configuration:changed}})
  expect(saved.status()).toBe(200);expect((await saved.json()).revision).toBe(1)
  const publication=await admin.post(path+'/publication',{headers,data:{revision:1}})
  expect(publication.status()).toBe(200)
  const v2=await publication.json();expect(v2.versionNumber).toBe(2);expect(v2.apiId).toBe(apiId);expect(v2.sourceDraftId).toBe(workId)
  const writes=[];page.on('request',r=>{if(new URL(r.url()).pathname.startsWith('/api/')&&r.method()!=='GET')writes.push(r.method())})
  await page.getByRole('button',{name:'重新读取 API 文档',exact:true}).click()
  await visibleVersion(apiId,2,name2,example2,'warehouse')
  await expect(page.getByText(name1,{exact:true})).toHaveCount(0)
  expect(writes).toEqual([]);pass('actual V2 UI same stable path and new raw fields; GET-only reread')
  const prior=await admin.get('/api/admin/api-drafts/'+sourceId+'/publication')
  expect(prior.status()).toBe(200);expect((await prior.json()).versionNumber).toBe(1);pass('initial source receipt remains V1')
  await writeFile(statePath,JSON.stringify({apiId,sourceId,workId}))
 }else{
  const {apiId,sourceId,workId}=JSON.parse(await readFile(statePath,'utf8'))
  await userLogin(apiId);await visibleVersion(apiId,2,name2,example2,'warehouse');pass('V2 public UI after restart flag disabled')
  const prior=await admin.get('/api/admin/api-drafts/'+sourceId+'/publication')
  expect(prior.status()).toBe(200);expect((await prior.json()).versionNumber).toBe(1)
  const second=await admin.get('/api/admin/apis/'+apiId+'/publications/'+workId)
  expect(second.status()).toBe(200);expect((await second.json()).versionNumber).toBe(2);pass('both immutable receipts preserved')
  const id=randomUUID(),root='/api/admin/apis/'+apiId+'/working-drafts'
  const next=await admin.post(root,{headers,data:{id,baseVersionNumber:2}})
  expect(next.status()).toBe(201)
  const rejected=await admin.post(root+'/'+id+'/publication',{headers,data:{revision:0}})
  expect(rejected.status()).toBe(409);expect((await rejected.json()).code).toBe('API_REPUBLICATION_DISABLED')
  await page.getByRole('button',{name:'重新读取 API 文档',exact:true}).click()
  await visibleVersion(apiId,2,name2,example2,'warehouse');pass('disabled flag rejects new V3 but retains V2')
 }
 console.log('CATALOG_VERSION_ACCEPTANCE '+JSON.stringify(summary))
} finally {await context.close();await browser.close();await admin.dispose()}
