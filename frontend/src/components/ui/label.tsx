import * as React from 'react'
import { Label as LabelPrimitive } from 'radix-ui'

import { cn } from '../../lib/utils'

export interface LabelProps extends React.ComponentPropsWithoutRef<typeof LabelPrimitive.Root> {
  disabled?: boolean
}

const Label = React.forwardRef<React.ElementRef<typeof LabelPrimitive.Root>, LabelProps>(
  ({ className, disabled, ...props }, ref) => (
    <LabelPrimitive.Root
      ref={ref}
      data-slot="label"
      aria-disabled={disabled}
      className={cn(
        'flex items-center gap-1.5 text-sm leading-none font-medium text-foreground select-none',
        disabled && 'opacity-50',
        className,
      )}
      {...props}
    />
  ),
)
Label.displayName = 'Label'

export { Label }
