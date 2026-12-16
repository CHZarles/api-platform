import { afterEach, expect, test, vi } from 'vitest'
import { getCatalogApi, listCatalog } from './apiCatalogs'

const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const otherId = '8f86a16c-4598-48bc-9762-28ec7fbd80e8'
const field = { location: 'QUERY', name: 'includeEmpty', type: 'BOOLEAN', required: false }
const detail = { apiId, invocationPath: `/api/invoke/${apiId}`, versionNumber: 1, name: '库存查询', method: 'GET', inputFields: [field], responseExample: ' { "count":9007199254740993 } ' }

afterEach(() => vi.unstubAllGlobals())

test('目录读取只 GET 当前地址，完整文档保留示例原文与 false', async () => {
  const fetchMock = vi.fn().mockResolvedValueOnce(Response.json({ items: [{ apiId, name: '库存查询' }], nextAfter: apiId }))
    .mockResolvedValueOnce(Response.json({ items: [], nextAfter: null }))
    .mockResolvedValueOnce(Response.json(detail))
  vi.stubGlobal('fetch', fetchMock)
  expect(await listCatalog()).toEqual({ items: [{ apiId, name: '库存查询' }], nextAfter: apiId })
  expect(await listCatalog(apiId)).toEqual({ items: [], nextAfter: null })
  expect(await getCatalogApi(apiId)).toEqual(detail)
  expect(fetchMock.mock.calls).toEqual([
    ['/api/catalog', undefined], [`/api/catalog?after=${apiId}`, undefined], [`/api/catalog/${apiId}`, undefined],
  ])
})

test.each([
  ['完整配置', { ...detail, configuration: { upstreamBaseUrl: 'secret' } }],
  ['错误编号', { ...detail, apiId: otherId, invocationPath: `/api/invoke/${otherId}` }],
  ['错误版本', { ...detail, versionNumber: 0 }],
  ['错误方法', { ...detail, method: 'TRACE' }],
  ['缺少字段数组', { apiId, invocationPath: detail.invocationPath, versionNumber: 1, name: '库存查询', method: 'GET' }],
  ['空说明', { ...detail, description: null }],
  ['数字示例', { ...detail, requestExample: 123 }],
  ['不完整字段', { ...detail, inputFields: [{ location: 'QUERY', name: 'sku', type: 'STRING' }] }],
  ['未知字段成员', { ...detail, inputFields: [{ ...field, upstream: 'secret' }] }],
  ['错误位置', { ...detail, inputFields: [{ ...field, location: 'BODY' }] }],
  ['错误类型', { ...detail, inputFields: [{ ...field, type: 'DATE' }] }],
  ['类型数组', { ...detail, inputFields: [{ ...field, type: ['BOOLEAN'] }] }],
  ['字符串布尔值', { ...detail, inputFields: [{ ...field, required: 'false' }] }],
])('详情拒绝无效成功数据：%s', async (_name, body) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(body)))
  await expect(getCatalogApi(apiId)).rejects.toThrow()
})

test('合法详情允许省略可选字段，并保留精确路径', async () => {
  const minimal = { apiId, invocationPath: detail.invocationPath, versionNumber: 1, name: '库存查询', method: 'GET', inputFields: [] }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(minimal)))
  expect(await getCatalogApi(apiId)).toEqual(minimal)
})

test.each([
  undefined, null, 123, {}, '', `/api/invoke/${otherId}`, `https://example.test/api/invoke/${apiId}`,
  `//example.test/api/invoke/${apiId}`, `${detail.invocationPath}?key=x`, `${detail.invocationPath}#fragment`,
  `${detail.invocationPath}/`, ` ${detail.invocationPath}`, `${detail.invocationPath} `,
  `/api/invoke/${apiId.toUpperCase()}`, `/api/invoke/%37${apiId.slice(1)}`,
  `/api/invoke/../invoke/${apiId}`, `/api/admin/apis/${apiId}`,
])('详情拒绝非契约调用路径：%s', async invocationPath => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...detail, invocationPath })))
  await expect(getCatalogApi(apiId)).rejects.toThrow('Invalid catalog detail')
})

test.each([
  ['缺少游标', { items: [] }],
  ['额外成员', { items: [], nextAfter: null, configuration: {} }],
  ['过多条目', { items: Array.from({ length: 51 }, () => ({ apiId, name: '库存查询' })), nextAfter: null }],
  ['无效条目', { items: [{ apiId: 'not-an-id', name: '库存查询' }], nextAfter: null }],
  ['条目额外成员', { items: [{ apiId, name: '库存查询', sourceDraftId: otherId }], nextAfter: null }],
  ['空页带游标', { items: [], nextAfter: apiId }],
  ['无效游标', { items: [{ apiId, name: '库存查询' }], nextAfter: 'bad' }],
  ['非末项游标', { items: [{ apiId, name: '库存查询' }], nextAfter: otherId }],
])('列表拒绝无效成功数据：%s', async (_name, body) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(body)))
  await expect(listCatalog()).rejects.toThrow()
})

