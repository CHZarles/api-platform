import { useState, type ElementType, type ReactNode } from 'react'
import {
  RiArrowRightSLine,
  RiBookShelfLine,
  RiFileCodeLine,
  RiKey2Line,
  RiLogoutBoxRLine,
  RiMenuLine,
  RiTeamLine,
} from '@remixicon/react'

import type { Identity } from '../auth'
import { Button, Sheet, SheetContent, SheetDescription, SheetTitle, SheetTrigger } from './ui'

type Props = {
  identity: Identity
  activeSection: 'users' | 'drafts' | 'catalog' | 'keys'
  logoutDisabled: boolean
  onLogout: () => void
  children: ReactNode
}

type NavItem = { section: Props['activeSection']; label: string; href: string; icon: ElementType }

// 管理员可见管理项；正常普通用户可访问目录和个人 Key。
function navItems(identity: Identity): NavItem[] {
  if (identity.user.role !== 'ADMIN') return [
    { section: 'catalog', label: 'API 目录', href: '#/catalog', icon: RiBookShelfLine },
    { section: 'keys', label: 'API Keys', href: '#/keys', icon: RiKey2Line },
  ]
  return [
    { section: 'drafts', label: 'API 草稿管理', href: '#/drafts', icon: RiFileCodeLine },
    { section: 'users', label: '用户管理', href: '#/users', icon: RiTeamLine },
    { section: 'catalog', label: 'API 目录', href: '#/catalog', icon: RiBookShelfLine },
  ]
}

// 品牌标识：元企科技图形标 + 产品名，桌面侧栏与移动抽屉共用。
function Brand({ role }: { role: Identity['user']['role'] }) {
  return (
    <div className="flex items-center gap-2.5">
      <span aria-hidden="true" className="brand-mark size-7 shrink-0" />
      <div className="leading-tight">
        <p className="text-sm font-semibold text-sidebar-foreground">{role === 'ADMIN' ? '运营管理中心' : '开发者中心'}</p>
        <p className="text-xs text-muted-foreground">元企科技</p>
      </div>
    </div>
  )
}

// 账户区：品牌色头像 + 用户名 + 角色 + 退出，桌面固定在侧栏左下角，移动端在抽屉底部。
function AccountBlock({ identity, logoutDisabled, onLogout }: Pick<Props, 'identity' | 'logoutDisabled' | 'onLogout'>) {
  const { username, role } = identity.user
  return (
    <div className="flex items-center gap-2.5 rounded-lg px-2.5 py-1.5">
      <span
        aria-hidden="true"
        className="grid size-8 shrink-0 place-items-center rounded-full bg-brand text-xs font-semibold text-brand-foreground"
      >
        {username.charAt(0).toUpperCase() || '?'}
      </span>
      <dl aria-label="当前身份" className="min-w-0 flex-1 leading-tight">
        <dt className="sr-only">用户名</dt>
        <dd className="truncate text-sm font-medium text-sidebar-foreground">{username}</dd>
        <dt className="sr-only">角色</dt>
        <dd className="text-xs text-muted-foreground">{role === 'ADMIN' ? '管理员' : '普通用户'}</dd>
      </dl>
      <Button
        variant="ghost"
        size="icon-sm"
        aria-label="退出登录"
        title="退出登录"
        disabled={logoutDisabled}
        onClick={onLogout}
      >
        <RiLogoutBoxRLine />
      </Button>
    </div>
  )
}

