import type { ReactNode } from 'react'

// 页面标题：小号分节名 + 可选主标题 + 操作区，作为所有工作页的统一起点。
// label 始终渲染为 h2，页面与测试都按它定位当前步骤；title 只在列表值不重复出现时使用。
type Props = {
  label: string
  title?: string
  titleId?: string
  meta?: ReactNode
  description?: ReactNode
  actions?: ReactNode
}

export function PageHeader({ label, title, titleId, meta, description, actions }: Props) {
  return (
    <header className="flex flex-col gap-4 border-b border-border/70 pb-4 sm:flex-row sm:items-end sm:justify-between">
      <div className="min-w-0 space-y-1">
        <h2
          id={titleId}
          className={
            title
              ? 'text-xs font-medium text-muted-foreground'
              : 'text-xl font-semibold tracking-tight text-balance'
          }
        >
          {label}
        </h2>
        {title ? <p className="text-xl font-semibold tracking-tight break-all text-balance text-foreground">{title}</p> : null}
        {meta ? <div className="flex flex-wrap items-center gap-2 pt-1">{meta}</div> : null}
        {description ? <p className="max-w-2xl text-sm text-pretty text-muted-foreground">{description}</p> : null}
      </div>
      {actions ? <div className="flex shrink-0 flex-wrap items-center gap-2">{actions}</div> : null}
    </header>
  )
}
