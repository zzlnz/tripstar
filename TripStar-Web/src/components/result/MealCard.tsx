import type { MouseEvent } from 'react'
import { BookOpen, MapPin, Navigation, RefreshCw, Sparkles, Utensils } from 'lucide-react'
import { cn } from '@/lib/utils'
import { formatMoney } from '@/lib/trip'
import type { Location, Meal } from '@/types/trip'

interface MealCardProps {
  meal: Meal
  mealIndex?: number
  time: string
  timeLabel: string
  city: string
  dayIndex: number
  adjusting?: boolean
  highlighted: boolean
  mapHovered?: boolean
  matchedRequirements?: string[]
  onFocus: (location?: Location | null, name?: string, cardId?: string) => void
  onHoverCard?: (cardId: string | null) => void
  onXhs: (name: string, city?: string) => void
  onNav: (name: string, location?: Location | null, address?: string) => void
  onSwapMeal?: (dayIndex: number, mealIndex: number, meal: Meal) => void
  editableTime?: boolean
  onEditTime?: (anchor: HTMLElement) => void
}

const MEAL_TYPE_LABELS: Record<string, string> = {
  breakfast: '早餐',
  lunch: '午餐',
  dinner: '晚餐',
  snack: '小吃',
}

export default function MealCard({
  meal,
  mealIndex = 0,
  time,
  timeLabel,
  city,
  dayIndex,
  adjusting = false,
  highlighted,
  mapHovered = false,
  matchedRequirements,
  onFocus,
  onHoverCard,
  onXhs,
  onNav,
  onSwapMeal,
  editableTime = false,
  onEditTime,
}: MealCardProps) {
  const cardId = `card-day-${dayIndex}-meal-${meal.type}-${meal.name}`

  const handleCardClick = (e: MouseEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest('button, a')) return
    onFocus(meal.location, meal.name, cardId)
  }

  return (
    <div
      id={cardId}
      onMouseEnter={() => onHoverCard?.(cardId)}
      onMouseLeave={() => onHoverCard?.(null)}
      className={cn(
        'grid grid-cols-[54px_1fr] gap-3 rounded-[20px] transition md:grid-cols-[66px_1fr]',
        highlighted && 'ring-2 ring-apple-orange/55',
        !highlighted && mapHovered && 'ring-1 ring-apple-orange/45'
      )}
    >
      <div className="pt-3.5 text-right">
        {editableTime && onEditTime ? (
          <button
            type="button"
            onClick={(event) => onEditTime(event.currentTarget)}
            aria-label={`调整「${meal.name}」时间，当前 ${time}`}
            title="点击自由调整用餐时间"
            className="group/time -mx-1 inline-block rounded-[8px] px-1 py-0.5 text-right transition-colors hover:bg-primary-soft/70 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40"
          >
            <span className="block text-[13px] font-bold tracking-[-0.01em] text-ink underline decoration-primary/40 decoration-dotted underline-offset-[3px] tabular-nums">
              {time}
            </span>
            <span className="mt-0.5 block text-[11px] text-ink-muted">{timeLabel}</span>
          </button>
        ) : (
          <>
            <p className="text-[13px] font-bold tracking-[-0.01em] text-ink tabular-nums">{time}</p>
            <p className="mt-0.5 text-[11px] text-ink-muted">{timeLabel}</p>
          </>
        )}
      </div>

      <div
        onClick={handleCardClick}
        className={cn(
          'apple-group cursor-pointer px-4 py-3.5 transition-all duration-200 hover:border-apple-orange/45 hover:shadow-md',
          matchedRequirements && matchedRequirements.length > 0 && 'border-apple-orange/50'
        )}
      >
        {matchedRequirements && matchedRequirements.length > 0 && (
          <div className="mb-2 flex flex-wrap gap-1.5">
            {matchedRequirements.map((req) => (
              <span
                key={req}
                className="inline-flex items-center gap-1 rounded-pill bg-[var(--apple-orange-soft)] px-2.5 py-0.5 text-[11px] font-semibold text-[var(--apple-warning-text)]"
              >
                <Sparkles className="h-3 w-3" />
                满足你的要求：{req}
              </span>
            ))}
          </div>
        )}

        <div className="flex flex-wrap items-center gap-2">
          <span className="inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-full bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]">
            <Utensils className="h-3 w-3" strokeWidth={2.2} />
          </span>
          <h3 className="text-[15px] font-bold tracking-[-0.01em] text-ink">{meal.name}</h3>
          <span className="rounded-pill bg-[var(--apple-orange-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--apple-warning-text)]">
            {MEAL_TYPE_LABELS[meal.type] || '餐饮'}
          </span>
          {meal.type === 'breakfast' && meal.description?.includes('距酒店') && (
            <span className="rounded-pill bg-[var(--apple-green-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--apple-success-text)]">
              酒店旁
            </span>
          )}
          {meal.estimated_cost != null && meal.estimated_cost > 0 ? (
            <span className="ml-auto text-[12px] font-semibold text-ink-muted tabular-nums">
              约 ¥{formatMoney(meal.estimated_cost)}
            </span>
          ) : null}
        </div>

        {meal.description && (
          <p className="mt-1.5 pl-8 text-[13px] leading-relaxed text-ink-secondary">{meal.description}</p>
        )}

        <div className="mt-2.5 flex flex-wrap items-center gap-1 pl-6">
          <button
            type="button"
            onClick={() => onFocus(meal.location, meal.name, cardId)}
            className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
          >
            <MapPin className="h-3.5 w-3.5" strokeWidth={1.9} />
            定位
          </button>
          <button
            type="button"
            onClick={() => onNav(meal.name, meal.location, meal.address)}
            className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
          >
            <Navigation className="h-3.5 w-3.5" strokeWidth={1.9} />
            导航
          </button>
          <button
            type="button"
            onClick={() => onXhs(meal.name, city)}
            className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
          >
            <BookOpen className="h-3.5 w-3.5" strokeWidth={1.9} />
            攻略
          </button>
          {onSwapMeal && (
            <button
              type="button"
              disabled={adjusting}
              onClick={() => onSwapMeal(dayIndex, mealIndex, meal)}
              title="按地道特色、换口味、更实惠、品质升级或步行超近切换餐厅"
              className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink disabled:opacity-45"
            >
              <RefreshCw className="h-3.5 w-3.5" strokeWidth={1.9} />
              换一家
            </button>
          )}
        </div>
      </div>
    </div>
  )
}
