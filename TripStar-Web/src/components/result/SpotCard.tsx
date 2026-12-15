import { useState, type KeyboardEvent, type MouseEvent, type PointerEvent } from 'react'
import {
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  BookOpen,
  CalendarCheck,
  Car,
  ChevronDown,
  ChevronUp,
  Clock,
  Footprints,
  GripVertical,
  MapPin,
  Navigation,
  Plus,
  RefreshCw,
  Sparkles,
  Star,
  Ticket,
  TrainFront,
  Trash2,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'
import { formatMoney, isUnverifiedTicket } from '@/lib/trip'
import type { Attraction, Location } from '@/types/trip'

interface SpotCardProps {
  attraction: Attraction
  index: number
  total: number
  dayIndex: number
  time: string
  timeLabel: string
  city: string
  editMode: boolean
  adjusting?: boolean
  highlighted: boolean
  mapHovered?: boolean
  matchedRequirements?: string[]
  onFocus: (location?: Location | null, name?: string, cardId?: string) => void
  onHoverCard?: (cardId: string | null) => void
  onXhs: (name: string, city?: string) => void
  onNav: (name: string, location?: Location | null, address?: string) => void
  onMove: (dayIndex: number, index: number, delta: number) => void
  onRemove: (dayIndex: number, index: number) => void
  onSwapSimilar?: (dayIndex: number, index: number) => void
  /** 手动插入景点：insertIndex 为插入后的扁平下标（index=本站之前，index+1=本站之后）。 */
  onInsert?: (dayIndex: number, insertIndex: number) => void
  canDrag?: boolean
  isDragging?: boolean
  dragOffsetY?: number
  dropIndicator?: 'before' | 'after' | null
  keyboardGrabbed?: boolean
  cardRef?: (el: HTMLDivElement | null) => void
  onHandlePointerDown?: (e: PointerEvent<HTMLButtonElement>, index: number) => void
  onHandleKeyDown?: (e: KeyboardEvent<HTMLButtonElement>, index: number) => void
  onHandleBlur?: (index: number) => void
  editableTime?: boolean
  onEditTime?: (anchor: HTMLElement) => void
}

const formatKm = (meters: number): string =>
  meters < 1000 ? `${meters}m` : `${(meters / 1000).toFixed(1)}km`

interface TicketDisplay {
  mainLabel: string
  mainTone: string
  badgeText?: string
  badgeTone?: string
  note?: string
  tooltip?: string
}

const resolveTicketDisplay = (attraction: Attraction): TicketDisplay => {
  const unverified = isUnverifiedTicket(attraction)
  const priceType = attraction.price_type || ''
  const price = attraction.ticket_price
  const source = attraction.price_source || ''
  const channel = attraction.official_channel?.trim() || ''
  const verifiedAt = attraction.verified_at?.trim() || ''
  const note = attraction.price_note?.trim() || ''

  const tooltipParts: string[] = []
  if (channel) tooltipParts.push(`官方渠道：${channel}`)
  if (verifiedAt) tooltipParts.push(`核验日期：${verifiedAt}`)
  const tooltip = tooltipParts.join(' · ') || undefined

  if (unverified) {
    return {
      mainLabel: '票价以官方为准',
      mainTone: 'text-ink-muted font-medium',
      tooltip,
    }
  }

  if (priceType === 'partial_free' || (price === 0 && priceType === 'partial_free')) {
    return {
      mainLabel: '大门票免费',
      mainTone: 'font-semibold text-[var(--apple-success-text)]',
      badgeText: source === 'web_live' ? '联网核验' : undefined,
      badgeTone: 'bg-[var(--apple-teal-soft)] text-[var(--apple-teal-text)]',
      note: note || '园中园/项目另付',
      tooltip,
    }
  }

  if (price === 0) {
    const needsReserve = priceType === 'free_reservation' || Boolean(attraction.reservation_required)
    if (needsReserve) {
      return {
        mainLabel: '免费 · 需预约',
        mainTone: 'font-semibold text-[var(--apple-teal-text)]',
        badgeText: source === 'web_live' ? '联网核验' : undefined,
        badgeTone: 'bg-[var(--apple-teal-soft)] text-[var(--apple-teal-text)]',
        note: channel || note || undefined,
        tooltip,
      }
    }
    return {
      mainLabel: '免费开放',
      mainTone: 'font-semibold text-[var(--apple-success-text)]',
      badgeText:
        source === 'web_live'
          ? '联网核验'
          : source === 'amap_cost'
            ? '高德参考'
            : source === 'free_rule'
              ? '开放场所'
              : undefined,
      badgeTone:
        source === 'web_live'
          ? 'bg-[var(--apple-teal-soft)] text-[var(--apple-teal-text)]'
          : 'bg-surface-soft text-ink-secondary',
      tooltip,
    }
  }

  const badgeText =
    priceType === 'seasonal'
      ? '当季实查'
      : source === 'web_live'
        ? '联网核验'
        : source === 'amap_cost'
          ? '高德参考'
          : undefined
  const badgeTone =
    priceType === 'seasonal'
      ? 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
      : 'bg-[var(--apple-teal-soft)] text-[var(--apple-teal-text)]'

  return {
    mainLabel: `¥${formatMoney(price)}`,
    mainTone: 'font-semibold text-ink tabular-nums',
    badgeText,
    badgeTone,
    note: note || undefined,
    tooltip,
  }
}

export default function SpotCard({
  attraction,
  index,
  total,
  dayIndex,
  time,
  timeLabel,
  city,
  editMode,
  adjusting,
  highlighted,
  mapHovered = false,
  matchedRequirements,
  onFocus,
  onHoverCard,
  onXhs,
  onNav,
  onMove,
  onRemove,
  onSwapSimilar,
  onInsert,
  canDrag = false,
  isDragging = false,
  dragOffsetY = 0,
  dropIndicator = null,
  keyboardGrabbed = false,
  cardRef,
  onHandlePointerDown,
  onHandleKeyDown,
  onHandleBlur,
  editableTime = false,
  onEditTime,
}: SpotCardProps) {
  const [detailsOpen, setDetailsOpen] = useState(false)
  const leg = attraction.transit_from_prev
  const isClosedWarn = Boolean(attraction.tips && attraction.tips.includes('闭馆'))
  const ticketView = resolveTicketDisplay(attraction)
  const cardId = `card-day-${dayIndex}-attr-${index}`
  const hasExtraDetails = Boolean(
    attraction.address ||
      attraction.open_time ||
      attraction.closed_days ||
      attraction.tips ||
      attraction.official_channel ||
      (attraction.description && attraction.description.length > 56)
  )

  const handleCardClick = (e: MouseEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest('button, a')) return
    onFocus(attraction.location, attraction.name, cardId)
  }

  return (
    <div className="relative space-y-2">
      {dropIndicator === 'before' && (
        <div
          aria-hidden="true"
          className="pointer-events-none absolute -top-2.5 left-[64px] right-0 z-20 flex items-center md:left-[76px]"
        >
          <span className="-ml-1 h-2.5 w-2.5 rounded-full border-2 border-primary bg-surface shadow-sm" />
          <span className="h-0.5 flex-1 rounded-full bg-primary shadow-sm" />
        </div>
      )}

      {/* 极轻盈轨道式站间通勤衔接行 */}
      {leg && (
        <div className="grid grid-cols-[54px_1fr] items-center gap-3 md:grid-cols-[66px_1fr]">
          <div />
          <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 px-2 py-0.5 text-[12px] text-ink-muted">
            <span className="inline-flex items-center gap-1 font-medium text-primary">
              {leg.mode === 'walking' ? (
                <Footprints className="h-3.5 w-3.5" strokeWidth={2} />
              ) : leg.mode === 'drive' ? (
                <Car className="h-3.5 w-3.5" strokeWidth={2} />
              ) : (
                <TrainFront className="h-3.5 w-3.5" strokeWidth={2} />
              )}
              <span>
                {leg.summary || (leg.mode === 'walking' ? '步行' : leg.mode === 'drive' ? '驾车/打车' : '公交/地铁')}
              </span>
            </span>
            <span className="font-semibold text-ink-secondary tabular-nums">{leg.duration_minutes} 分钟</span>
            <span className="tabular-nums">· {formatKm(leg.distance_meters)}</span>
            {leg.cost_yuan > 0 && <span className="tabular-nums">· 约 ¥{leg.cost_yuan}</span>}
          </div>
        </div>
      )}

      <div
        ref={cardRef}
        id={cardId}
        onMouseEnter={() => {
          if (!isDragging) onHoverCard?.(cardId)
        }}
        onMouseLeave={() => {
          if (!isDragging) onHoverCard?.(null)
        }}
        style={
          isDragging
            ? { transform: `translate3d(0, ${dragOffsetY}px, 0) scale(1.015)` }
            : undefined
        }
        className={cn(
          'relative grid scroll-my-4 grid-cols-[54px_1fr] gap-3 rounded-[20px] md:grid-cols-[66px_1fr]',
          !isDragging && 'transition-[box-shadow,transform,opacity] duration-200 ease-apple',
          highlighted && 'ring-2 ring-primary/55',
          !highlighted && mapHovered && 'ring-1 ring-primary/40',
          isDragging && 'pointer-events-none z-30 shadow-xl ring-2 ring-primary/55',
          keyboardGrabbed && 'z-20 scale-[1.01] shadow-lg ring-2 ring-primary'
        )}
      >
        <div className="pt-4 text-right">
          {editableTime && onEditTime ? (
            <button
              type="button"
              onClick={(event) => onEditTime(event.currentTarget)}
              aria-label={`调整「${attraction.name}」时间，当前 ${time}`}
              title="点击自由调整游玩时间"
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
            'apple-group group cursor-pointer p-4 transition-all duration-200 hover:border-primary/35 hover:shadow-md',
            matchedRequirements && matchedRequirements.length > 0 && 'border-apple-orange/45',
            (isDragging || keyboardGrabbed) && 'border-primary/60'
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

          {/* 主信息行：序号 + 标题/评分 + 极小缩略图 */}
          <div className="flex items-start gap-3">
            <div className="flex items-center gap-1 pt-0.5">
              {canDrag && (
                <button
                  type="button"
                  disabled={adjusting}
                  aria-label={`拖拽或按空格调整「${attraction.name}」顺序（当前第 ${index + 1} 站）`}
                  aria-pressed={keyboardGrabbed}
                  title="按住拖拽，或聚焦后按空格 + 上下键调整顺序"
                  onPointerDown={(e) => onHandlePointerDown?.(e, index)}
                  onKeyDown={(e) => onHandleKeyDown?.(e, index)}
                  onBlur={() => onHandleBlur?.(index)}
                  className={cn(
                    'tj-drag-handle inline-flex h-6 w-5 flex-shrink-0 items-center justify-center rounded-md text-ink-muted/70 transition hover:bg-primary-soft hover:text-primary focus-visible:bg-primary-soft focus-visible:text-primary focus-visible:outline-none disabled:cursor-not-allowed disabled:opacity-40',
                    keyboardGrabbed && 'bg-primary text-white hover:bg-primary hover:text-white'
                  )}
                >
                  <GripVertical className="h-3.5 w-3.5" />
                </button>
              )}
              <span className="flex h-6 w-6 flex-shrink-0 items-center justify-center rounded-full bg-primary text-[12px] font-bold text-white tabular-nums">
                {index + 1}
              </span>
            </div>

            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-[16px] font-bold leading-snug tracking-[-0.015em] text-ink">
                  {attraction.name}
                </h3>
                {attraction.rating ? (
                  <span className="inline-flex items-center gap-0.5 text-[12px] font-semibold text-[var(--apple-warning-text)] tabular-nums">
                    <Star className="h-3 w-3" fill="currentColor" />
                    {attraction.rating}
                  </span>
                ) : null}
                {attraction.slot_label && (
                  <span className="rounded-pill bg-primary-soft px-2 py-0.5 text-[11px] font-medium text-primary">
                    {attraction.slot_label}
                  </span>
                )}
                {attraction.category && (
                  <span className="rounded-pill bg-surface-soft px-2 py-0.5 text-[11px] font-medium text-ink-secondary">
                    {attraction.category}
                  </span>
                )}
                {keyboardGrabbed && (
                  <span
                    aria-hidden="true"
                    className="rounded-pill bg-primary-soft px-2 py-0.5 text-[11px] font-semibold text-primary"
                  >
                    ↑↓ 调整 · Space 落位 · Esc 取消
                  </span>
                )}
              </div>

              {/* 精简一行核心事实：游玩时长 · 票价 · 需预约提醒 */}
              <div className="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1 text-[12px] text-ink-muted">
                <span className="inline-flex items-center gap-1 tabular-nums">
                  <Clock className="h-3 w-3" />
                  约 {attraction.visit_duration || 90} 分钟
                </span>

                <span className="inline-flex flex-wrap items-center gap-1" title={ticketView.tooltip}>
                  <Ticket className="h-3 w-3" />
                  <span>
                    {attraction.activity_kind === 'cafe' ||
                    attraction.activity_kind === 'nightlife' ||
                    attraction.activity_kind === 'shopping'
                      ? '消费参考'
                      : '门票'}
                  </span>
                  <span className={ticketView.mainTone}>{ticketView.mainLabel}</span>
                  {ticketView.badgeText && (
                    <span className={cn('rounded-pill px-1.5 py-0 text-[10px] font-semibold', ticketView.badgeTone)}>
                      {ticketView.badgeText}
                    </span>
                  )}
                  {ticketView.note && <span className="text-ink-muted">· {ticketView.note}</span>}
                </span>

                {attraction.reservation_required && (
                  <span
                    className="inline-flex items-center gap-1 font-medium text-[var(--apple-teal-text)]"
                    title={attraction.official_channel || attraction.reservation_tip || '建议提前实名预约'}
                  >
                    <CalendarCheck className="h-3 w-3" />
                    需预约
                  </span>
                )}

                {isClosedWarn && (
                  <span className="inline-flex items-center gap-1 font-semibold text-[var(--apple-warning-text)]">
                    <AlertTriangle className="h-3 w-3" />
                    {attraction.tips}
                  </span>
                )}
              </div>

              {/* 简洁描述（默认 2 行，展开看全部） */}
              {attraction.description && (
                <p
                  className={cn(
                    'mt-2 text-[13px] leading-relaxed text-ink-secondary',
                    !detailsOpen && 'line-clamp-2'
                  )}
                >
                  {attraction.description}
                </p>
              )}

              {/* 渐进披露详情区：开放时间、地址、预约贴士、闭馆日 */}
              {detailsOpen && (
                <div className="mt-2.5 space-y-1.5 rounded-[12px] bg-surface-soft/55 px-3 py-2.5 text-[12px] text-ink-secondary">
                  {attraction.open_time && (
                    <p className="tabular-nums">
                      <span className="font-medium text-ink">开放时间：</span>
                      {attraction.open_time}
                      {attraction.closed_days ? `（${attraction.closed_days}）` : ''}
                    </p>
                  )}
                  {attraction.reservation_required && (attraction.reservation_tip || attraction.official_channel) && (
                    <p>
                      <span className="font-medium text-ink">预约提示：</span>
                      {attraction.reservation_tip || attraction.official_channel}
                    </p>
                  )}
                  {attraction.tips && !isClosedWarn && (
                    <p>
                      <span className="font-medium text-ink">游玩贴士：</span>
                      {attraction.tips}
                    </p>
                  )}
                  {attraction.address && (
                    <p className="text-ink-muted">
                      <span className="font-medium text-ink">地址：</span>
                      {attraction.address}
                    </p>
                  )}
                </div>
              )}
            </div>

            {/* 极克制微缩实景图，不抢排版主体 */}
            {attraction.image_url && (
              <img
                src={attraction.image_url}
                alt={attraction.name}
                loading="lazy"
                className="hidden h-12 w-12 flex-shrink-0 rounded-[10px] border border-line bg-surface-soft object-cover opacity-90 sm:block"
              />
            )}
          </div>

          {/* 极简轻盈操作栏 */}
          <div className="mt-3 flex flex-wrap items-center gap-1 border-t border-line/70 pt-2.5">
            <button
              type="button"
              onClick={() => onFocus(attraction.location, attraction.name, cardId)}
              className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-primary transition-colors hover:bg-primary-soft"
            >
              <MapPin className="h-3.5 w-3.5" strokeWidth={2} />
              地图定位
            </button>
            <button
              type="button"
              onClick={() => onNav(attraction.name, attraction.location, attraction.address)}
              className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
            >
              <Navigation className="h-3.5 w-3.5" strokeWidth={1.9} />
              导航
            </button>
            <button
              type="button"
              onClick={() => onXhs(attraction.name, city)}
              className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink"
            >
              <BookOpen className="h-3.5 w-3.5" strokeWidth={1.9} />
              攻略
            </button>
            {onSwapSimilar && (
              <button
                type="button"
                disabled={adjusting}
                onClick={() => onSwapSimilar(dayIndex, index)}
                title="按顺路、风格、室内防雨、免费省钱等方向替换景点"
                className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-surface-soft hover:text-ink disabled:opacity-45"
              >
                <RefreshCw className="h-3.5 w-3.5" strokeWidth={1.9} />
                换一个
              </button>
            )}
            {onInsert && (
              <>
                <button
                  type="button"
                  disabled={adjusting}
                  onClick={() => onInsert(dayIndex, index)}
                  title={`在「${attraction.name}」上方插入新景点`}
                  className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-primary-soft hover:text-primary disabled:opacity-45"
                >
                  <Plus className="h-3.5 w-3.5" strokeWidth={2} />
                  上方插入
                </button>
                <button
                  type="button"
                  disabled={adjusting}
                  onClick={() => onInsert(dayIndex, index + 1)}
                  title={`在「${attraction.name}」下方插入新景点`}
                  className="apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] font-medium text-ink-secondary transition-colors hover:bg-primary-soft hover:text-primary disabled:opacity-45"
                >
                  <Plus className="h-3.5 w-3.5" strokeWidth={2} />
                  下方插入
                </button>
              </>
            )}

            <div className="ml-auto flex items-center gap-1">
              {hasExtraDetails && (
                <button
                  type="button"
                  onClick={() => setDetailsOpen((open) => !open)}
                  aria-expanded={detailsOpen}
                  className="apple-press inline-flex items-center gap-0.5 rounded-pill px-2 py-1 text-[12px] font-medium text-ink-muted transition-colors hover:bg-surface-soft hover:text-ink"
                >
                  <span>{detailsOpen ? '收起' : '详情'}</span>
                  {detailsOpen ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
                </button>
              )}

              {editMode && (
                <>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={index === 0}
                    onClick={() => onMove(dayIndex, index, -1)}
                    title="上移"
                    className="h-7 w-7 p-0"
                  >
                    <ArrowUp className="h-3.5 w-3.5" />
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={index >= total - 1}
                    onClick={() => onMove(dayIndex, index, 1)}
                    title="下移"
                    className="h-7 w-7 p-0"
                  >
                    <ArrowDown className="h-3.5 w-3.5" />
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={total <= 1}
                    onClick={() => onRemove(dayIndex, index)}
                    title="删除景点"
                    className="h-7 w-7 p-0 text-[var(--apple-danger-text)] hover:bg-[var(--apple-red-soft)]"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </Button>
                </>
              )}
            </div>
          </div>
        </div>
      </div>

      {dropIndicator === 'after' && (
        <div
          aria-hidden="true"
          className="pointer-events-none absolute -bottom-2.5 left-[64px] right-0 z-20 flex items-center md:left-[76px]"
        >
          <span className="-ml-1 h-2.5 w-2.5 rounded-full border-2 border-primary bg-surface shadow-sm" />
          <span className="h-0.5 flex-1 rounded-full bg-primary shadow-sm" />
        </div>
      )}
    </div>
  )
}
