import { StrictMode } from 'react'
import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, test, vi } from 'vitest'
import { ApiCatalog } from './ApiCatalog'

const apiId = '7f86a16c-4598-48bc-9762-28ec7fbd80e8'
const otherId = '8f86a16c-4598-48bc-9762-28ec7fbd80e8'
const detail = { apiId, invocationPath: `/api/invoke/${apiId}`, versionNumber: 1, name: '库存查询', method: 'GET', inputFields: [] }
const json = (body: unknown, status = 200) => Response.json(body, { status })
const problem = (code: string, status: number) => json({ code, message: '服务端提示' }, status)

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', '/')
})

// 通过地址事件观察换页行为，不访问组件内部状态。
async function navigate(hash: string) {
  await act(async () => {
    window.history.replaceState(null, '', hash)
    window.dispatchEvent(new HashChangeEvent('hashchange'))
  })
}

// 受控网络回应可复现换页或卸载之后才到达的结果。
function deferred() {
  let resolve!: (value: Response) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<Response>((done, fail) => { resolve = done; reject = fail })
  return { promise, resolve, reject }
}

// 默认回调只观察身份恢复是否被当前请求触发。
function mount(strict = false) {
  const recoverSession = vi.fn().mockResolvedValue(true)
  const reloadIdentity = vi.fn().mockResolvedValue(undefined)
  const component = <ApiCatalog recoverSession={recoverSession} reloadIdentity={reloadIdentity} />
  return { ...render(strict ? <StrictMode>{component}</StrictMode> : component), recoverSession, reloadIdentity }
}

test('目录区分空页、同名条目和分页，浏览器返回重新读取原地址', async () => {
  const fetchMock = vi.fn((path: string) => Promise.resolve(json(path.includes('?after=')
    ? { items: [], nextAfter: null }
    : { items: [{ apiId, name: '库存查询' }, { apiId: otherId, name: '库存查询' }], nextAfter: otherId })))
  vi.stubGlobal('fetch', fetchMock)
  mount()
  expect(await screen.findByRole('link', { name: `库存查询 · ${apiId}` })).toBeTruthy()
  expect(screen.getByRole('link', { name: `库存查询 · ${otherId}` })).toBeTruthy()
  await userEvent.setup().click(screen.getByRole('link', { name: '下一页' }))
  await screen.findByText('本页没有可用 API')
  expect(screen.getByRole('link', { name: '回到第一页' }).getAttribute('href')).toBe('#/catalog')
  expect(window.location.hash).toBe(`#/catalog?after=${otherId}`)
  expect(screen.queryByRole('link', { name: `库存查询 · ${apiId}` })).toBeNull()
  await navigate('#/catalog')
  await screen.findByRole('link', { name: `库存查询 · ${apiId}` })
  expect(fetchMock.mock.calls.map(([path]) => path)).toEqual(['/api/catalog', `/api/catalog?after=${otherId}`, '/api/catalog'])
})

test('读取故障允许手动重新 GET，失败不显示成空目录', async () => {
  const fetchMock = vi.fn().mockRejectedValueOnce(new TypeError('network')).mockResolvedValueOnce(json({ items: [], nextAfter: null }))
  vi.stubGlobal('fetch', fetchMock)
  mount()
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(screen.queryByText('暂无已发布 API')).toBeNull()
  await userEvent.setup().click(screen.getByRole('button', { name: '重新读取目录' }))
  await screen.findByText('暂无已发布 API')
  expect(fetchMock.mock.calls).toEqual([['/api/catalog', undefined], ['/api/catalog', undefined]])
})

test('详情未找到可重新读取，空字段和文本 null 仍可阅读', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const fetchMock = vi.fn().mockResolvedValueOnce(problem('CATALOG_API_NOT_FOUND', 404))
    .mockResolvedValueOnce(json({ ...detail, responseExample: 'null' }))
  vi.stubGlobal('fetch', fetchMock)
  mount()
  await screen.findByText('本次未查到此 API。')
  await userEvent.setup().click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  await screen.findByText('库存查询')
  expect(screen.getByText('null')).toBeTruthy()
  expect(screen.getByText('无输入字段')).toBeTruthy()
  expect(screen.queryByText('说明')).toBeNull()
  expect(screen.queryByText('请求示例')).toBeNull()
  expect(fetchMock.mock.calls).toEqual([[`/api/catalog/${apiId}`, undefined], [`/api/catalog/${apiId}`, undefined]])
})

