import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import App from '../../App'

const id = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const otherId = '8f86a16c-4598-48bc-9762-28ec7fbd80e8'
const secret = 'apk_' + 'A'.repeat(43) // synthetic, never a real credential
const key = { id, createdAt: '2026-12-12T01:02:03Z', revokedAt: null }
const revoked = { ...key, revokedAt: '2026-12-12T02:03:04Z' }
const identity = { user: { id: '2', username: 'reader', role: 'USER' }, expiresAt: '2027-01-01T00:00:00Z', mustChangePassword: false }
const token = { headerName: 'X-CSRF-TOKEN', token: 'fixture-csrf' }
const detail = { apiId: id, invocationPath: '/api/invoke/'+id, versionNumber: 1, name: '库存查询', method: 'GET', inputFields: [] }
const json = (body: unknown, status=200, headers: Record<string,string>={}) => Response.json(body,{status,headers:{'Cache-Control':'no-store',...headers}})
const problem = (status:number,code:string) => json({code,message:'fixture',request_id:'fixture-request'},status)
const created = () => json({key,secret},201,{Location:'/api/keys/'+id})
const empty = () => json({items:[],nextAfter:null})
function deferred() { let resolve!: (r: Response)=>void; const promise=new Promise<Response>(r=>{resolve=r});return {promise,resolve} }
function setup(handler: (path:string,init?:RequestInit)=>Response|Promise<Response>, hash='#/keys', actor=identity) {
  window.history.replaceState(null,'',hash)
  vi.spyOn(crypto,'randomUUID').mockReturnValue(id)
  const fetchMock=vi.fn(async(path:string,init?:RequestInit)=>{
    if(path==='/api/auth/me')return json(actor)
    if(path==='/api/auth/csrf')return json(token)
    if(path==='/api/auth/logout')return new Response(null,{status:204})
    if(path==='/api/catalog')return json({items:[],nextAfter:null})
    if(path==='/api/catalog/'+id)return json(detail)
    return handler(path,init)
  })
  vi.stubGlobal('fetch',fetchMock)
  const view=render(<App/>)
  const user=userEvent.setup()
  const writes=()=>fetchMock.mock.calls.filter(([path,init])=>path.startsWith('/api/keys')&&init?.method==='POST')
  return {view,user,fetchMock,writes}
}
async function navigate(hash:string) {
  await act(async()=>{window.location.hash=hash;window.dispatchEvent(new HashChangeEvent('hashchange'))})
}
async function create(user:ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole('button',{name:'创建 API Key',exact:true}))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button',{name:'确认创建',exact:true}))
}
afterEach(()=>{cleanup();vi.restoreAllMocks();vi.unstubAllGlobals();window.history.replaceState(null,'','/')})

