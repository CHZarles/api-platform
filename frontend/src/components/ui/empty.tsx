import * as React from 'react'

import { cn } from '../../lib/utils'

// 空状态：一行说明 + 可选操作，居中排布。
function Empty({ className, ...props }: React.ComponentPropsWithoutRef<'div'>) {
  return (
    <div
      data-slot="empty"
      className={cn('flex w-full flex-col items-center justify-center gap-2 rounded-xl border border-dashed px-6 py-10 text-center', className)}
      {...props}
    />
  )
}

function EmptyTitle({ className, ...props }: React.ComponentPropsWithoutRef<'p'>) {
  return <p data-slot="empty-title" className={cn('text-sm font-medium text-foreground', className)} {...props} />
}

function EmptyDescription({ className, ...props }: React.ComponentPropsWithoutRef<'p'>) {
  return <p data-slot="empty-description" className={cn('text-sm text-muted-foreground', className)} {...props} />
}

function EmptyContent({ className, ...props }: React.ComponentPropsWithoutRef<'div'>) {
  return <div data-slot="empty-content" className={cn('mt-1 flex items-center gap-2', className)} {...props} />
}

export { Empty, EmptyContent, EmptyDescription, EmptyTitle }