test.each([
  '#/catalog/bad', '#/catalog/', '#/catalog?after=bad', `#/catalog?after=${apiId}&extra=1`,
  `#/catalog/${apiId}?extra=1`, '#/unknown', '#/drafts', '#/catalog?after=',
  '#/catalog/7f86a16c-4598-18bc-9762-28ec7fbd80e8',
])('非法地址仅显示地址错误，不探测后端：%s', async hash => {
  window.history.replaceState(null, '', hash)
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)
  mount()
  expect(screen.getByRole('alert').textContent).toBe('目录地址有误，请返回目录。')
  expect(screen.getByRole('link', { name: '返回目录' }).getAttribute('href')).toBe('#/catalog')
  expect(fetchMock).not.toHaveBeenCalled()
})

test('真实 400 INVALID_REQUEST 显示地址错误', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(problem('INVALID_REQUEST', 400)))
  mount()
  await screen.findByText('目录地址有误，请返回目录。')
  expect(screen.getByRole('link', { name: '返回目录' })).toBeTruthy()
})

test.each([
  [503, 'CATALOG_API_NOT_FOUND'], [500, 'SESSION_EXPIRED'], [500, 'AUTHENTICATION_REQUIRED'],
  [503, 'PASSWORD_CHANGE_REQUIRED'], [503, 'CATALOG_READ_FAILED'], [503, 'SESSION_READ_FAILED'],
  [503, 'ACCOUNT_STATUS_READ_FAILED'], [403, 'FORBIDDEN'], [404, 'UNKNOWN'],
])('详情的错配或普通故障 %s %s 不触发身份恢复或未找到', async (status, code) => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(problem(code, status)))
  const { recoverSession, reloadIdentity } = mount()
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(screen.queryByText('本次未查到此 API。')).toBeNull()
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test('列表的真实 404 仍是读取失败', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(problem('CATALOG_API_NOT_FOUND', 404)))
  mount()
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(screen.queryByText('暂无已发布 API')).toBeNull()
  expect(screen.queryByText('本次未查到此 API。')).toBeNull()
})

test.each([
  [401, { code: 'SESSION_EXPIRED' }], [401, { code: 'SESSION_EXPIRED', message: 1 }],
  [403, { code: 'PASSWORD_CHANGE_REQUIRED', message: '提示', errors: 'bad' }],
  [404, { code: 'CATALOG_API_NOT_FOUND', message: '提示', request_id: 12 }],
])('无效错误正文 %s 不触发特殊恢复', async (status, body) => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(body, status)))
  const { recoverSession, reloadIdentity } = mount()
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test('说明、字段及示例按原始文本呈现，HTML 不执行', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const text = '<img src=x onerror="alert(1)">'
  const responseExample = ' \n { "count":9007199254740993 } \n '
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ ...detail, name: text, description: text,
    inputFields: [{ location: 'QUERY', name: text, type: 'BOOLEAN', required: false }, { location: 'QUERY', name: 'sku', type: 'STRING', required: true }],
    requestExample: text, responseExample })))
  const { container } = mount()
  expect((await screen.findByText(responseExample, { normalizer: value => value })).textContent).toBe(responseExample)
  expect(screen.getAllByText(text)).toHaveLength(4)
  expect(container.querySelector('img')).toBeNull()
  const rows = within(screen.getByRole('table')).getAllByRole('row').slice(1)
  expect(rows).toHaveLength(2)
  expect(within(rows[0]).getByText('false')).toBeTruthy()
  expect(within(rows[1]).getByText('sku')).toBeTruthy()
  expect(within(rows[1]).getByText('true')).toBeTruthy()
})

test('换 API 与手动重读先撤下旧文档，再显示当前读取结果', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const next = deferred()
  const retry = deferred()
  const fetchMock = vi.fn().mockResolvedValueOnce(json(detail)).mockReturnValueOnce(next.promise).mockReturnValueOnce(retry.promise)
  vi.stubGlobal('fetch', fetchMock)
  mount()
  await screen.findByText('库存查询')
  await navigate(`#/catalog/${otherId}`)
  expect(screen.queryByText('库存查询')).toBeNull()
  expect(screen.getByText('正在读取 API 目录…')).toBeTruthy()
  await act(async () => next.resolve(json({ ...detail, apiId: otherId, invocationPath: `/api/invoke/${otherId}`, name: '当前文档' })))
  await screen.findByText('当前文档')
  await userEvent.setup().click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  expect(screen.queryByText('当前文档')).toBeNull()
  await act(async () => retry.resolve(problem('CATALOG_READ_FAILED', 503)))
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(screen.queryByText('当前文档')).toBeNull()
})

