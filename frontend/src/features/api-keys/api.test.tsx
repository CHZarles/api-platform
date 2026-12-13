import { afterEach, describe, expect, test, vi } from 'vitest'
import { createKey, getKey, isKeyRejection, KeyBoundaryError, listKeys, revokeKey } from './api'
import { AuthError, type Token } from '../../auth'

const id = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const nextId = '8f86a16c-4598-48bc-9762-28ec7fbd80e8'
const earlierId = '6f86a16c-4598-48bc-9762-28ec7fbd80e8'
const key = { id, createdAt: '2026-12-12T01:02:03.123456789Z', revokedAt: null }
const revoked = { ...key, revokedAt: '2026-12-12T02:03:04Z' }
// Deterministic synthetic bytes, not a real credential.
const secret = 'apk_' + 'A'.repeat(43)
const csrf = { headerName: 'X-CSRF-TOKEN', token: 'fixture-csrf' }
const created = { key, secret }
const opts = { credentials: 'same-origin', cache: 'no-store', redirect: 'error' }
function response(value: unknown, status = 200, headers: Record<string,string> = {}) {
  return Response.json(value, { status, headers: { 'Cache-Control': 'no-store', ...headers } })
}
function creation(value: unknown = created, status = 201, location = '/api/keys/' + id) {
  return response(value, status, { Location: location })
}
function reject(status: number, code: string, message = 'fixture server message') {
  return response({ code, message, request_id: 'fixture-request' }, status)
}
function useFetch(...responses: Response[]) {
  const fetchMock = vi.fn()
  for (const value of responses) fetchMock.mockResolvedValueOnce(value)
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}
afterEach(() => vi.unstubAllGlobals())

test('all four Key operations use exact same-origin request contracts and no automatic retries', async () => {
  const list = { items: [key], nextAfter: id }
  const last = { items: [{ ...revoked, id: nextId }], nextAfter: null }
  const signal = new AbortController().signal
  const fetchMock = useFetch(response(list), response(last), response(key), creation(), response(revoked))
  expect(await listKeys()).toEqual(list)
  expect(await listKeys(id, signal)).toEqual(last)
  expect(await getKey(id)).toEqual(key)
  expect(await createKey(id, csrf)).toEqual(created)
  expect(await revokeKey(id, csrf)).toEqual(revoked)
  expect(fetchMock.mock.calls.map(([path]) => path)).toEqual(['/api/keys', '/api/keys?after=' + id, '/api/keys/' + id, '/api/keys', '/api/keys/' + id + '/revoke'])
  for (const [,init] of fetchMock.mock.calls) {
    expect(init).toMatchObject(opts)
    expect(new Headers(init.headers).get('Accept')).toBe('application/json')
  }
  for (const [,init] of fetchMock.mock.calls.slice(0,3)) {
    expect(init.method ?? 'GET').toBe('GET')
    expect(init.body).toBeUndefined()
    expect(new Headers(init.headers).has(csrf.headerName)).toBe(false)
  }
  expect(fetchMock.mock.calls[1][1].signal).toBe(signal)
  const create = fetchMock.mock.calls[3][1]
  expect(create.method).toBe('POST')
  expect(new Headers(create.headers).get('Content-Type')).toBe('application/json')
  expect(new Headers(create.headers).get(csrf.headerName)).toBe(csrf.token)
  expect(create.body).toBe(JSON.stringify({id}))
  const revoke = fetchMock.mock.calls[4][1]
  expect(revoke.method).toBe('POST')
  expect(new Headers(revoke.headers).get(csrf.headerName)).toBe(csrf.token)
  expect(revoke.body).toBeUndefined()
  expect(new Headers(revoke.headers).has('Content-Type')).toBe(false)
})

