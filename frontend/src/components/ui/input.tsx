import * as React from 'react'
import { RiEyeFill, RiEyeOffFill, RiSearchLine } from '@remixicon/react'

import { cn } from '../../lib/utils'

const inputBase = [
  'h-9 w-full min-w-0 rounded-lg border border-input bg-background px-3 py-1 text-sm transition-colors outline-none',
  'placeholder:text-muted-foreground/70',
  'hover:border-muted-foreground/40',
  'focus-visible:border-ring focus-visible:ring-3 focus-visible:ring-ring/30',
  'disabled:cursor-not-allowed disabled:bg-muted/60 disabled:text-muted-foreground disabled:opacity-70',
  'aria-invalid:border-destructive aria-invalid:ring-3 aria-invalid:ring-destructive/20',
  '[&::-webkit-search-cancel-button]:hidden [&::-webkit-search-decoration]:hidden',
].join(' ')

const hasErrorInput = 'border-destructive ring-3 ring-destructive/20 placeholder:text-destructive/60'

export interface InputProps extends Omit<React.InputHTMLAttributes<HTMLInputElement>, 'size'> {
  hasError?: boolean
  inputClassName?: string
}

const Input = React.forwardRef<HTMLInputElement, InputProps>(
  ({ className, inputClassName, hasError, type, ...props }, ref) => {
    const [revealed, setRevealed] = React.useState(false)
    const isPassword = type === 'password'
    const isSearch = type === 'search'

    return (
      <div className={cn('relative w-full', className)} data-slot="input-wrapper">
        <input
          ref={ref}
          type={isPassword && revealed ? 'text' : type}
          aria-invalid={hasError || undefined}
          className={cn(inputBase, hasError && hasErrorInput, isSearch && 'pl-9', isPassword && 'pr-10', inputClassName)}
          {...props}
        />
        {isSearch ? (
          <RiSearchLine aria-hidden="true" className="pointer-events-none absolute top-1/2 left-3 size-4 -translate-y-1/2 text-muted-foreground" />
        ) : null}
        {isPassword ? (
          <button
            type="button"
            aria-label="显示或隐藏密码"
            onClick={() => setRevealed(value => !value)}
            className="absolute top-1/2 right-1 grid size-7 -translate-y-1/2 place-items-center rounded-md text-muted-foreground transition-colors outline-none hover:bg-muted hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/40"
          >
            <span className="sr-only">{revealed ? '隐藏密码' : '显示密码'}</span>
            {revealed ? <RiEyeOffFill aria-hidden="true" className="size-4" /> : <RiEyeFill aria-hidden="true" className="size-4" />}
          </button>
        ) : null}
      </div>
    )
  },
)
Input.displayName = 'Input'

export { Input, inputBase, hasErrorInput }
