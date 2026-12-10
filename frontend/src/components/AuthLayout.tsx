import type { ReactNode } from 'react'

type Props = { children: ReactNode }

// 认证页外框：宽屏左侧品牌说明、右侧单列表单卡片；窄屏只保留居中卡片。
export function AuthLayout(props: Props) {
  return (
    <main className="grid min-h-svh grid-cols-1 bg-background lg:grid-cols-[1fr_minmax(0,30rem)]">
      <section aria-hidden="true" className="relative hidden flex-col justify-between overflow-hidden bg-sidebar p-10 lg:flex">
        <img src="/brand/yuanqi-lockup-color.png" alt="" width={512} height={163} className="h-10 w-auto self-start" />
        <div className="max-w-sm">
          <p className="text-2xl leading-snug font-semibold tracking-tight text-foreground">
            一处管理用户、草稿与已发布的 API。
          </p>
          <p className="mt-3 text-sm leading-6 text-muted-foreground">
            账号、权限与 API 目录保持一致，所有变更都经过服务端校验。
          </p>
        </div>
        <p className="text-xs text-muted-foreground">开发者中心 · 仅限内部使用</p>
      </section>

      <section className="flex flex-col items-center justify-center px-4 py-10">
        <div className="w-full max-w-sm">
          <div className="mb-6 flex items-center gap-2.5 lg:hidden">
            <span aria-hidden="true" className="brand-mark size-8 shrink-0" />
            <div className="leading-tight">
              <p className="text-sm font-semibold text-foreground">开发者中心</p>
              <p className="text-xs text-muted-foreground">元企科技</p>
            </div>
          </div>
          <div className="rounded-2xl bg-card p-5 shadow-xs ring-1 ring-foreground/10 sm:p-7">{props.children}</div>
        </div>
      </section>
    </main>
  )
}
