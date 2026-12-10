import { clsx, type ClassValue } from "clsx"
import { twMerge } from "tailwind-merge"

// 合并组件的基础样式与调用方样式，解决 Tailwind 类冲突。
export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs))
}
