import * as React from 'react'

import { cn } from '../../lib/utils'

import { hasErrorInput, inputBase } from './input'

export interface TextareaProps extends React.TextareaHTMLAttributes<HTMLTextAreaElement> {
  hasError?: boolean
}

const Textarea = React.forwardRef<HTMLTextAreaElement, TextareaProps>(
  ({ className, hasError, ...props }, ref) => (
    <textarea
      ref={ref}
      data-slot="textarea"
      aria-invalid={hasError || undefined}
      className={cn(inputBase, 'h-auto min-h-20 resize-y px-3 py-2 leading-6', hasError && hasErrorInput, className)}
      {...props}
    />
  ),
)
Textarea.displayName = 'Textarea'

export { Textarea }
