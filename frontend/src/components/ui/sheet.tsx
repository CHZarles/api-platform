import * as React from 'react'
import { Dialog as SheetPrimitive } from 'radix-ui'
import { RiCloseLine } from '@remixicon/react'

import { cn } from '../../lib/utils'

// 左侧抽屉：移动端导航与需要临时聚焦的面板，Esc 与点击遮罩都可关闭。
const Sheet = SheetPrimitive.Root
const SheetTrigger = SheetPrimitive.Trigger
const SheetClose = SheetPrimitive.Close

const SheetContent = React.forwardRef<
  React.ElementRef<typeof SheetPrimitive.Content>,
  React.ComponentPropsWithoutRef<typeof SheetPrimitive.Content> & { side?: 'left' | 'right' }
>(({ className, children, side = 'left', ...props }, ref) => (
  <SheetPrimitive.Portal>
    <SheetPrimitive.Overlay
      className={cn(
        'fixed inset-0 z-50 bg-black/25 supports-backdrop-filter:backdrop-blur-[2px]',
        'data-[state=open]:animate-dialog-overlay-show',
      )}
    />
    <SheetPrimitive.Content
      ref={ref}
      data-slot="sheet-content"
      className={cn(
        'fixed inset-y-0 z-50 flex h-svh w-72 max-w-[85vw] flex-col gap-4 bg-card p-3 shadow-xl ring-1 ring-foreground/10 outline-none',
        side === 'left'
          ? 'left-0 data-[state=closed]:animate-drawer-out-left data-[state=open]:animate-drawer-in-left'
          : 'right-0',
        className,
      )}
      {...props}
    >
      {children}
      <SheetPrimitive.Close
        className="absolute top-3 right-3 grid size-7 place-items-center rounded-md text-muted-foreground transition-colors outline-none hover:bg-muted hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/40"
      >
        <RiCloseLine aria-hidden="true" className="size-4" />
        <span className="sr-only">关闭导航</span>
      </SheetPrimitive.Close>
    </SheetPrimitive.Content>
  </SheetPrimitive.Portal>
))
SheetContent.displayName = 'SheetContent'

const SheetTitle = React.forwardRef<
  React.ElementRef<typeof SheetPrimitive.Title>,
  React.ComponentPropsWithoutRef<typeof SheetPrimitive.Title>
>(({ className, ...props }, ref) => (
  <SheetPrimitive.Title ref={ref} className={cn('text-base font-semibold text-foreground', className)} {...props} />
))
SheetTitle.displayName = 'SheetTitle'

const SheetDescription = React.forwardRef<
  React.ElementRef<typeof SheetPrimitive.Description>,
  React.ComponentPropsWithoutRef<typeof SheetPrimitive.Description>
>(({ className, ...props }, ref) => (
  <SheetPrimitive.Description ref={ref} className={cn('text-sm text-muted-foreground', className)} {...props} />
))
SheetDescription.displayName = 'SheetDescription'

export { Sheet, SheetClose, SheetContent, SheetDescription, SheetTitle, SheetTrigger }