test.each(['success', 'failure', 'expired', 'restricted'])('旧地址迟到的 %s 不能覆盖新文档或恢复身份', async outcome => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const old = deferred()
  vi.stubGlobal('fetch', vi.fn().mockReturnValueOnce(old.promise)
    .mockResolvedValueOnce(json({ ...detail, apiId: otherId, invocationPath: `/api/invoke/${otherId}`, name: '当前文档' })))
  const { recoverSession, reloadIdentity } = mount()
  await navigate(`#/catalog/${otherId}`)
  await screen.findByText('当前文档')
  await act(async () => old.resolve(outcome === 'success' ? json(detail) : outcome === 'expired'
    ? problem('SESSION_EXPIRED', 401) : outcome === 'restricted' ? problem('PASSWORD_CHANGE_REQUIRED', 403) : problem('CATALOG_READ_FAILED', 503)))
  expect(screen.getByText('当前文档')).toBeTruthy()
  expect(screen.queryByText('库存查询')).toBeNull()
  expect(screen.queryByRole('alert')).toBeNull()
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test.each(['success', 'expired', 'restricted', 'network'])('卸载后迟到的 %s 不触发回调', async outcome => {
  const old = deferred()
  vi.stubGlobal('fetch', vi.fn().mockReturnValue(old.promise))
  const { unmount, recoverSession, reloadIdentity } = mount()
  unmount()
  await act(async () => {
    if (outcome === 'network') old.reject(new TypeError('network'))
    else old.resolve(outcome === 'success' ? json({ items: [], nextAfter: null })
      : outcome === 'expired' ? problem('SESSION_EXPIRED', 401) : problem('PASSWORD_CHANGE_REQUIRED', 403))
  })
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test.each(['success', 'expired', 'restricted'])('StrictMode 第一次挂载的 %s 不影响第二次挂载', async outcome => {
  const old = deferred()
  const fetchMock = vi.fn().mockReturnValueOnce(old.promise)
    .mockResolvedValueOnce(json({ items: [{ apiId: otherId, name: '当前条目' }], nextAfter: null }))
  vi.stubGlobal('fetch', fetchMock)
  const { recoverSession, reloadIdentity } = mount(true)
  await screen.findByRole('link', { name: `当前条目 · ${otherId}` })
  await act(async () => old.resolve(outcome === 'success' ? json({ items: [{ apiId, name: '旧条目' }], nextAfter: null })
    : outcome === 'expired' ? problem('SESSION_EXPIRED', 401) : problem('PASSWORD_CHANGE_REQUIRED', 403)))
  expect(screen.getByRole('link', { name: `当前条目 · ${otherId}` })).toBeTruthy()
  expect(screen.queryByRole('link', { name: `旧条目 · ${apiId}` })).toBeNull()
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
  expect(fetchMock).toHaveBeenCalledTimes(2)
})

test.each([[401, 'SESSION_EXPIRED'], [401, 'AUTHENTICATION_REQUIRED'], [403, 'PASSWORD_CHANGE_REQUIRED']])('当前请求 %s %s 先撤下文档再恢复身份', async (status, code) => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(json(detail)).mockResolvedValueOnce(problem(code, status)))
  const { recoverSession, reloadIdentity } = mount()
  await screen.findByText('库存查询')
  await userEvent.setup().click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  await screen.findByText('正在恢复登录状态…')
  expect(screen.queryByText('库存查询')).toBeNull()
  if (status === 401) {
    await waitFor(() => expect(recoverSession).toHaveBeenCalledTimes(1))
    expect(reloadIdentity).not.toHaveBeenCalled()
  } else {
    await waitFor(() => expect(reloadIdentity).toHaveBeenCalledTimes(1))
    expect(recoverSession).not.toHaveBeenCalled()
  }
})

test('异步身份恢复等待期间换页，旧恢复完成后不覆盖新目录', async () => {
  const recovery = deferred()
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(problem('PASSWORD_CHANGE_REQUIRED', 403))
    .mockResolvedValueOnce(json({ items: [{ apiId, name: '当前条目' }], nextAfter: null })))
  render(<ApiCatalog recoverSession={async () => true} reloadIdentity={async () => { await recovery.promise }} />)
  await screen.findByText('正在恢复登录状态…')
  await navigate('#/catalog')
  await screen.findByRole('link', { name: `当前条目 · ${apiId}` })
  await act(async () => recovery.resolve(json({})))
  expect(screen.getByRole('link', { name: `当前条目 · ${apiId}` })).toBeTruthy()
})