test('normal USER has actual second navigation entry and reads own paginated metadata only',async()=>{
  const {user,fetchMock,writes}=setup(path=>path==='/api/keys'?json({items:[key],nextAfter:id}):path==='/api/keys?after='+id?json({items:[{...revoked,id:otherId}],nextAfter:null}):empty(),'#/catalog')
  expect(await screen.findByRole('link',{name:'API Keys',exact:true})).toBeTruthy()
  expect(fetchMock.mock.calls.some(([p])=>p.startsWith('/api/keys'))).toBe(false)
  await user.click(screen.getByRole('link',{name:'API Keys',exact:true}))
  await screen.findByText(id,{exact:true})
  expect(screen.getByText('有效',{exact:true})).toBeTruthy()
  await user.click(screen.getByRole('link',{name:'下一页'}))
  await screen.findByText(otherId,{exact:true})
  expect(screen.getByText('已撤销',{exact:true})).toBeTruthy()
  expect(screen.queryByText(id,{exact:true})).toBeNull()
  expect(writes()).toHaveLength(0)
})
test('ADMIN deep link rejects without reading any Key or mounting user navigation',async()=>{
  const {fetchMock}=setup(()=>empty(),'#/keys/'+id,{...identity,user:{id:'1',username:'admin',role:'ADMIN'}})
  await screen.findByText('当前账号不能管理个人 API Key。')
  expect(screen.queryByRole('link',{name:'API Keys',exact:true})).toBeNull()
  expect(fetchMock.mock.calls.some(([p])=>p.startsWith('/api/keys'))).toBe(false)
})
test('restricted identity does not mount Key or read metadata',async()=>{
  const {fetchMock}=setup(()=>empty(),'#/keys',{...identity,mustChangePassword:true})
  await screen.findByRole('heading',{name:'设置新密码'})
  expect(fetchMock.mock.calls.some(([p])=>p.startsWith('/api/keys'))).toBe(false)
})
test('catalog document links to real Key management for USER, without eager Key request',async()=>{
  const {user,fetchMock}=setup(()=>empty(),'#/catalog/'+id)
  const link=await screen.findByRole('link',{name:'管理 API Keys',exact:true})
  expect(fetchMock.mock.calls.some(([p])=>p.startsWith('/api/keys'))).toBe(false)
  await user.click(link)
  await screen.findByText('暂无 API Key')
})
test('creation saves only public recovery address before POST; secret displayed once and explicitly copied',async()=>{
  const {user,writes,fetchMock}=setup((path,init)=>{
    if(init?.method==='POST'){expect(window.location.hash).toBe('#/keys/'+id);return created()}
    return path==='/api/keys/'+id?json(key):empty()
  })
  await screen.findByText('暂无 API Key')
  await create(user)
  await screen.findByText(secret,{exact:true})
  expect(writes()).toHaveLength(1)
  expect(JSON.stringify(window.history.state)).not.toContain(secret)
  expect(window.location.href).not.toContain(secret)
  const write=vi.spyOn(navigator.clipboard,'writeText').mockResolvedValue(undefined)
  expect(write).not.toHaveBeenCalled()
  await user.click(screen.getByRole('button',{name:'复制密钥'}))
  expect(write).toHaveBeenCalledWith(secret)
  await user.click(screen.getByRole('button',{name:'我已安全保存'}))
  expect(screen.queryByText(secret,{exact:true})).toBeNull()
  await user.click(screen.getByRole('button',{name:'重新核对 Key'}))
  await screen.findByText('有效',{exact:true})
  expect(screen.queryByText(secret,{exact:true})).toBeNull()
  expect(fetchMock.mock.calls.filter(([p])=>p==='/api/keys/'+id).length).toBeGreaterThan(0)
  expect(writes()).toHaveLength(1)
})
test('reload of public receipt only reads metadata, never restores or submits secret',async()=>{
  const {view,user,writes,fetchMock}=setup((path,init)=>init?.method==='POST'?created():path==='/api/keys/'+id?json(key):empty())
  await screen.findByText('暂无 API Key')
  await create(user);await screen.findByText(secret)
  view.unmount();render(<App/>)
  await screen.findByText('有效',{exact:true})
  expect(screen.queryByText(secret)).toBeNull()
  expect(writes()).toHaveLength(1)
  expect(fetchMock.mock.calls.some(([p])=>p==='/api/keys/'+id)).toBe(true)
})
test.each(['lost','malformed','not-found'])('unknown create %s only reads original ID; not found is not final failure',async outcome=>{
  const {user,writes,fetchMock}=setup((path,init)=>{
    if(init?.method==='POST')return outcome==='malformed'?json({key,secret},201):problem(503,'KEY_CREATE_OUTCOME_UNKNOWN')
    if(path==='/api/keys/'+id)return outcome==='not-found'?problem(404,'KEY_NOT_FOUND'):json(key)
    return empty()
  })
  await screen.findByText('暂无 API Key')
  await create(user)
  await screen.findByText('暂时无法确认此次创建，请按原编号核对。')
  if(outcome==='not-found')await screen.findByText('本次未查到 Key，不代表原操作最终失败。')
  else await screen.findByText('有效',{exact:true})
  expect(window.location.hash).toBe('#/keys/'+id)
  expect(fetchMock.mock.calls.some(([p,init])=>p==='/api/keys/'+id&&init?.method!=='POST')).toBe(true)
  expect(screen.queryByText(secret)).toBeNull()
  expect(writes()).toHaveLength(1)
})
test('confirmed revoke updates server metadata and never displays secret',async()=>{
  let removed=false
  const {user,writes}=setup((path,init)=>{if(init?.method==='POST'){removed=true;return json(revoked)}return json(removed?revoked:key)},'#/keys/'+id)
  await screen.findByText('有效',{exact:true})
  await user.click(screen.getByRole('button',{name:'撤销 Key',exact:true}))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button',{name:'确认撤销'}))
  await screen.findByText('已撤销',{exact:true})
  expect(screen.queryByRole('button',{name:'撤销 Key',exact:true})).toBeNull()
  expect(writes()).toHaveLength(1)
  expect(writes()[0][0]).toBe('/api/keys/'+id+'/revoke')
  expect(writes()[0][1]?.body).toBeUndefined()
})
test('unknown revoke re-reads only original ID and requires explicit action for another attempt',async()=>{
  const {user,writes}=setup((path,init)=>init?.method==='POST'?problem(503,'KEY_REVOKE_OUTCOME_UNKNOWN'):json(key),'#/keys/'+id)
  await screen.findByText('有效',{exact:true})
  await user.click(screen.getByRole('button',{name:'撤销 Key',exact:true}))
  await user.click(within(await screen.findByRole('dialog')).getByRole('button',{name:'确认撤销'}))
  await screen.findByText('暂时无法确认此次撤销，请按原编号核对。')
  await screen.findByText('有效',{exact:true})
  expect(writes()).toHaveLength(1)
})
test.each(['leave','logout','pagehide'])('late create response after %s cannot display secret or replay POST',async mode=>{
  const pending=deferred()
  const {user,writes}=setup((path,init)=>init?.method==='POST'?pending.promise:path==='/api/keys/'+id?json(key):empty())
  await screen.findByText('暂无 API Key')
  await create(user)
  await waitFor(()=>expect(writes()).toHaveLength(1))
  if(mode==='leave'){await navigate('#/catalog');await screen.findByRole('heading',{name:'API 目录'})}
  else if(mode==='logout'){await user.click(screen.getByRole('button',{name:'退出登录'}));await screen.findByRole('heading',{name:'登录'})}
  else {act(()=>window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})));act(()=>window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true})));await screen.findByText('有效',{exact:true})}
  await act(async()=>pending.resolve(created()))
  expect(screen.queryByText(secret)).toBeNull()
  expect(writes()).toHaveLength(1)
})
test('pagehide clears displayed secret synchronously; persisted restore only reads metadata',async()=>{
  const {user,writes}=setup((path,init)=>init?.method==='POST'?created():path==='/api/keys/'+id?json(key):empty())
  await screen.findByText('暂无 API Key');await create(user);await screen.findByText(secret)
  act(()=>window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})))
  expect(document.body.textContent).not.toContain(secret)
  act(()=>window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true})))
  await screen.findByText('有效',{exact:true})
  expect(screen.queryByText(secret)).toBeNull();expect(writes()).toHaveLength(1)
})
test('read failure remains a failure, not empty list; reload is GET',async()=>{
  let reads=0
  const {user,writes}=setup(()=>++reads===1?problem(503,'KEY_READ_FAILED'):empty())
  await screen.findByText('暂时无法读取 API Key，请重试。')
  expect(screen.queryByText('暂无 API Key')).toBeNull()
  await user.click(screen.getByRole('button',{name:'重新读取 Key 列表'}))
  await screen.findByText('暂无 API Key');expect(writes()).toHaveLength(0)
})
