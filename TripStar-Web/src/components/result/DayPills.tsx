import { motion } from 'framer-motion'
import { cn } from '@/lib/utils'
import { formatDateCN, weatherForDay } from '@/lib/trip'
import type { TripPlan } from '@/types/trip'

interface DayPillsProps {
  plan: TripPlan
  activeIndex: number
  onSelect: (index: number) => void
}

const SPRING_DAY = { type: 'spring', stiffness: 460, damping: 35, mass: 0.78 } as const

/** Apple 日历质感天次分段胶囊条：轻盈、紧凑、带弹簧切换指示。 */
export default function DayPills({ plan, activeIndex, onSelect }: DayPillsProps) {
  return (
    <div
      role="tablist"
      aria-label="选择行程天次"
      className="no-scrollbar flex items-center gap-1.5 overflow-x-auto rounded-[18px] border border-line bg-surface-soft/75 p-1.5"
    >
      {plan.days.map((day, index) => {
        const weather = weatherForDay(plan, index)
        const active = index === activeIndex
        return (
          <button
            key={`${day.day_index}-${day.date}`}
            type="button"
            role="tab"
            aria-selected={active}
            onClick={() => onSelect(index)}
            className={cn(
              'relative flex min-w-[118px] flex-1 flex-col items-start rounded-[13px] px-3.5 py-2 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40 sm:flex-none',
              active ? 'text-white' : 'text-ink-secondary hover:text-ink'
            )}
          >
            {active && (
              <motion.span
                layoutId="result-day-pill"
                transition={SPRING_DAY}
                className="absolute inset-0 rounded-[13px] bg-primary shadow-[0_2px_10px_rgba(0,122,255,0.28)]"
              />
            )}
            <div className="relative z-10 flex w-full items-center justify-between gap-2">
              <span className={cn('text-[13px] font-bold tracking-[-0.01em]', active ? 'text-white' : 'text-ink')}>
                Day {index + 1}
              </span>
              {day.is_transfer_day && (
                <span
                  className={cn(
                    'rounded-pill px-1.5 py-0 text-[10px] font-semibold',
                    active ? 'bg-white/20 text-white' : 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
                  )}
                >
                  跨城
                </span>
              )}
            </div>
            <span
              className={cn(
                'relative z-10 mt-0.5 truncate text-[11px] tabular-nums',
                active ? 'text-white/85' : 'text-ink-muted'
              )}
            >
              {formatDateCN(day.date) || day.date}
              {weather ? ` · ${weather}` : day.city ? ` · ${day.city}` : ''}
            </span>
          </button>
        )
      })}
    </div>
  )
}
