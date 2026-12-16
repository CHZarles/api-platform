import { afterEach, expect, test, vi } from 'vitest'
import { createDraft, getDraft, getEditableDraft, getPublication, publishDraft, updateDraft, type UpdateDraft } from './apiDrafts'
import { AuthError } from './auth'

const id = '8836246c-f58c-4c17-bd79-a3ab963c9383'
const csrf = { headerName: 'X-CSRF-TOKEN', token: 'test-token' }
const draft = { id, name: '库存', status: 'DRAFT' }

afterEach(() => vi.unstubAllGlobals())

test('编辑读取保留原详情形状及修订，PUT 只发送配置和已读修订', async () => {
  const fetchMock = vi.fn().mockResolvedValueOnce(Response.json({ draft, revision: 0 }))
    .mockResolvedValueOnce(Response.json({ draft: { ...draft, name: '修改' }, revision: 1 }))
  vi.stubGlobal('fetch', fetchMock)
  expect(await getEditableDraft(id)).toEqual({ draft, revision: 0 })
  expect(await updateDraft(id, { name: '修改', revision: 0 }, csrf)).toEqual({ draft: { ...draft, name: '修改' }, revision: 1 })
  expect(fetchMock.mock.calls[0]).toEqual([`/api/admin/api-drafts/${id}/edit`, undefined])
  expect(fetchMock.mock.calls[1]).toEqual([`/api/admin/api-drafts/${id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': 'test-token' },
    body: JSON.stringify({ name: '修改', revision: 0 }),
  }])
})

test.each([
  draft, { draft }, { draft, revision: -1 }, { draft, revision: 1.5 }, { draft, revision: '0' },
  { draft, revision: 9007199254740992 }, { draft, revision: 0, extra: true },
  { draft: { ...draft, revision: 0 }, revision: 0 }, { draft: { ...draft, id: 'other' }, revision: 0 },
])('编辑读取拒绝缺少或无效修订、旧后端及额外成员：%j', async receipt => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  await expect(getEditableDraft(id)).rejects.toThrow()
})

test.each([
  [201, { draft, revision: 1 }], [200, { draft, revision: 0 }], [200, { draft, revision: 2 }],
  [200, { draft: { ...draft, name: 'other' }, revision: 1 }],
  [200, { draft: { ...draft, description: 'old' }, revision: 1 }],
  [200, { draft: { ...draft, inputFields: [] }, revision: 1 }],
])('修改仅接受 200、原编号、恰好递增修订及完全一致配置：%j', async (status, receipt) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt, { status })))
  await expect(updateDraft(id, { name: '库存', revision: 0 }, csrf)).rejects.toThrow()
})

test('配置比较忽略对象成员顺序并归一化空说明，保留 false、空行及示例原文', async () => {
  const input: UpdateDraft = { name: '库存', revision: 5, description: '', inputFields: [{ name: 'count', required: false }, {}], responseExample: '{"count":9007199254740993}' }
  const saved = { ...draft, inputFields: [{ required: false, name: 'count' }, {}], responseExample: input.responseExample }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ draft: saved, revision: 6 })))
  expect(await updateDraft(id, input, csrf)).toEqual({ draft: saved, revision: 6 })
})

test('原普通详情仍拒绝新增 revision', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...draft, revision: 0 })))
  await expect(getDraft(id)).rejects.toThrow()
})

const version = {
  apiId: 'c7553ff1-950a-4649-88f9-c6ca58352157', versionNumber: 1, sourceDraftId: id, sourceRevision: 2,
  configuration: { name: '库存', method: 'GET', upstreamBaseUrl: 'http://127.0.0.1:18082', upstreamPath: '/stock',
    inputFields: [{ location: 'QUERY', name: 'q', type: 'STRING', required: false }], upstreamAuth: 'NONE', timeoutSeconds: 30, timeoutDefaulted: true,
    requestExample: 'null', responseExample: '{"count":9007199254740993}' },
}

test('发布只发送修订，接受同来源已有版本的不同修订，读取不带 CSRF', async () => {
  const fetchMock = vi.fn(async () => Response.json(version))
  vi.stubGlobal('fetch', fetchMock)
  expect(await publishDraft(id, 9, csrf)).toEqual(version)
  expect(await getPublication(id)).toEqual(version)
  expect(fetchMock.mock.calls).toEqual([
    [`/api/admin/api-drafts/${id}/publication`, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': 'test-token' }, body: '{"revision":9}' }],
    [`/api/admin/api-drafts/${id}/publication`, undefined],
  ])
})

test.each([
  { ...version, apiId: 'other' }, { ...version, sourceDraftId: version.apiId }, { ...version, sourceRevision: -1 },
  { ...version, sourceRevision: 9007199254740992 }, { ...version, versionNumber: 2 }, { ...version, extra: true },
  ...[
    { method: undefined }, { upstreamBaseUrl: 'http://localhost/with-path' }, { upstreamPath: '/{id}' }, { upstreamAuth: undefined },
    { inputFields: undefined }, { inputFields: [{}] }, { inputFields: [{ location: 'PATH', name: 'id', type: 'STRING', required: false }] },
    { timeoutSeconds: undefined }, { timeoutSeconds: 121 }, { timeoutSeconds: 5 }, { timeoutDefaulted: undefined },
    { requestExample: 'invalid' }, { extra: true }, { id }, { status: 'DRAFT' },
  ].map(configuration => ({ ...version, configuration: { ...version.configuration, ...configuration } })),
])('发布与读取拒绝不完整或错误的版本回执：%j', async receipt => {
  vi.stubGlobal('fetch', vi.fn(async () => Response.json(receipt)))
  await expect(publishDraft(id, 0, csrf)).rejects.toThrow()
  await expect(getPublication(id)).rejects.toThrow()
})

test('显式 30 秒和默认 30 秒保留不同标记，非 200 不确认发布', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json({ ...version, configuration: { ...version.configuration, timeoutDefaulted: false } }))
    .mockResolvedValueOnce(Response.json(version, { status: 201 })))
  expect((await getPublication(id)).configuration.timeoutDefaulted).toBe(false)
  await expect(publishDraft(id, 0, csrf)).rejects.toThrow()
})

test.each([
  { upstreamBaseUrl: 'http:example.com' }, { upstreamBaseUrl: 'https:/example.com' },
  { upstreamBaseUrl: 'http:///example.com' }, { upstreamBaseUrl: 'http://example.com:' },
  { upstreamBaseUrl: 'http://example.com:0' }, { upstreamBaseUrl: 'http://example.com:65536' },
  { upstreamBaseUrl: 'http://exam\tple.com' }, { upstreamBaseUrl: 'http://example.com\\' },
  { upstreamBaseUrl: 'http://example.com\n' }, { upstreamBaseUrl: 'http://example.com\u0001' },
  { upstreamBaseUrl: 'http://é.test' }, { upstreamBaseUrl: 'http://bad_host' },
  { upstreamBaseUrl: 'http://127.1' }, { upstreamBaseUrl: 'http://user@example.com' },
  { upstreamBaseUrl: 'http://1.2.3.4.' },
  { upstreamBaseUrl: 'http://[::ffff:192.168.256.1]' },
  { upstreamPath: '/bad path' }, { upstreamPath: '/bad%ZZ' }, { upstreamPath: '/bad%' },
  { upstreamPath: '/bad\\path' }, { upstreamPath: '/bad\u0001path' }, { upstreamPath: '/bad\u00a0path' },
  { upstreamPath: '/bad[path]' }, { upstreamPath: '/bad|path' }, { upstreamPath: '/bad^path' },
  { upstreamPath: '//other/path' }, { upstreamPath: '/path?' }, { upstreamPath: '/path#' },
])('发布与读取拒绝原始 URI 语法无效的配置：%j', async configuration => {
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ ...version, configuration: { ...version.configuration, ...configuration } })))
  await expect(publishDraft(id, 0, csrf)).rejects.toThrow()
  await expect(getPublication(id)).rejects.toThrow()
})

test.each([
  ['HTTP://[::1]:65535/', '/中文/💡'], ['https://[2001:db8::1]:1', '/a%20b/%E4%B8%AD'],
  ['http://localhost:01', "/a-._~!$&'()*+,;=:@/"], ['http://internal.service', '/'],
  ['http://10.0.0.1', '/stock'], ['http://169.254.169.254', '/latest/meta-data'],
  ['http://[fe80::1%eth0]', '/stock'], ['http://0x7f000001', '/stock'],
  ['http://[::ffff:192.168.001.001]', '/stock'],
  ['http://[::ffff:192.168.0001.0001%eth0]', '/stock'],
])('发布与读取保留后端接受的 URI 和示例原文：%s %s', async (upstreamBaseUrl, upstreamPath) => {
  const receipt = { ...version, configuration: { ...version.configuration, upstreamBaseUrl, upstreamPath,
    requestExample: '1e9999', responseExample: '{"count":90071992547409931234567890}' } }
  vi.stubGlobal('fetch', vi.fn(async () => Response.json(receipt)))
  expect(await publishDraft(id, 9, csrf)).toEqual(receipt)
  expect(await getPublication(id)).toEqual(receipt)
})

test('传输保留错误实际状态，旧 AuthError 构造仍保留 problem', async () => {
  const problem = { code: 'DRAFT_NOT_PUBLISHED', message: 'unknown' }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(problem, { status: 503 })))
  await expect(getPublication(id)).rejects.toMatchObject({ status: 503, problem })
  expect(new AuthError(problem).problem).toBe(problem)
  expect(new AuthError(problem).status).toBeUndefined()
})


test('创建与读取接受非 GET 配置；Bearer Token 只写入请求，不进入详情回执', async () => {
  const secret = 'upstream-secret-value'
  const payload = {
    id, name: '创建订单', method: 'POST' as const, upstreamAuth: 'BEARER' as const,
    upstreamToken: secret, upstreamBaseUrl: 'https://upstream.example.test',
    upstreamPath: '/orders', inputFields: [{ location: 'BODY' as const, name: 'sku', type: 'STRING' as const, required: true }],
  }
  const receipt = {
    id, name: '创建订单', status: 'DRAFT', method: 'POST', upstreamAuth: 'BEARER',
    upstreamTokenConfigured: true, upstreamBaseUrl: payload.upstreamBaseUrl, upstreamPath: payload.upstreamPath,
    inputFields: payload.inputFields,
  }
  const fetchMock = vi.fn().mockResolvedValue(Response.json(receipt, { status: 201 }))
  vi.stubGlobal('fetch', fetchMock)
  expect(await createDraft(payload, csrf)).toEqual(receipt)
  expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body))).toEqual(payload)
  expect(JSON.stringify(receipt)).not.toContain(secret)
})

test('整体替换省略 Token 时保留已配置的 Bearer 凭据元数据', async () => {
  const saved = {
    ...draft, name: '修改订单', method: 'POST', upstreamAuth: 'BEARER',
    upstreamTokenConfigured: true, inputFields: [{ location: 'BODY', name: 'sku', type: 'STRING', required: true }],
  }
  const payload: UpdateDraft = {
    name: '修改订单', revision: 4, method: 'POST', upstreamAuth: 'BEARER',
    inputFields: [{ location: 'BODY', name: 'sku', type: 'STRING', required: true }],
  }
  const fetchMock = vi.fn().mockResolvedValue(Response.json({ draft: saved, revision: 5 }))
  vi.stubGlobal('fetch', fetchMock)
  expect(await updateDraft(id, payload, csrf, true)).toEqual({ draft: saved, revision: 5 })
  const request = JSON.parse(String(fetchMock.mock.calls[0][1]?.body))
  expect(request).toEqual({ name: '修改订单', method: 'POST', upstreamAuth: 'BEARER', inputFields: payload.inputFields, revision: 4 })
  expect(JSON.stringify(request)).not.toContain('upstreamTokenConfigured')
})

test('替换 Bearer Token 时只发送写入字段，回执仍只含已配置标记', async () => {
  const secret = 'replacement-secret'
  const payload: UpdateDraft = { name: '修改订单', revision: 1, method: 'PUT', upstreamAuth: 'BEARER', upstreamToken: secret }
  const saved = { ...draft, name: '修改订单', method: 'PUT', upstreamAuth: 'BEARER', upstreamTokenConfigured: true }
  const fetchMock = vi.fn().mockResolvedValue(Response.json({ draft: saved, revision: 2 }))
  vi.stubGlobal('fetch', fetchMock)
  expect(await updateDraft(id, payload, csrf, false)).toEqual({ draft: saved, revision: 2 })
  const request = JSON.parse(String(fetchMock.mock.calls[0][1]?.body))
  expect(request.upstreamToken).toBe(secret)
  expect(request.upstreamTokenConfigured).toBeUndefined()
})

test('普通草稿回执拒绝服务端回显 Token', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...draft, upstreamAuth: 'BEARER', upstreamTokenConfigured: true, upstreamToken: 'must-not-return' })))
  await expect(getDraft(id)).rejects.toThrow()
})

test.each([
  ['GET', '/stock', [{ location: 'QUERY', name: 'sku', type: 'STRING', required: true }]],
  ['POST', '/orders', [{ location: 'BODY', name: 'sku', type: 'STRING', required: true }]],
  ['PUT', '/orders', [{ location: 'BODY', name: 'quantity', type: 'NUMBER', required: true }]],
  ['PATCH', '/orders', [{ location: 'BODY', name: 'metadata', type: 'OBJECT', required: true }]],
  ['DELETE', '/orders', [{ location: 'QUERY', name: 'force', type: 'BOOLEAN', required: false }]],
] as const)('发布回执接受 %s 的方法与对应字段位置', async (method, upstreamPath, inputFields) => {
  const receipt = { ...version, configuration: { ...version.configuration, method, upstreamPath, inputFields } }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  expect(await getPublication(id)).toEqual(receipt)
})

test('发布回执接受匹配的具名 PATH 模板及跨位置同名字段', async () => {
  const receipt = { ...version, configuration: {
    ...version.configuration, method: 'DELETE', upstreamPath: '/warehouses/{warehouse}/items/{sku}',
    inputFields: [
      { location: 'PATH', name: 'warehouse', type: 'STRING', required: true },
      { location: 'PATH', name: 'sku', type: 'STRING', required: true },
      { location: 'QUERY', name: 'sku', type: 'STRING', required: false },
    ],
  } }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  expect(await getPublication(id)).toEqual(receipt)
})

test('发布回执只返回 Bearer 配置标记，并要求 HTTPS 与真实凭据状态', async () => {
  const receipt = { ...version, configuration: {
    ...version.configuration, upstreamBaseUrl: 'https://upstream.example.test', upstreamAuth: 'BEARER',
    upstreamTokenConfigured: true,
  } }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  const saved = await getPublication(id)
  expect(saved).toEqual(receipt)
  expect(JSON.stringify(saved)).not.toContain('upstreamToken')
})

test.each([
  { upstreamAuth: 'BEARER', upstreamBaseUrl: 'http://upstream.example.test', upstreamTokenConfigured: true },
  { upstreamAuth: 'BEARER', upstreamBaseUrl: 'https://upstream.example.test', upstreamTokenConfigured: false },
  { upstreamAuth: 'BEARER', upstreamBaseUrl: 'https://upstream.example.test', upstreamTokenConfigured: undefined },
  { upstreamAuth: 'NONE', upstreamTokenConfigured: true },
  { upstreamToken: 'must-not-return' },
])('发布回执拒绝不安全或不符合契约的认证元数据：%j', async authentication => {
  const receipt = { ...version, configuration: { ...version.configuration, ...authentication } }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  await expect(getPublication(id)).rejects.toThrow()
})


test('省略 Bearer Token 的整体替换必须携带已读凭据状态', async () => {
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)
  await expect(updateDraft(id, {
    name: '修改订单', revision: 1, method: 'POST', upstreamAuth: 'BEARER',
  }, csrf)).rejects.toThrow('Bearer credential state is required')
  expect(fetchMock).not.toHaveBeenCalled()
})


test('草稿详情保留未完成输入字段，发布回执仍拒绝不完整字段', async () => {
  const incomplete = { ...draft, inputFields: [{}] }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(incomplete)))
  expect(await getDraft(id)).toEqual(incomplete)
})


test('显式选择 NONE 时整体替换清除 Bearer 配置且不发送 Token', async () => {
  const payload: UpdateDraft = { name: '修改订单', revision: 2, upstreamAuth: 'NONE' }
  const saved = { ...draft, name: '修改订单', upstreamAuth: 'NONE' }
  const fetchMock = vi.fn().mockResolvedValue(Response.json({ draft: saved, revision: 3 }))
  vi.stubGlobal('fetch', fetchMock)
  expect(await updateDraft(id, payload, csrf)).toEqual({ draft: saved, revision: 3 })
  const request = JSON.parse(String(fetchMock.mock.calls[0][1]?.body))
  expect(request.upstreamAuth).toBe('NONE')
  expect(request.upstreamToken).toBeUndefined()
  expect(request.upstreamTokenConfigured).toBeUndefined()
})