test('地址已经变化但 hashchange 尚未派发时，旧 401 不能恢复身份', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const old = deferred()
  vi.stubGlobal('fetch', vi.fn().mockReturnValueOnce(old.promise)
    .mockResolvedValueOnce(json({ ...detail, apiId: otherId, invocationPath: `/api/invoke/${otherId}`, name: '当前文档' })))
  const { recoverSession, reloadIdentity } = mount()
  await act(async () => {
    window.history.replaceState(null, '', `#/catalog/${otherId}`)
    old.resolve(problem('SESSION_EXPIRED', 401))
  })
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
  await navigate(`#/catalog/${otherId}`)
  await screen.findByText('当前文档')
})

test('原生 hash 赋值到 hashchange 事件之间的旧 401 不触发身份恢复', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const old = deferred()
  vi.stubGlobal('fetch', vi.fn().mockReturnValueOnce(old.promise)
    .mockResolvedValueOnce(json({ ...detail, apiId: otherId, invocationPath: `/api/invoke/${otherId}`, name: '当前文档' })))
  const { recoverSession, reloadIdentity } = mount()
  await act(async () => {
    window.location.hash = `#/catalog/${otherId}`
    old.resolve(problem('SESSION_EXPIRED', 401))
  })
  await screen.findByText('当前文档')
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test('键盘复制真实路径，成功与失败均不请求后端或导航', async () => {
  const user = userEvent.setup()
  const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('denied'))
  const fetchMock = vi.fn().mockResolvedValue(json(detail))
  vi.stubGlobal('fetch', fetchMock)
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  mount()
  const button = await screen.findByRole('button', { name: /^复制路径$/ })
  expect(screen.getByText(detail.invocationPath, { exact: true })).toBeTruthy()
  button.focus()
  await user.keyboard('{Enter}')
  await screen.findByText('路径已复制。')
  expect(write).toHaveBeenCalledWith(detail.invocationPath)
  expect(document.activeElement).toBe(button)
  await user.keyboard(' ')
  await screen.findByText('复制失败，请手动选择路径复制。')
  expect(screen.queryByText('路径已复制。')).toBeNull()
  expect(write).toHaveBeenCalledTimes(2)
  expect(fetchMock.mock.calls).toEqual([[`/api/catalog/${apiId}`, undefined]])
  expect(window.location.hash).toBe(`#/catalog/${apiId}`)
})

test('剪贴板不可用时显示失败而不是成功', async () => {
  const user = userEvent.setup()
  const descriptor = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: undefined })
  try {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(detail)))
    window.history.replaceState(null, '', `#/catalog/${apiId}`)
    mount()
    await user.click(await screen.findByRole('button', { name: '复制路径' }))
    await screen.findByText('复制失败，请手动选择路径复制。')
    expect(screen.queryByText('路径已复制。')).toBeNull()
  } finally {
    if (descriptor) Object.defineProperty(navigator, 'clipboard', descriptor)
    else Reflect.deleteProperty(navigator, 'clipboard')
  }
})

test('旧路径复制迟到不会覆盖新详情反馈', async () => {
  const user = userEvent.setup()
  let finish!: () => void
  const pending = new Promise<void>(resolve => { finish = resolve })
  const write = vi.spyOn(navigator.clipboard, 'writeText').mockReturnValueOnce(pending)
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(json(detail))
    .mockResolvedValueOnce(json({ ...detail, apiId: otherId, invocationPath: `/api/invoke/${otherId}`, name: '当前文档' })))
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  mount()
  const button = await screen.findByRole('button', { name: '复制路径' })
  await user.click(button)
  expect(screen.getByText('正在复制…')).toBeTruthy()
  await user.click(button)
  expect(write).toHaveBeenCalledTimes(1)
  await navigate(`#/catalog/${otherId}`)
  await screen.findByText(`/api/invoke/${otherId}`)
  await act(async () => finish())
  expect(screen.queryByText('路径已复制。')).toBeNull()
  expect(screen.queryByText(detail.invocationPath)).toBeNull()
})

