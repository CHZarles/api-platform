import { expect, test, type Locator, type Page } from '@playwright/test'

async function textContrast(button: Locator) {
  return button.evaluate(async element => {
    const ancestors = []
    for (let node: Element | null = element; node; node = node.parentElement) ancestors.unshift(node)
    while (true) {
      const animations = ancestors.flatMap(node => node.getAnimations())
        .filter(animation => animation.pending || animation.playState === 'running')
      if (animations.length === 0) break
      await Promise.all(animations.map(animation => animation.finished.catch(error => {
        if (error?.name !== 'AbortError') throw error
      })))
    }
    const canvas = document.createElement('canvas')
    canvas.width = canvas.height = 1
    const context = canvas.getContext('2d')!
    context.fillStyle = '#fff'
    context.fillRect(0, 0, 1, 1)
    for (const ancestor of ancestors) {
      const style = getComputedStyle(ancestor)
      if (style.backgroundImage !== 'none' || Number(style.opacity) !== 1) {
        throw new Error('Contrast sample requires a flat background without group opacity')
      }
      context.fillStyle = style.backgroundColor
      context.fillRect(0, 0, 1, 1)
    }
    const background = [...context.getImageData(0, 0, 1, 1).data].slice(0, 3)
    const style = getComputedStyle(element)
    context.fillStyle = style.color
    context.fillRect(0, 0, 1, 1)
    const foreground = [...context.getImageData(0, 0, 1, 1).data].slice(0, 3)
    const luminance = (rgb: number[]) => rgb.map(channel => channel / 255)
      .map(channel => channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4)
      .reduce((sum, channel, index) => sum + channel * [0.2126, 0.7152, 0.0722][index], 0)
    const light = luminance(foreground), dark = luminance(background)
    return {
      foreground, background,
      ratio: (Math.max(light, dark) + 0.05) / (Math.min(light, dark) + 0.05),
    }
  })
}

async function focusWithKeyboard(page: Page, button: Locator) {
  for (let index = 0; index < 60; index++) {
    if (await button.evaluate(element => element === document.activeElement)) return
    await page.keyboard.press('Tab')
  }
  throw new Error('Primary action is not reachable with Tab')
}

for (const width of [1440, 390, 320]) {
  for (const dark of [false, true]) {
    test(`Claude primary text remains readable at ${width}px in ${dark ? 'dark' : 'light'} mode`, async ({ page }, testInfo) => {
      await page.setViewportSize({ width, height: 900 })
      let identity: 'anonymous' | 'admin' | 'restricted' = 'anonymous'
      const writes: string[] = []
      const samples: Array<{ action: string; state: string; foreground: number[]; background: number[]; ratio: number }> = []
      await page.route('**/api/**', async route => {
        const request = route.request(), path = new URL(request.url()).pathname
        if (request.method() !== 'GET') {
          writes.push(`${request.method()} ${path}`)
          return route.abort()
        }
        if (path === '/api/auth/csrf') return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'ui-fixture' } })
        if (path === '/api/auth/me') return identity === 'anonymous'
          ? route.fulfill({ status: 401, json: { code: 'AUTHENTICATION_REQUIRED', message: '请先登录。' } })
          : route.fulfill({ json: {
            user: { id: 'admin', username: 'admin', role: 'ADMIN' },
            expiresAt: '2099-01-01T00:00:00Z', mustChangePassword: identity === 'restricted',
          } })
        if (path === '/api/admin/users') return route.fulfill({ json: { users: [
          { id: 'colleague', username: 'colleague', role: 'USER', enabled: true },
        ] } })
        throw new Error(`Unexpected UI fixture request: ${path}`)
      })
      async function visit(path: string) {
        await page.goto('about:blank')
        await page.goto(path)
        await page.evaluate(darkMode => {
          document.documentElement.dataset.theme = 'claude'
          document.documentElement.classList.toggle('dark', darkMode)
        }, dark)
        await page.evaluate(() => document.fonts.ready)
      }
      async function check(action: string, button: Locator) {
        await expect(button).toBeEnabled()
        async function measure(state: string) {
          const sample = { action, state, ...await textContrast(button) }
          samples.push(sample)
          expect.soft(sample.ratio, `${action} ${state}: ${JSON.stringify(sample)}`).toBeGreaterThanOrEqual(4.5)
        }
        await page.mouse.move(0, 0)
        await button.evaluate(element => element.blur())
        await measure('normal')
        await button.hover()
        await measure('hover')
        await page.mouse.move(0, 0)
        await focusWithKeyboard(page, button)
        await expect(button).toBeFocused()
        expect(await button.evaluate(element => element.matches(':focus-visible'))).toBe(true)
        await measure('keyboard focus')
        await button.hover()
        await page.mouse.down()
        try {
          expect(await button.evaluate(element => element.matches(':active'))).toBe(true)
          await measure('active')
        } finally {
          await page.mouse.move(0, 0)
          await page.mouse.up()
        }
      }
      try {
        await visit('/')
        await check('login', page.getByRole('button', { name: '登录', exact: true }))
        await testInfo.attach('login.png', { body: await page.screenshot(), contentType: 'image/png' })
        identity = 'admin'
        await visit('/#/users')
        const create = page.getByRole('button', { name: '创建用户', exact: true })
        await check('create user', create)
        await create.click()
        await check('create account', page.getByRole('button', { name: '创建账号', exact: true }))
        await page.keyboard.press('Escape')
        await page.getByRole('button', { name: '授予管理员', exact: true }).click()
        await check('confirm role', page.getByRole('button', { name: '确认修改角色', exact: true }))
        await testInfo.attach('role-confirmation.png', { body: await page.screenshot(), contentType: 'image/png' })
        await page.keyboard.press('Escape')
        await visit('/#/drafts/new')
        await check('save draft', page.getByRole('button', { name: '保存草稿', exact: true }))
        identity = 'restricted'
        await visit('/')
        await check('change password', page.getByRole('button', { name: '设置新密码', exact: true }))
        expect(writes).toEqual([])
      } finally {
        await testInfo.attach('computed-contrast.json', {
          body: JSON.stringify({ width, dark, samples, writes }, null, 2), contentType: 'application/json',
        })
      }
    })
  }
}
