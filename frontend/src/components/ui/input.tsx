import type { ComponentProps } from 'react'

export function Input(props: Omit<ComponentProps<'input'>, 'className'>) {
  return (
    <input
      data-slot="input"
      className="h-10 w-full min-w-0 rounded-md border border-input bg-transparent px-3 py-1 text-base shadow-xs transition-[color,box-shadow] outline-none focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50 aria-invalid:border-destructive aria-invalid:ring-destructive/20"
      {...props}
    />
  )
}
