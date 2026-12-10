import * as React from 'react'
import { cva, type VariantProps } from 'class-variance-authority'

import { cn } from '../../lib/utils'

// 提示条：颜色只取语义 token，错误用 destructive、通知用中性底。
const calloutVariants = cva(
  'flex w-full flex-col gap-0.5 rounded-lg border px-3 py-2.5 text-left text-sm [&_svg]:size-4 [&_svg]:shrink-0',
  {
    variants: {
      variant: {
        default: 'border-border bg-muted/50 text-foreground',
        neutral: 'border-border bg-muted/60 text-foreground',
        success: 'border-emerald-600/20 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300',
        warning: 'border-amber-600/25 bg-amber-500/10 text-amber-900 dark:text-amber-300',
        error: 'border-destructive/25 bg-destructive/8 text-destructive',
      },
    },
    defaultVariants: { variant: 'default' },
  },
)

export interface CalloutProps
  extends Omit<React.ComponentPropsWithoutRef<'div'>, 'title'>,
    VariantProps<typeof calloutVariants> {
  title: React.ReactNode
  icon?: React.ElementType | React.ReactElement
}

const Callout = React.forwardRef<HTMLDivElement, CalloutProps>(
  ({ title, icon: Icon, className, variant, children, ...props }, ref) => (
    <div ref={ref} data-slot="callout" className={cn(calloutVariants({ variant }), className)} {...props}>
      <div className="flex items-start gap-1.5">
        {Icon && typeof Icon === 'function' ? <Icon aria-hidden="true" className="mt-0.5 size-4 shrink-0" /> : Icon}
        <span className="leading-5 font-semibold">{title}</span>
      </div>
      {children ? <div className="pl-0.5 text-[0.8125rem] leading-5 opacity-90">{children}</div> : null}
    </div>
  ),
)
Callout.displayName = 'Callout'

export { Callout, calloutVariants }
