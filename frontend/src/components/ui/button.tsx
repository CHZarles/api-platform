import type { ComponentProps } from 'react'

export function Button({ type = 'button', ...props }: Omit<ComponentProps<'button'>, 'className'>) {
  return (
    <button
      data-slot="button"
      type={type}
      className="inline-flex h-10 w-full shrink-0 items-center justify-center gap-2 rounded-md bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-colors outline-none hover:bg-primary/90 focus-visible:ring-[3px] focus-visible:ring-ring/50 disabled:pointer-events-none disabled:opacity-50"
      {...props}
    />
  )
}