// 导航链接：当前分节用 sidebar-accent 底色与主色图标标记，点击后关闭移动抽屉。
function NavLinks({
  items,
  groupLabel,
  activeSection,
  onNavigate,
}: {
  items: NavItem[]
  groupLabel: string
  activeSection: Props['activeSection']
  onNavigate?: () => void
}) {
  return (
    <nav aria-label="主导航" className="flex flex-col gap-0.5">
      <p className="px-2.5 pb-1.5 pt-3 text-xs font-medium text-sidebar-foreground/80">{groupLabel}</p>
      {items.map(item => {
        const active = item.section === activeSection
        const Icon = item.icon
        return (
          <a
            key={item.section}
            href={item.href}
            onClick={onNavigate}
            aria-current={active ? 'page' : undefined}
            className={`group/nav flex items-center gap-2.5 rounded-lg px-2.5 py-2 text-sm transition-colors outline-none focus-visible:ring-2 focus-visible:ring-sidebar-ring/40 ${
              active
                ? 'bg-sidebar-accent font-medium text-sidebar-accent-foreground'
                : 'text-sidebar-foreground/80 hover:bg-sidebar-accent/60 hover:text-sidebar-foreground'
            }`}
          >
            <Icon
              aria-hidden="true"
              className={`size-4 shrink-0 ${active ? 'text-sidebar-primary' : 'text-muted-foreground group-hover/nav:text-sidebar-primary'}`}
            />
            <span className="truncate">{item.label}</span>
          </a>
        )
      })}
    </nav>
  )
}

// 应用外壳：桌面为 240px 固定侧栏 + 半透明粘性页头，移动端用左侧抽屉承载导航；
// h1 只在页头出现，账户与退出固定在导航左下角，移动端放进抽屉底部。
export function AppShell({ identity, activeSection, logoutDisabled, onLogout, children }: Props) {
  const [navOpen, setNavOpen] = useState(false)
  const items = navItems(identity)
  const groupLabel = identity.user.role === 'ADMIN' ? '平台管理' : '开发者服务'
  const activeLabel = items.find(item => item.section === activeSection)?.label ?? ''
  return (
    <div className="flex min-h-svh w-full bg-background">
      <aside className="sticky top-0 hidden h-svh w-60 shrink-0 flex-col border-r border-sidebar-border bg-sidebar md:flex">
        <div className="flex h-(--header-height) shrink-0 items-center px-3">
          <Brand role={identity.user.role} />
        </div>
        <div className="flex-1 overflow-y-auto px-2 pb-2">
          <NavLinks items={items} groupLabel={groupLabel} activeSection={activeSection} />
        </div>
        <div className="border-t border-sidebar-border p-2">
          <AccountBlock identity={identity} logoutDisabled={logoutDisabled} onLogout={onLogout} />
        </div>
      </aside>

      <div className="flex min-w-0 flex-1 flex-col">
        <header className="sticky top-0 z-30 flex h-(--header-height) shrink-0 items-center gap-2 border-b bg-background/85 px-3 backdrop-blur md:px-5">
          <Sheet open={navOpen} onOpenChange={setNavOpen}>
            <SheetTrigger asChild>
              <Button variant="ghost" size="icon-sm" className="md:hidden" aria-label="打开导航">
                <RiMenuLine />
              </Button>
            </SheetTrigger>
            <SheetContent>
              <SheetTitle className="sr-only">主导航</SheetTitle>
              <SheetDescription className="sr-only">{identity.user.role === 'ADMIN' ? '在 API 草稿、用户管理与 API 目录之间切换。' : '访问开发者服务与账户。'}</SheetDescription>
              <div className="flex h-10 shrink-0 items-center px-1 pr-8">
                <Brand role={identity.user.role} />
              </div>
              <div className="min-h-0 flex-1 overflow-y-auto">
                <NavLinks items={items} groupLabel={groupLabel} activeSection={activeSection} onNavigate={() => setNavOpen(false)} />
              </div>
              <div className="mt-auto border-t border-sidebar-border pt-2">
                <AccountBlock identity={identity} logoutDisabled={logoutDisabled} onLogout={onLogout} />
              </div>
            </SheetContent>
          </Sheet>

          <div className="flex min-w-0 items-center gap-1.5 text-sm">
            <h1 className="truncate font-semibold tracking-tight text-foreground">控制台</h1>
            {activeLabel ? (
              <>
                <RiArrowRightSLine aria-hidden="true" className="size-4 shrink-0 text-muted-foreground/60" />
                <span className="truncate text-muted-foreground">{activeLabel}</span>
              </>
            ) : null}
          </div>
        </header>

        <main className="mx-auto w-full max-w-6xl flex-1 px-4 py-5 md:px-6 md:py-6">{children}</main>
      </div>
    </div>
  )
}
