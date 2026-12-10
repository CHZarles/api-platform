import * as React from 'react'
import { Slot } from 'radix-ui'
import { cva, type VariantProps } from 'class-variance-authority'
import { RiLoader2Fill } from '@remixicon/react'

import { cn } from '../../lib/utils'

// 按钮：starter 的 base-nova 规格——按下位移、3px 焦点环、图标随字号缩放。
const buttonVariants = cva(
  [
    'group/button inline-flex shrink-0 items-center justify-center gap-1.5 rounded-lg border border-transparent bg-clip-padding text-sm font-medium whitespace-nowrap transition-all outline-none select-none',
    'focus-visible:border-ring focus-visible:ring-3 focus-visible:ring-ring/50',
    'active:not-aria-[haspopup]:translate-y-px',
    'disabled:pointer-events-none disabled:opacity-50',
    '[&_svg]:pointer-events-none [&_svg]:shrink-0 [&_svg:not([class*="size-"])]:size-4',
  ],
  {
    variants: {
      variant: {
        primary: 'bg-primary text-primary-foreground shadow-xs hover:bg-primary/90',
        default: 'bg-primary text-primary-foreground shadow-xs hover:bg-primary/90',
        secondary: 'bg-secondary text-secondary-foreground hover:bg-secondary/80',
        outline: 'border-border bg-background hover:bg-muted hover:text-foreground',
        ghost: 'hover:bg-muted hover:text-foreground',
        destructive: 'bg-destructive/10 text-destructive hover:bg-destructive/20',
        light: 'bg-muted text-foreground hover:bg-muted/70',
        link: 'text-primary underline-offset-4 hover:underline',
      },
      size: {
        default: 'h-9 px-3',
        xs: 'h-6 rounded-md px-2 text-xs',
        sm: 'h-8 px-2.5 text-[0.8125rem]',
        lg: 'h-10 px-4',
        icon: 'size-9',
        'icon-sm': 'size-8',
      },
      block: {
        true: 'w-full',
      },
    },
    defaultVariants: { variant: 'primary', size: 'default' },
  },
)

export interface ButtonProps
  extends React.ComponentPropsWithoutRef<'button'>,
    VariantProps<typeof buttonVariants> {
  asChild?: boolean
  isLoading?: boolean
  loadingText?: string
}

const Button = React.forwardRef<HTMLButtonElement, ButtonProps>(
  (
    { asChild, isLoading = false, loadingText, className, disabled, type = 'button', variant, size, block, children, ...props },
    forwardedRef,
  ) => {
    const Component = asChild ? Slot.Root : 'button'
    return (
      <Component
        ref={forwardedRef}
        className={cn(buttonVariants({ variant, size, block }), className)}
        disabled={asChild ? undefined : disabled || isLoading}
        type={asChild ? undefined : type}
        aria-busy={isLoading || undefined}
        {...props}
      >
        {isLoading ? (
          <>
            <RiLoader2Fill aria-hidden="true" className="size-4 shrink-0 animate-spin" />
            <span className="sr-only">{loadingText ?? '加载中'}</span>
            {loadingText ?? children}
          </>
        ) : (
          children
        )}
      </Component>
    )
  },
)
Button.displayName = 'Button'

export { Button, buttonVariants }