test.each([id.toUpperCase(), id+'\n', id.replace('-48bc-', '-18bc-'), id.replace('-9762-', '-1762-'), 'other', ''])('noncanonical public ID cannot enter URL or write body %j', async invalid => {
  const fetchMock = useFetch()
  for (const call of [() => listKeys(invalid), () => getKey(invalid), () => createKey(invalid,csrf), () => revokeKey(invalid,csrf)]) {
    await expect(call()).rejects.toMatchObject({ kind: 'invalid-input' })
  }
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  ['duplicate IDs', {items:[key,key],nextAfter:id}, undefined],
  ['reverse order', {items:[{...key,id:nextId},key],nextAfter:null}, undefined],
  ['equal cursor', {items:[key],nextAfter:id}, id],
  ['before cursor', {items:[{...key,id:earlierId}],nextAfter:null}, id],
  ['wrong nextAfter', {items:[key],nextAfter:nextId}, undefined],
  ['empty non-null cursor', {items:[],nextAfter:id}, undefined],
  ['missing cursor', {items:[key]}, undefined],
  ['extra outer member', {items:[],nextAfter:null,secret}, undefined],
  ['too many items', {items:Array.from({length:51},()=>key),nextAfter:null}, undefined],
] as const)('list rejects %s instead of returning empty or partial data', async (_label,value,after) => {
  const fetchMock=useFetch(response(value))
  await expect(listKeys(after)).rejects.toMatchObject({kind:'unverified-result'})
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('empty list with null cursor is valid', async () => {
  useFetch(response({items:[],nextAfter:null}))
  expect(await listKeys()).toEqual({items:[],nextAfter:null})
})

test.each([
  ['other ID', {...key,id:nextId}],
  ['missing revokedAt', {id,createdAt:key.createdAt}],
  ['secret member', {...key,secret}],
  ['digest member', {...key,digest:'fixture'}],
  ['owner member', {...key,ownerId:nextId}],
  ['bad date', {...key,createdAt:'2026-02-30T01:02:03Z'}],
  ['non UTC date', {...key,createdAt:'2026-12-12T01:02:03+08:00'}],
  ['number timestamp', {...key,createdAt:123}],
  ['invalid revoke time', {...key,revokedAt:'2026-12-12T25:02:03Z'}],
  ['trailing whitespace', {...key,createdAt:key.createdAt+'\n'}],
] as const)('metadata rejects %s and never returns secret/digest', async (_label,value) => {
  const fetchMock=useFetch(response(value))
  await expect(getKey(id)).rejects.toMatchObject({kind:'unverified-result'})
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test.each(['2026-12-12T01:02:03Z','2026-12-12T01:02:03.000Z','2026-12-12T01:02:03.123456Z','2024-02-29T01:02:03.1Z'])('valid UTC timestamp is preserved without truncation %s', async createdAt => {
  const value={...key,createdAt}
  useFetch(response(value))
  expect(await getKey(id)).toEqual(value)
})

test.each([
  ['wrong location', created, 201, '/api/keys/'+nextId],
  ['absolute location', created, 201, 'https://example.test/api/keys/'+id],
  ['wrong status', created, 200, '/api/keys/'+id],
  ['wrong metadata ID', {key:{...key,id:nextId},secret}, 201, '/api/keys/'+id],
  ['revoked metadata', {key:revoked,secret}, 201, '/api/keys/'+id],
  ['extra outer field', {...created,ownerId:nextId}, 201, '/api/keys/'+id],
  ['extra inner field', {key:{...key,secret},secret}, 201, '/api/keys/'+id],
  ['noncanonical last bits', {...created,secret:secret.slice(0,-1)+'B'}, 201, '/api/keys/'+id],
  ['padding', {...created,secret:secret+'='}, 201, '/api/keys/'+id],
  ['wrong alphabet', {...created,secret:secret.slice(0,-1)+'+'}, 201, '/api/keys/'+id],
  ['wrong prefix', {...created,secret:'bad_'+secret.slice(4)}, 201, '/api/keys/'+id],
  ['wrong length', {...created,secret:secret.slice(0,-1)}, 201, '/api/keys/'+id],
  ['trailing newline', {...created,secret:secret+'\n'}, 201, '/api/keys/'+id],
] as const)('invalid create receipt %s is unverified, never returns secret or retries', async (_label,value,status,location) => {
  const fetchMock=useFetch(creation(value,status,location))
  const failure=await createKey(id,csrf).catch(e=>e)
  expect(failure).toBeInstanceOf(KeyBoundaryError)
  expect(failure.kind).toBe('unverified-result')
  expect(String(failure)).not.toContain(secret)
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

test('missing location, wrong media type, no no-store and unrevoked response are not success', async () => {
  useFetch(response(created,201), new Response(JSON.stringify(created),{status:201,headers:{'Content-Type':'text/plain','Cache-Control':'no-store',Location:'/api/keys/'+id}}), Response.json(created,{status:201,headers:{Location:'/api/keys/'+id}}), response(key))
  await expect(createKey(id,csrf)).rejects.toMatchObject({kind:'unverified-result'})
  await expect(createKey(id,csrf)).rejects.toMatchObject({kind:'unverified-result'})
  await expect(createKey(id,csrf)).rejects.toMatchObject({kind:'unverified-result'})
  await expect(revokeKey(id,csrf)).rejects.toMatchObject({kind:'unverified-result'})
})

describe('strict, sanitized rejections', () => {
  test.each([[401,'SESSION_EXPIRED'],[401,'AUTHENTICATION_REQUIRED'],[403,'PASSWORD_CHANGE_REQUIRED'],[403,'FORBIDDEN'],[503,'KEY_READ_FAILED'],[503,'SESSION_READ_FAILED'],[503,'ACCOUNT_STATUS_READ_FAILED'],[404,'KEY_NOT_FOUND']] as const)('GET confirms %s %s with auth-compatible safe error', async (status,code)=>{
    const fetchMock=useFetch(reject(status,code,'untrusted '+secret))
    const failure=await getKey(id).catch(e=>e)
    expect(failure).toBeInstanceOf(AuthError)
    expect(isKeyRejection(failure,status,code)).toBe(true)
    expect(failure.problem.code).toBe(code)
    expect(JSON.stringify(failure)).not.toContain(secret)
    expect(String(failure)).not.toContain(secret)
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
  test.each([[409,'KEY_ID_EXISTS'],[403,'CSRF_TOKEN_INVALID'],[503,'KEY_CREATE_FAILED'],[503,'KEY_CREATE_OUTCOME_UNKNOWN'],[400,'INVALID_REQUEST'],[415,'UNSUPPORTED_MEDIA_TYPE'],[413,'KEY_BODY_TOO_LARGE']] as const)('create preserves exact status/code %s %s without automatic retry',async(status,code)=>{
    const fetchMock=useFetch(reject(status,code,secret))
    const failure=await createKey(id,csrf).catch(e=>e)
    expect(isKeyRejection(failure,status,code)).toBe(true)
    expect(JSON.stringify(failure)).not.toContain(secret)
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
  test.each([[404,'KEY_NOT_FOUND'],[503,'KEY_REVOKE_FAILED'],[503,'KEY_REVOKE_OUTCOME_UNKNOWN'],[403,'CSRF_TOKEN_INVALID']] as const)('revoke preserves exact status/code %s %s',async(status,code)=>{
    const fetchMock=useFetch(reject(status,code))
    const failure=await revokeKey(id,csrf).catch(e=>e)
    expect(isKeyRejection(failure,status,code)).toBe(true)
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
  test.each([
    [503,{code:'SESSION_EXPIRED',message:'fixture',request_id:'request'}],
    [500,{code:'KEY_CREATE_FAILED',message:'fixture',request_id:'request'}],
    [503,{code:'KEY_REVOKE_FAILED',message:'fixture',request_id:'request'}],
    [503,{code:'KEY_CREATE_FAILED',message:'fixture'}],
    [503,{code:'KEY_CREATE_FAILED',message:'fixture',request_id:'  '}],
    [503,{code:'KEY_CREATE_FAILED',message:'fixture',request_id:'request',secret}],
    [503,{code:'KEY_CREATE_FAILED',message:1,request_id:'request'}],
    [503,{code:'KEY_CREATE_FAILED',message:'fixture',request_id:'request',errors:[{message:'bad'}]}],
  ] as const)('status/code/shape mismatch is unverified rather than a known rollback',async(status,body)=>{
    const fetchMock=useFetch(response(body,status))
    const failure=await createKey(id,csrf).catch(e=>e)
    expect(failure).toBeInstanceOf(KeyBoundaryError)
    expect(failure.kind).toBe('unverified-result')
    expect(isKeyRejection(failure,503,'KEY_CREATE_FAILED')).toBe(false)
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
  test('network and malformed JSON errors cannot expose a raw credential or trigger retries',async()=>{
    const fetchMock=vi.fn().mockRejectedValueOnce(new Error(secret)).mockResolvedValueOnce(new Response(secret,{status:201,headers:{'Content-Type':'application/json','Cache-Control':'no-store',Location:'/api/keys/'+id}}))
    vi.stubGlobal('fetch',fetchMock)
    for(let i=0;i<2;i++){
      const failure=await createKey(id,csrf).catch(e=>e)
      expect(failure).toBeInstanceOf(KeyBoundaryError)
      expect(failure.kind).toBe('unverified-result')
      expect(String(failure)).not.toContain(secret)
      expect(JSON.stringify(failure)).not.toContain(secret)
    }
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })
})


test.each([
  undefined, null, {}, {headerName:'Authorization',token:'fixture'}, {headerName:'X-Other',token:'fixture'},
  {headerName:'X-CSRF-TOKEN',token:''}, {headerName:'X-CSRF-TOKEN',token:' fixture'},
  {headerName:'X-CSRF-TOKEN',token:'fixture\r\ninjected'}, {headerName:'X-CSRF-TOKEN',token:12},
])('invalid or missing CSRF never submits a Key mutation %#', async invalid => {
  const fetchMock = useFetch()
  await expect(createKey(id, invalid as Token)).rejects.toMatchObject({kind:'invalid-input'})
  await expect(revokeKey(id, invalid as Token)).rejects.toMatchObject({kind:'invalid-input'})
  expect(fetchMock).not.toHaveBeenCalled()
})

test('valid returned CSRF header is case-insensitive and canonical nonzero base64url bytes round-trip', async () => {
  const bytes = String.fromCharCode(...Array.from({length:32},(_,i)=>(i*37+251)%256))
  const value = {key,secret:'apk_'+btoa(bytes).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'')}
  const fetchMock=useFetch(creation(value))
  expect(await createKey(id,{...csrf,headerName:'x-csrf-token'})).toEqual(value)
  expect(new Headers(fetchMock.mock.calls[0][1].headers).get('x-csrf-token')).toBe(csrf.token)
})
