import { cn } from '../../lib/utils'

// 骨架屏：占位条与最终内容同高宽，避免加载完成时的跳动。
export function Skeleton({ className, ...props }: React.ComponentPropsWithoutRef<'div'>) {
  return <div data-slot="skeleton" className={cn('animate-pulse rounded-lg bg-muted', className)} {...props} />
}