test('无效路径不会展示复制入口或触发身份恢复', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ ...detail, invocationPath: '/api/invoke/other' })))
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const { recoverSession, reloadIdentity } = mount()
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(screen.queryByRole('button', { name: '复制路径' })).toBeNull()
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test('目录文档将调用路径置于技术编号与参数之前，不额外读取或调用 API', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const fetchMock = vi.fn().mockResolvedValue(json(detail))
  vi.stubGlobal('fetch', fetchMock)
  mount()
  const path = await screen.findByText(detail.invocationPath, { exact: true })
  const id = screen.getByText(apiId, { exact: true })
  const fields = screen.getByRole('heading', { name: '输入字段定义' })
  expect(path.compareDocumentPosition(id) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(path.compareDocumentPosition(fields) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(screen.getByRole('button', { name: '复制路径' })).toBeTruthy()
  expect(fetchMock.mock.calls).toEqual([[`/api/catalog/${apiId}`, undefined]])
})

test('同一 API 重新读取当前 V2 文档：路径稳定、旧配置撤下、示例保持原文', async () => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  const next = deferred()
  const v2 = {
    ...detail,
    name: '库存查询新版本',
    versionNumber: 2,
    inputFields: [{ location: 'QUERY', name: 'warehouse', type: 'STRING', required: false }],
    responseExample: ' { "count":9007199254740993 } ',
  }
  const fetchMock = vi.fn().mockResolvedValueOnce(json(detail)).mockReturnValueOnce(next.promise)
  vi.stubGlobal('fetch', fetchMock)
  const user = userEvent.setup()
  const { recoverSession, reloadIdentity } = mount()
  await screen.findByText(detail.name)
  expect(within(screen.getByText('版本号', { exact: true }).parentElement!).getByText('1', { exact: true })).toBeTruthy()
  await user.click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  expect(screen.queryByText(detail.name, { exact: true })).toBeNull()
  expect(screen.queryByRole('button', { name: '复制路径' })).toBeNull()
  await act(async () => next.resolve(json(v2)))
  await screen.findByText(v2.name, { exact: true })
  expect(within(screen.getByText('版本号', { exact: true }).parentElement!).getByText('2', { exact: true })).toBeTruthy()
  expect(screen.getByText(detail.invocationPath, { exact: true })).toBeTruthy()
  expect(screen.getByText('warehouse', { exact: true })).toBeTruthy()
  expect(screen.getByText('false', { exact: true })).toBeTruthy()
  expect(screen.getByText(v2.responseExample, { normalizer: value => value }).textContent).toBe(v2.responseExample)
  expect(screen.queryByText(detail.name, { exact: true })).toBeNull()
  expect(fetchMock.mock.calls).toEqual([[ `/api/catalog/${apiId}`, undefined ], [ `/api/catalog/${apiId}`, undefined ]])
  expect(window.location.hash).toBe(`#/catalog/${apiId}`)
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})

test.each([0, 2147483648, '2'])('无效当前版本 %s 不展示旧文档或复制入口', async versionNumber => {
  window.history.replaceState(null, '', `#/catalog/${apiId}`)
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(json(detail)).mockResolvedValueOnce(json({ ...detail, versionNumber })))
  const { recoverSession, reloadIdentity } = mount()
  await screen.findByText(detail.name)
  await userEvent.setup().click(screen.getByRole('button', { name: '重新读取 API 文档' }))
  await screen.findByText('暂时无法读取 API 目录，请重试。')
  expect(screen.queryByText(detail.name, { exact: true })).toBeNull()
  expect(screen.queryByRole('button', { name: '复制路径' })).toBeNull()
  expect(recoverSession).not.toHaveBeenCalled()
  expect(reloadIdentity).not.toHaveBeenCalled()
})


test('非 GET 目录文档展示 PATH/BODY 参数和正确的调用形态', async () => {
  window.history.replaceState(null, '', '#/catalog/' + apiId)
  const receipt = {
    ...detail, method: 'POST',
    inputFields: [
      { location: 'PATH', name: 'warehouse', type: 'STRING', required: true },
      { location: 'BODY', name: 'sku', type: 'STRING', required: true },
    ],
  }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(receipt)))
  mount()
  await screen.findByText('库存查询')
  expect(screen.getByText('POST')).toBeTruthy()
  expect(screen.getByText('PATH')).toBeTruthy()
  expect(screen.getByText('BODY')).toBeTruthy()
  expect(document.body.textContent).toContain('JSON 请求正文传入')
  expect(document.body.textContent).toContain('warehouse')
})
