import type { MouseEvent } from 'react'
import { BedDouble, BookOpen, MapPin, Navigation, RefreshCw, ShieldCheck, Sparkles } from 'lucide-react'
import { cn } from '@/lib/utils'
import { formatMoney } from '@/lib/trip'
import type { Hotel, Location } from '@/types/trip'

interface HotelCardProps {
  hotel: Hotel
  dayIndex: number
  city: string
  returnTime?: string
  editMode: boolean
  adjusting: boolean
  highlighted: boolean
  mapHovered?: boolean
  matchedRequirements?: string[]
  onFocus: (location?: Location | null, name?: string, cardId?: string) => void
  onHoverCard?: (cardId: string | null) => void
  onXhs: (name: string, city?: string) => void
  onNav: (name: string, location?: Location | null, address?: string) => void
  onReplace: (dayIndex: number) => void
  editableTime?: boolean
  onEditTime?: (anchor: HTMLElement) => void
}

export default function HotelCard({
  hotel,
  dayIndex,
  city,
  returnTime,
  editMode,
  adjusting,
  highlighted,
  mapHovered = false,
  matchedRequirements,
  onFocus,
  onHoverCard,
  onXhs,
  onNav,
  onReplace,
  editableTime = false,
  onEditTime,
}: HotelCardProps) {
  const cardId = `card-day-${dayIndex}-hotel`
  const displayReturnTime = returnTime?.trim() || '21:00'

  const handleCardClick = (e: MouseEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest('button, a')) return
    onFocus(hotel.location, hotel.name, cardId)
  }

  return (
    <div
      id={cardId}
      onMouseEnter={() => onHoverCard?.(cardId)}
      onMouseLeave={() => onHoverCard?.(null)}
      className={cn(
        'grid grid-cols-[54px_1fr] gap-3 rounded-[20px] transition md:grid-cols-[66px_1fr]',
        highlighted && 'ring-2 ring-apple-indigo/55',
        !highlighted && mapHovered && 'ring-1 ring-apple-indigo/45'
      )}
    >
      <div className="pt-3.5 text-right">
        {editableTime && onEditTime ? (
          <button
            type="button"
            onClick={(event) => onEditTime(event.currentTarget)}
            aria-label={`调整回到酒店时间，当前 ${displayReturnTime}`}
            title="点击自由调整回酒店时间"
            className="group/time -mx-1 inline-block rounded-[8px] px-1 py-0.5 text-right transition-colors hover:bg-primary-soft/70 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40"
          >
            <span className="block text-[13px] font-bold tracking-[-0.01em] text-ink underline decoration-primary/40 decoration-dotted underline-offset-[3px] tabular-nums">
              {displayReturnTime}
            </span>
            <span className="mt-0.5 block text-[11px] text-ink-muted">
              {returnTime?.trim() ? '回酒店休息' : '晚间入住'}
            </span>
          </button>
        ) : (
          <>
            <p className="text-[13px] font-bold tracking-[-0.01em] text-ink tabular-nums">
              {displayReturnTime}
            </p>
            <p className="mt-0.5 text-[11px] text-ink-muted">
              {returnTime?.trim() ? '回酒店休息' : '晚间入住'}
            </p>
          </>
        )}
      </div>

      <div
        onClick={handleCardClick}
        className={cn(
          'apple-group cursor-pointer px-4 py-3.5 transition-all duration-200 hover:border-apple-indigo/45 hover:shadow-md',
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
          <span className="inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-full bg-[var(--apple-indigo-soft)] text-[var(--apple-indigo-text)]">
            <BedDouble className="h-3 w-3" strokeWidth={2.2} />
          </span>
          <h3 className="text-[15px] font-bold tracking-[-0.01em] text-ink">{hotel.name}</h3>
          {hotel.chain_brand && (
            <span className="inline-flex items-center gap-1 rounded-pill bg-[var(--apple-green-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--apple-success-text)]">
              <ShieldCheck className="h-3 w-3" />
              {hotel.chain_brand}
            </span>
          )}
          {hotel.estimated_cost ? (
            <span className="ml-auto text-[12px] font-semibold text-ink tabular-nums">
              ¥{formatMoney(hotel.estimated_cost)} / 晚
            </span>
          ) : null}
        </div>

        <div className="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1 pl-8 text-[12px] text-ink-muted">
          {hotel.hotel_tier || hotel.type ? <span>{hotel.hotel_tier || hotel.type}</span> : null}
          {hotel.rating ? <span className="font-medium text-primary">评分 {hotel.rating}</span> : null}
          {hotel.distance ? <span>{hotel.distance}</span> : null}
          {hotel.address ? <span className="truncate">{hotel.address}</span> : null}
        </div>

        <div className="mt-2.5 flex flex-wrap items-center gap-1 pl-6">
          <button
            type="button"
            onClick={() => onFocus(hotel.location, hotel.name, cardId)}
            className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
          >
            <MapPin className="h-3.5 w-3.5" strokeWidth={1.9} />
            定位
          </button>
          <button
            type="button"
            onClick={() => onNav(hotel.name, hotel.location, hotel.address)}
            className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
          >
            <Navigation className="h-3.5 w-3.5" strokeWidth={1.9} />
            导航
          </button>
          <button
            type="button"
            onClick={() => onXhs(hotel.name, city)}
            className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
          >
            <BookOpen className="h-3.5 w-3.5" strokeWidth={1.9} />
            攻略
          </button>
          <button
            type="button"
            disabled={adjusting}
            onClick={() => onReplace(dayIndex)}
            title="按离景点更近、更省钱、升档舒适、换品牌或民宿方向替换酒店"
            className={cn(
              'apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium transition-colors disabled:opacity-45',
              editMode
                ? 'bg-primary-soft text-primary'
                : 'text-ink-secondary hover:bg-surface-soft hover:text-ink'
            )}
          >
            <RefreshCw className={cn('h-3.5 w-3.5', adjusting && 'animate-spin')} strokeWidth={1.9} />
            换一家
          </button>
        </div>
      </div>
    </div>
  )
}
