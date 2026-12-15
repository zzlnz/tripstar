import { useEffect, useId, useRef, useState } from 'react'
import { cn } from '@/lib/utils'

export interface DropdownMenuItem {
  label: string
  icon?: React.ReactNode
  description?: string
  disabled?: boolean
  onClick: () => void
}

interface DropdownMenuProps {
  trigger: (open: boolean) => React.ReactNode
  items: DropdownMenuItem[]
  align?: 'left' | 'right'
  className?: string
  menuLabel?: string
}

/** macOS/iOS 毛玻璃上下文菜单：支持点击外部及 Esc 自动关闭。 */
export function DropdownMenu({
  trigger,
  items,
  align = 'right',
  className,
  menuLabel = '操作菜单',
}: DropdownMenuProps) {
  const [open, setOpen] = useState(false)
  const containerRef = useRef<HTMLDivElement | null>(null)
  const menuId = useId()

  useEffect(() => {
    if (!open) return
    const handlePointerDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', handlePointerDown)
    document.addEventListener('keydown', handleKeyDown)
    return () => {
      document.removeEventListener('mousedown', handlePointerDown)
      document.removeEventListener('keydown', handleKeyDown)
    }
  }, [open])

  return (
    <div ref={containerRef} className={cn('relative inline-block', className)}>
      <div
        onClick={() => setOpen((prev) => !prev)}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={open ? menuId : undefined}
        className="inline-flex"
      >
        {trigger(open)}
      </div>

      {open && (
        <div
          id={menuId}
          role="menu"
          aria-label={menuLabel}
          className={cn(
            'apple-glass-strong absolute top-full z-40 mt-2 min-w-[220px] rounded-[16px] border border-[var(--apple-glass-border)] p-1.5 shadow-xl animate-fade-up',
            align === 'right' ? 'right-0' : 'left-0'
          )}
        >
          {items.map((item) => (
            <button
              key={item.label}
              type="button"
              role="menuitem"
              disabled={item.disabled}
              onClick={() => {
                if (item.disabled) return
                setOpen(false)
                item.onClick()
              }}
              className="apple-press flex w-full items-start gap-2.5 rounded-[10px] px-3 py-2 text-left text-base text-ink hover:bg-primary-soft hover:text-primary disabled:pointer-events-none disabled:opacity-45"
            >
              {item.icon && <span className="mt-0.5 shrink-0 text-ink-secondary">{item.icon}</span>}
              <span className="min-w-0 flex-1">
                <span className="block font-semibold leading-tight">{item.label}</span>
                {item.description && (
                  <span className="mt-0.5 block text-xs leading-snug text-ink-muted">{item.description}</span>
                )}
              </span>
            </button>
          ))}
        </div>
      )}
    </div>
  )
}
