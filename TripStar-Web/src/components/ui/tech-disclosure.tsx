import { AppIcon } from '@/components/ui/icon'
import { cn } from '@/lib/utils'

interface TechDisclosureProps {
  label?: string
  items: string[]
  className?: string
}

/** 低调的可折叠技术实现条目：统一收纳在「设置 → 系统架构与技术栈」中，不干扰日常旅行体验。 */
export function TechDisclosure({ label = '技术实现', items, className }: TechDisclosureProps) {
  if (items.length === 0) return null

  return (
    <details className={cn('group block text-left', className)}>
      <summary className="flex cursor-pointer list-none items-center justify-between gap-2 rounded-md px-3 py-2 text-base font-semibold text-ink transition hover:bg-surface-soft/70 [&::-webkit-details-marker]:hidden">
        <span className="inline-flex items-center gap-2">
          <AppIcon name="ri-code-s-slash-line" size="sm" className="text-primary" />
          <span>{label}</span>
        </span>
        <AppIcon
          name="ri-arrow-down-s-line"
          size="md"
          className="text-ink-muted transition-transform duration-200 group-open:rotate-180"
        />
      </summary>
      <div className="mt-1.5 flex flex-wrap gap-1.5 px-3 pb-2.5 text-sm text-ink-secondary">
        {items.map((item) => (
          <span
            key={item}
            className="rounded-pill bg-surface-soft px-2.5 py-0.5 text-xs font-medium text-ink-secondary"
          >
            {item}
          </span>
        ))}
      </div>
    </details>
  )
}
