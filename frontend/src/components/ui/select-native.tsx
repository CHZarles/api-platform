import * as React from 'react'
import { RiArrowDownSLine } from '@remixicon/react'

import { cn } from '../../lib/utils'

import { hasErrorInput, inputBase } from './input'

export interface SelectNativeProps
  extends Omit<React.SelectHTMLAttributes<HTMLSelectElement>, 'size'> {
  hasError?: boolean
}

const SelectNative = React.forwardRef<HTMLSelectElement, SelectNativeProps>(
  ({ className, hasError, children, ...props }, ref) => (
    <div className={cn('relative w-full', className)}>
      <select
        ref={ref}
        data-slot="select-native"
        aria-invalid={hasError || undefined}
        className={cn(
          inputBase,
          'cursor-pointer appearance-none truncate pr-9 hover:bg-muted/40',
          hasError && hasErrorInput,
        )}
        {...props}
      >
        {children}
      </select>
      <RiArrowDownSLine
        aria-hidden="true"
        className="pointer-events-none absolute top-1/2 right-2.5 size-4 -translate-y-1/2 text-muted-foreground"
      />
    </div>
  ),
)
SelectNative.displayName = 'SelectNative'

export { SelectNative }