test('只有实际 200 能作为目录读取结果，错误正文解析失败也保留为失败', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json(detail, { status: 201 }))
    .mockResolvedValueOnce(new Response('<html>failure</html>', { status: 503 })))
  await expect(getCatalogApi(apiId)).rejects.toThrow()
  await expect(listCatalog()).rejects.toThrow()
})

test.each(['7f86a16c-4598-18bc-9762-28ec7fbd80e8', '7f86a16c-4598-48bc-1762-28ec7fbd80e8', apiId.toUpperCase()])('非小写规范 v4 UUID 不进入请求：%s', async invalidId => {
  const fetchMock = vi.fn().mockResolvedValue(Response.json(detail))
  vi.stubGlobal('fetch', fetchMock)
  await expect(getCatalogApi(invalidId)).rejects.toThrow()
  await expect(listCatalog(invalidId)).rejects.toThrow()
  expect(fetchMock).not.toHaveBeenCalled()
})

test.each([
  ['重复条目', undefined, [apiId, apiId], apiId],
  ['逆序条目', undefined, [otherId, apiId], apiId],
  ['等于输入游标', apiId, [apiId], apiId],
  ['小于输入游标', otherId, [apiId], apiId],
])('列表拒绝不能向后推进的页：%s', async (_name, after, ids, nextAfter) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonPage(ids, nextAfter)))
  await expect(listCatalog(after)).rejects.toThrow()
})

// 构造接口页数据，排序约束仍由公开读取结果验证。
function jsonPage(ids: string[], nextAfter: string | null) {
  return Response.json({ items: ids.map(apiId => ({ apiId, name: '库存查询' })), nextAfter })
}

// V12 当前文档版本值域扩大，其他白名单与路径约束保持不变。
test.each([1, 2, 2147483647])('目录接受正整数当前发布版本 %s 且保留原文', async versionNumber => {
  const version = { ...detail, versionNumber }
  const fetchMock = vi.fn().mockResolvedValue(Response.json(version))
  vi.stubGlobal('fetch', fetchMock)
  expect(await getCatalogApi(apiId)).toEqual(version)
  expect(fetchMock.mock.calls).toEqual([[`/api/catalog/${apiId}`, undefined]])
})

test.each([undefined, null, -1, 0, 1.5, 2147483647.5, 2147483648, 9007199254740992, '2', true, {}, [2]])('目录拒绝非法版本值 %s', async versionNumber => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...detail, versionNumber })))
  await expect(getCatalogApi(apiId)).rejects.toThrow('Invalid catalog detail')
})

test.each([
  { ...detail, versionNumber: 2, invocationPath: `/api/invoke/${otherId}` },
  { ...detail, versionNumber: 2, configuration: { upstreamBaseUrl: 'not-public' } },
])('合法 V2 不能绕过稳定路径或公共白名单', async body => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(body)))
  await expect(getCatalogApi(apiId)).rejects.toThrow('Invalid catalog detail')
})


test.each([
  ['GET', [
    { location: 'PATH', name: 'warehouse', type: 'STRING', required: true },
    { location: 'QUERY', name: 'warehouse', type: 'STRING', required: false },
  ]],
  ['POST', [
    { location: 'PATH', name: 'orderId', type: 'STRING', required: true },
    { location: 'BODY', name: 'quantity', type: 'NUMBER', required: true },
  ]],
  ['PUT', [{ location: 'BODY', name: 'enabled', type: 'BOOLEAN', required: false }]],
  ['PATCH', [{ location: 'BODY', name: 'metadata', type: 'OBJECT', required: true }]],
  ['DELETE', [
    { location: 'PATH', name: 'sku', type: 'STRING', required: true },
    { location: 'QUERY', name: 'force', type: 'BOOLEAN', required: false },
  ]],
] as const)('目录接受 %s 的契约输入位置并保留字段顺序', async (method, inputFields) => {
  const receipt = { ...detail, method, inputFields }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  expect(await getCatalogApi(apiId)).toEqual(receipt)
})

test.each([
  ['GET 不接受 BODY', { ...detail, inputFields: [{ location: 'BODY', name: 'sku', type: 'STRING', required: true }] }],
  ['POST 不接受 QUERY', { ...detail, method: 'POST', inputFields: [{ location: 'QUERY', name: 'sku', type: 'STRING', required: true }] }],
  ['PATH 必须必填', { ...detail, inputFields: [{ location: 'PATH', name: 'sku', type: 'STRING', required: false }] }],
  ['同位置字段不得重复', { ...detail, inputFields: [
    { location: 'QUERY', name: 'sku', type: 'STRING', required: true },
    { location: 'QUERY', name: 'sku', type: 'NUMBER', required: false },
  ] }],
  ['PATH 名称不得含百分号', { ...detail, inputFields: [{ location: 'PATH', name: 'sku%', type: 'STRING', required: true }] }],
  ['PATH 名称不得含分号', { ...detail, inputFields: [{ location: 'PATH', name: 'sku;id', type: 'STRING', required: true }] }],
])('目录拒绝与已发布契约不一致的字段：%s', async (_label, receipt) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(receipt)))
  await expect(getCatalogApi(apiId)).rejects.toThrow('Invalid catalog detail')
})
