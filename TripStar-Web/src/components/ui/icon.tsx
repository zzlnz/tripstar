import { cn } from '@/lib/utils'

export type IconSize = 'xs' | 'sm' | 'md' | 'lg' | 'xl' | '2xl'

const SIZE_MAP: Record<IconSize, string> = {
  xs: 'text-[12px] leading-none',
  sm: 'text-[14px] leading-none',
  md: 'text-[16px] leading-none',
  lg: 'text-[19px] leading-none',
  xl: 'text-[24px] leading-none',
  '2xl': 'text-[32px] leading-none',
}

export interface AppIconProps {
  /** Remix Icon 完整类名，例如 `ri-compass-3-line` 或 `ri-heart-fill`。 */
  name: string
  size?: IconSize
  spin?: boolean
  className?: string
}

/** 统一 Remix Icon 封装：遵循 Apple 语义规范，默认隐藏于读屏器。 */
export function AppIcon({ name, size = 'sm', spin = false, className }: AppIconProps) {
  return (
    <i
      aria-hidden="true"
      className={cn(
        name,
        'inline-flex shrink-0 items-center justify-center align-middle not-italic',
        SIZE_MAP[size],
        spin && 'animate-spin',
        className
      )}
    />
  )
}
