import { useCallback, useEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react'
import { Plus } from 'lucide-react'
import MealCard from './MealCard'
import SpotCard from './SpotCard'
import HotelCard from './HotelCard'
import TimeAdjustPopover, {
  type TimeAdjustApplyPayload,
  type TimelineTimeTarget,
} from './TimeAdjustPopover'
import {
  splitAttractionsByMealSlots,
  type MealSlotSplit,
  type SlottedAttraction,
} from '@/lib/dayRouteOrder'
import { openAmapNav, openXhsSearch } from '@/lib/navigation'
import { endFromDuration, formatClock, parseClock, safeClock } from '@/lib/timeAdjust'
import type { DayPlan, Location, Meal } from '@/types/trip'

export { splitAttractionsByMealSlots, type MealSlotSplit, type SlottedAttraction }

interface TripTimelineProps {
  day: DayPlan
  dayIndex: number
  city: string
  editMode: boolean
  adjusting: boolean
  highlightedCardId: string
  mapHoveredCardId?: string | null
  matchedRequirementsByCardId?: Record<string, string[]>
  onFocus: (location?: Location | null, name?: string, cardId?: string) => void
  onHoverCard?: (cardId: string | null) => void
  onMove: (dayIndex: number, index: number, delta: number) => void
  onRemove: (dayIndex: number, index: number) => void
  onReplaceHotel: (dayIndex: number) => void
  onSwapSimilar?: (dayIndex: number, index: number) => void
  /** 手动插入景点：insertIndex 为当天扁平景点下标（0=首站前，attractions.length=末尾追加）。 */
  onInsertSpot?: (dayIndex: number, insertIndex: number) => void
  onSwapMeal?: (dayIndex: number, mealIndex: number, meal: Meal) => void
  onReorderDay?: (dayIndex: number, orderIndices: number[]) => void
  /** 用户在时间调控器里确认后，把起止时间写回行程；shiftFollowing 表示同步顺延当天后续景点。 */
  onUpdateAttractionTime?: (
    dayIndex: number,
    index: number,
    start: string,
    end: string,
    shiftFollowing: boolean
  ) => void
  onUpdateMealTime?: (dayIndex: number, mealIndex: number, time: string) => void
  onUpdateHotelReturnTime?: (dayIndex: number, time: string) => void
}

interface TimeEditorState {
  anchor: HTMLElement
  target: TimelineTimeTarget
  spotIndex?: number
  mealIndex?: number
}

interface ActivePointerDrag {
  pointerId: number
  fromIndex: number
  startClientY: number
  startScrollY: number
  midpointsDocY: number[]
  insertBefore: number
  handleEl: HTMLButtonElement | null
}

/** 计算将 fromIndex 移动到 insertBefore 位置后的索引序列；无变化时返回 null。 */
export const computeReorderedIndices = (
  length: number,
  fromIndex: number,
  insertBefore: number
): number[] | null => {
  if (fromIndex < 0 || fromIndex >= length) return null
  if (insertBefore < 0 || insertBefore > length) return null
  if (insertBefore === fromIndex || insertBefore === fromIndex + 1) return null
  const indices = Array.from({ length }, (_, i) => i)
  const [moved] = indices.splice(fromIndex, 1)
  const targetIndex = insertBefore > fromIndex ? insertBefore - 1 : insertBefore
  indices.splice(targetIndex, 0, moved)
  return indices
}

const mealDefaultTime = (type: string) =>
  type === 'breakfast' ? '08:00' : type === 'lunch' ? '12:00' : type === 'dinner' ? '18:00' : '19:30'
const mealLabel = (type: string) => (type === 'dinner' ? '晚餐' : type === 'snack' ? '特色小吃' : '餐食')
const morningFallback = (idx: number) => (idx === 0 ? '09:30' : '10:45')
const afternoonFallback = (idx: number) => ['14:00', '15:30', '16:30'][idx] ?? '17:00'
const eveningFallback = (idx: number) => (idx === 0 ? '19:00' : '20:30')

/** 餐饮展示时间：优先用户自定义时间，其次按餐别回退。 */
const mealDisplayTime = (meal: Meal, fallback?: string): string =>
  safeClock(meal.start_time) || fallback || mealDefaultTime(meal.type)

/** 推算早餐展示时间：默认 08:00；若当天首站晚出发（如 10:30 后），顺延至出发前 60 分钟。 */
const resolveBreakfastTime = (firstStart?: string): string => {
  if (!firstStart) return '08:00'
  const match = firstStart.trim().match(/^(\d{1,2}):(\d{2})$/)
  if (!match) return '08:00'
  const minutes = Number(match[1]) * 60 + Number(match[2])
  if (!Number.isFinite(minutes) || minutes <= 9 * 60 + 30) return '08:00'
  const target = Math.min(10 * 60, Math.max(8 * 60, minutes - 60))
  const hh = String(Math.floor(target / 60)).padStart(2, '0')
  const mm = String(target % 60).padStart(2, '0')
  return `${hh}:${mm}`
}

/** 优先用 AI/程序给出的起止时间，旧行程回退到固定作息。 */
const spotTime = (attraction: { start_time?: string; end_time?: string }, fallback: string): string => {
  const start = (attraction.start_time || '').trim()
  const end = (attraction.end_time || '').trim()
  if (start && end) return `${start}-${end}`
  return start || fallback
}

/** 每日时间轴：早餐 → 上午景点 → 午餐 → 下午景点 → 晚餐/小吃 → 夜间景点 → 酒店 → 备选。 */
export default function TripTimeline({
  day,
  dayIndex,
  city,
  editMode,
  adjusting,
  highlightedCardId,
  mapHoveredCardId = null,
  matchedRequirementsByCardId = {},
  onFocus,
  onHoverCard,
  onMove,
  onRemove,
  onReplaceHotel,
  onSwapSimilar,
  onInsertSpot,
  onSwapMeal,
  onReorderDay,
  onUpdateAttractionTime,
  onUpdateMealTime,
  onUpdateHotelReturnTime,
}: TripTimelineProps) {
  const spotCardRefs = useRef<Map<number, HTMLDivElement>>(new Map())
  const dragSessionRef = useRef<ActivePointerDrag | null>(null)
  const [draggingIndex, setDraggingIndex] = useState<number | null>(null)
  const [dragOffsetY, setDragOffsetY] = useState(0)
  const [insertBeforeIndex, setInsertBeforeIndex] = useState<number | null>(null)
  const [keyboardGrabbedIndex, setKeyboardGrabbedIndex] = useState<number | null>(null)
  const [statusAnnouncement, setStatusAnnouncement] = useState('')
  const [timeEditor, setTimeEditor] = useState<TimeEditorState | null>(null)
  const announceTimerRef = useRef<number | null>(null)

  const meals = day.meals ?? []
  const attractions = day.attractions ?? []
  const alternatives = day.alternatives ?? []
  const breakfast = meals.find((meal) => meal.type === 'breakfast')
  const lunch = meals.find((meal) => meal.type === 'lunch')
  const dinnerAndSnack = meals.filter((meal) => meal.type !== 'breakfast' && meal.type !== 'lunch')
  const isHighlighted = (cardId: string) => highlightedCardId === cardId
  const isMapHovered = (cardId: string) => mapHoveredCardId === cardId
  const canDrag = Boolean(onReorderDay) && attractions.length > 1

  const slots = splitAttractionsByMealSlots(attractions)

  const announce = useCallback((message: string) => {
    if (announceTimerRef.current) window.clearTimeout(announceTimerRef.current)
    setStatusAnnouncement('')
    announceTimerRef.current = window.setTimeout(() => {
      setStatusAnnouncement(message)
    }, 80)
  }, [])

  const finishPointerDrag = useCallback(() => {
    const session = dragSessionRef.current
    if (session?.handleEl) {
      try {
        if (session.handleEl.hasPointerCapture?.(session.pointerId)) {
          session.handleEl.releasePointerCapture(session.pointerId)
        }
      } catch {
        // 忽略释放捕获异常
      }
    }
    dragSessionRef.current = null
    document.documentElement.classList.remove('tj-is-dragging')
    setDraggingIndex(null)
    setDragOffsetY(0)
    setInsertBeforeIndex(null)
  }, [])

  // 卸载或切换天数时清理拖拽状态与播报计时器
  useEffect(() => {
    return () => {
      finishPointerDrag()
      if (announceTimerRef.current) window.clearTimeout(announceTimerRef.current)
    }
  }, [dayIndex, finishPointerDrag])

  // 切换天数时收起时间调控器，避免把上一站的时间写到新的一天
  useEffect(() => {
    setTimeEditor(null)
  }, [dayIndex])

  const openSpotTimeEditor = (
    item: SlottedAttraction,
    fallbackTime: string,
    timeLabel: string,
    anchor: HTMLElement
  ) => {
    if (!onUpdateAttractionTime || adjusting) return
    const attraction = item.attraction
    const fallbackStart = safeClock(fallbackTime) || '09:30'
    const start = safeClock(attraction.start_time) || fallbackStart
    const visitMinutes =
      attraction.visit_duration && attraction.visit_duration > 0 ? attraction.visit_duration : 90
    const startMinutes = parseClock(start) ?? 9 * 60 + 30
    const end =
      safeClock(attraction.end_time) || endFromDuration(start, visitMinutes) || formatClock(startMinutes + visitMinutes)
    setTimeEditor({
      anchor,
      spotIndex: item.index,
      target: {
        kind: 'spot',
        name: attraction.name,
        subtitle: `第 ${item.index + 1} 站 · ${timeLabel}`,
        start,
        end,
      },
    })
  }

  const openMealTimeEditor = (
    meal: Meal,
    mealIndex: number,
    displayTime: string,
    presetTime: string,
    label: string,
    anchor: HTMLElement
  ) => {
    if (!onUpdateMealTime || adjusting) return
    setTimeEditor({
      anchor,
      mealIndex,
      target: {
        kind: 'meal',
        name: meal.name,
        subtitle: label,
        time: displayTime,
        presetTime,
      },
    })
  }

  const openHotelTimeEditor = (anchor: HTMLElement) => {
    if (!onUpdateHotelReturnTime || adjusting) return
    setTimeEditor({
      anchor,
      target: {
        kind: 'hotel',
        name: day.hotel?.name || '入住酒店',
        subtitle: '回酒店休息',
        time: safeClock(day.hotel_return_time) || '21:00',
        presetTime: '21:00',
      },
    })
  }

  const applyTimeEditor = (payload: TimeAdjustApplyPayload) => {
    const editor = timeEditor
    if (!editor) return
    if (payload.kind === 'spot' && editor.spotIndex != null && payload.start && payload.end) {
      onUpdateAttractionTime?.(
        dayIndex,
        editor.spotIndex,
        payload.start,
        payload.end,
        Boolean(payload.shiftFollowing)
      )
    } else if (payload.kind === 'meal' && editor.mealIndex != null && payload.time) {
      onUpdateMealTime?.(dayIndex, editor.mealIndex, payload.time)
    } else if (payload.kind === 'hotel' && payload.time) {
      onUpdateHotelReturnTime?.(dayIndex, payload.time)
    }
    setTimeEditor(null)
  }

  const handlePointerDown = useCallback(
    (e: PointerEvent<HTMLButtonElement>, index: number) => {
      if (!canDrag || adjusting || !onReorderDay) return
      if (e.button !== 0 || dragSessionRef.current) return
      e.preventDefault()

      const scrollY = window.scrollY
      const midpointsDocY = attractions.map((_, idx) => {
        const el = spotCardRefs.current.get(idx)
        if (!el) return idx * 140
        const rect = el.getBoundingClientRect()
        return rect.top + rect.height / 2 + scrollY
      })

      const handleEl = e.currentTarget
      try {
        handleEl.setPointerCapture?.(e.pointerId)
      } catch {
        // jsdom 或部分环境无 pointer capture
      }

      const session: ActivePointerDrag = {
        pointerId: e.pointerId,
        fromIndex: index,
        startClientY: e.clientY,
        startScrollY: scrollY,
        midpointsDocY,
        insertBefore: index,
        handleEl,
      }
      dragSessionRef.current = session
      document.documentElement.classList.add('tj-is-dragging')
      setKeyboardGrabbedIndex(null)
      setDraggingIndex(index)
      setDragOffsetY(0)
      setInsertBeforeIndex(null)

      const cleanupListeners = () => {
        document.removeEventListener('pointermove', onPointerMove)
        document.removeEventListener('pointerup', onPointerUp)
        document.removeEventListener('pointercancel', onPointerCancel)
        document.removeEventListener('keydown', onEscapeCancel)
      }

      const onPointerMove = (moveEvent: globalThis.PointerEvent) => {
        const active = dragSessionRef.current
        if (!active || moveEvent.pointerId !== active.pointerId) return
        const currentScrollY = window.scrollY
        const deltaY = moveEvent.clientY - active.startClientY + (currentScrollY - active.startScrollY)
        setDragOffsetY(deltaY)

        const pointerDocY = moveEvent.clientY + currentScrollY
        let nextInsert = active.midpointsDocY.length
        for (let i = 0; i < active.midpointsDocY.length; i++) {
          if (pointerDocY < active.midpointsDocY[i]) {
            nextInsert = i
            break
          }
        }
        active.insertBefore = nextInsert
        if (nextInsert === active.fromIndex || nextInsert === active.fromIndex + 1) {
          setInsertBeforeIndex(null)
        } else {
          setInsertBeforeIndex(nextInsert)
        }
      }

      const onPointerUp = (upEvent: globalThis.PointerEvent) => {
        const active = dragSessionRef.current
        if (!active || upEvent.pointerId !== active.pointerId) return
        cleanupListeners()
        const order = computeReorderedIndices(attractions.length, active.fromIndex, active.insertBefore)
        const movedName = attractions[active.fromIndex]?.name || '该景点'
        finishPointerDrag()
        if (order) {
          const newPos = order.indexOf(active.fromIndex) + 1
          onReorderDay(dayIndex, order)
          announce(`已将「${movedName}」移动到第 ${newPos} 站`)
        }
      }

      const onPointerCancel = (cancelEvent: globalThis.PointerEvent) => {
        const active = dragSessionRef.current
        if (!active || cancelEvent.pointerId !== active.pointerId) return
        cleanupListeners()
        finishPointerDrag()
        announce('已取消拖拽排序')
      }

      const onEscapeCancel = (keyEvent: globalThis.KeyboardEvent) => {
        if (keyEvent.key !== 'Escape') return
        keyEvent.preventDefault()
        cleanupListeners()
        finishPointerDrag()
        announce('已取消拖拽排序')
      }

      document.addEventListener('pointermove', onPointerMove)
      document.addEventListener('pointerup', onPointerUp)
      document.addEventListener('pointercancel', onPointerCancel)
      document.addEventListener('keydown', onEscapeCancel)
    },
    [adjusting, announce, attractions, canDrag, dayIndex, finishPointerDrag, onReorderDay]
  )

  const handleKeyDown = useCallback(
    (e: KeyboardEvent<HTMLButtonElement>, index: number) => {
      if (!canDrag || adjusting || !onReorderDay) return
      const name = attractions[index]?.name || `第 ${index + 1} 站`

      if (e.key === ' ' || e.key === 'Enter') {
        e.preventDefault()
        if (keyboardGrabbedIndex === index) {
          setKeyboardGrabbedIndex(null)
          announce(`已确认「${name}」位于第 ${index + 1} 站`)
        } else {
          setKeyboardGrabbedIndex(index)
          announce(`已抓起「${name}」，请按上下方向键调整顺序，按空格确认或 Esc 取消`)
        }
        return
      }

      if (keyboardGrabbedIndex !== index) return

      if (e.key === 'Escape') {
        e.preventDefault()
        setKeyboardGrabbedIndex(null)
        announce(`已取消调整「${name}」的顺序`)
        return
      }

      if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
        e.preventDefault()
        const delta = e.key === 'ArrowUp' ? -1 : 1
        const nextIndex = index + delta
        if (nextIndex < 0 || nextIndex >= attractions.length) return
        const order = Array.from({ length: attractions.length }, (_, i) => i)
        ;[order[index], order[nextIndex]] = [order[nextIndex], order[index]]
        setKeyboardGrabbedIndex(nextIndex)
        onReorderDay(dayIndex, order)
        announce(`已将「${name}」移动到第 ${nextIndex + 1} 站`)
        window.requestAnimationFrame(() => {
          const movedCard = spotCardRefs.current.get(nextIndex)
          movedCard?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
          const handleBtn = movedCard?.querySelector<HTMLButtonElement>('button.tj-drag-handle')
          handleBtn?.focus({ preventScroll: true })
        })
      }
    },
    [adjusting, announce, attractions, canDrag, dayIndex, keyboardGrabbedIndex, onReorderDay]
  )

  const resolveDropIndicator = (spotIndex: number): 'before' | 'after' | null => {
    if (insertBeforeIndex === null || draggingIndex === null) return null
    if (insertBeforeIndex === spotIndex) return 'before'
    if (insertBeforeIndex === attractions.length && spotIndex === attractions.length - 1) return 'after'
    return null
  }

  const renderSpotCard = (item: SlottedAttraction, fallbackTime: string, timeLabel: string) => {
    const cardId = `card-day-${dayIndex}-attr-${item.index}`
    return (
      <SpotCard
        key={`spot-${item.index}-${item.attraction.name}`}
        attraction={item.attraction}
        index={item.index}
        total={attractions.length}
        dayIndex={dayIndex}
        time={spotTime(item.attraction, fallbackTime)}
        timeLabel={timeLabel}
        city={city}
        editMode={editMode}
        adjusting={adjusting}
        highlighted={isHighlighted(cardId)}
        mapHovered={isMapHovered(cardId)}
        matchedRequirements={matchedRequirementsByCardId[cardId]}
        onFocus={onFocus}
        onHoverCard={onHoverCard}
        onXhs={openXhsSearch}
        onNav={openAmapNav}
        onMove={onMove}
        onRemove={onRemove}
        onSwapSimilar={onSwapSimilar}
        onInsert={onInsertSpot}
        canDrag={canDrag}
        isDragging={draggingIndex === item.index}
        dragOffsetY={draggingIndex === item.index ? dragOffsetY : 0}
        dropIndicator={resolveDropIndicator(item.index)}
        keyboardGrabbed={keyboardGrabbedIndex === item.index}
        cardRef={(el) => {
          if (el) spotCardRefs.current.set(item.index, el)
          else spotCardRefs.current.delete(item.index)
        }}
        onHandlePointerDown={handlePointerDown}
        onHandleKeyDown={handleKeyDown}
        onHandleBlur={(idx) => {
          if (keyboardGrabbedIndex === idx) setKeyboardGrabbedIndex(null)
        }}
        editableTime={Boolean(onUpdateAttractionTime) && !adjusting}
        onEditTime={(anchor) => openSpotTimeEditor(item, fallbackTime, timeLabel, anchor)}
      />
    )
  }

  return (
    <div className="relative flex flex-col gap-4 py-1 before:absolute before:bottom-3 before:left-[63px] before:top-3 before:w-px before:bg-line md:before:left-[75px]">
      <p role="status" aria-live="polite" className="tj-visually-hidden">
        {statusAnnouncement}
      </p>

      {breakfast && (
        <MealCard
          meal={breakfast}
          mealIndex={meals.indexOf(breakfast)}
          time={mealDisplayTime(breakfast, resolveBreakfastTime(attractions[0]?.start_time))}
          timeLabel="早餐"
          city={city}
          dayIndex={dayIndex}
          adjusting={adjusting}
          highlighted={isHighlighted(`card-day-${dayIndex}-meal-${breakfast.type}-${breakfast.name}`)}
          mapHovered={isMapHovered(`card-day-${dayIndex}-meal-${breakfast.type}-${breakfast.name}`)}
          matchedRequirements={matchedRequirementsByCardId[`card-day-${dayIndex}-meal-${breakfast.type}-${breakfast.name}`]}
          onFocus={onFocus}
          onHoverCard={onHoverCard}
          onXhs={openXhsSearch}
          onNav={openAmapNav}
          onSwapMeal={onSwapMeal}
          editableTime={Boolean(onUpdateMealTime) && !adjusting}
          onEditTime={(anchor) =>
            openMealTimeEditor(
              breakfast,
              meals.indexOf(breakfast),
              mealDisplayTime(breakfast, resolveBreakfastTime(attractions[0]?.start_time)),
              resolveBreakfastTime(attractions[0]?.start_time),
              '早餐',
              anchor
            )
          }
        />
      )}

      {slots.morning.map((item, pos) => renderSpotCard(item, morningFallback(pos), '上午游玩'))}

      {lunch && (
        <MealCard
          meal={lunch}
          mealIndex={meals.indexOf(lunch)}
          time={mealDisplayTime(lunch, '12:00')}
          timeLabel="午餐"
          city={city}
          dayIndex={dayIndex}
          adjusting={adjusting}
          highlighted={isHighlighted(`card-day-${dayIndex}-meal-${lunch.type}-${lunch.name}`)}
          mapHovered={isMapHovered(`card-day-${dayIndex}-meal-${lunch.type}-${lunch.name}`)}
          matchedRequirements={matchedRequirementsByCardId[`card-day-${dayIndex}-meal-${lunch.type}-${lunch.name}`]}
          onFocus={onFocus}
          onHoverCard={onHoverCard}
          onXhs={openXhsSearch}
          onNav={openAmapNav}
          onSwapMeal={onSwapMeal}
          editableTime={Boolean(onUpdateMealTime) && !adjusting}
          onEditTime={(anchor) =>
            openMealTimeEditor(
              lunch,
              meals.indexOf(lunch),
              mealDisplayTime(lunch, '12:00'),
              '12:00',
              '午餐',
              anchor
            )
          }
        />
      )}

      {slots.afternoon.map((item, pos) =>
        renderSpotCard(item, afternoonFallback(pos), pos === 0 ? '下午游玩' : '深度游览')
      )}

      {dinnerAndSnack.map((meal, index) => {
        const mealCardId = `card-day-${dayIndex}-meal-${meal.type}-${meal.name}`
        const fallbackTime = mealDefaultTime(meal.type)
        return (
          <MealCard
            key={`meal-${index}`}
            meal={meal}
            mealIndex={meals.indexOf(meal)}
            time={mealDisplayTime(meal, fallbackTime)}
            timeLabel={mealLabel(meal.type)}
            city={city}
            dayIndex={dayIndex}
            adjusting={adjusting}
            highlighted={isHighlighted(mealCardId)}
            mapHovered={isMapHovered(mealCardId)}
            matchedRequirements={matchedRequirementsByCardId[mealCardId]}
            onFocus={onFocus}
            onHoverCard={onHoverCard}
            onXhs={openXhsSearch}
            onNav={openAmapNav}
            onSwapMeal={onSwapMeal}
            editableTime={Boolean(onUpdateMealTime) && !adjusting}
            onEditTime={(anchor) =>
              openMealTimeEditor(
                meal,
                meals.indexOf(meal),
                mealDisplayTime(meal, fallbackTime),
                fallbackTime,
                mealLabel(meal.type),
                anchor
              )
            }
          />
        )
      })}

      {slots.evening.map((item, pos) =>
        renderSpotCard(
          item,
          eveningFallback(pos),
          item.attraction.slot_label?.trim() ||
            (item.attraction.activity_kind === 'nightlife' ? '晚间微醺' : '晚间游览')
        )
      )}

      {onInsertSpot && (
        <div className="grid grid-cols-[54px_1fr] gap-3 md:grid-cols-[66px_1fr]">
          <div />
          <button
            type="button"
            disabled={adjusting}
            onClick={() => onInsertSpot(dayIndex, attractions.length)}
            title="搜索高德真实地点，追加到当天最后一站之后"
            className="apple-press inline-flex items-center justify-center gap-1.5 rounded-[16px] border border-dashed border-line bg-surface-soft/40 px-4 py-2.5 text-[13px] font-semibold text-ink-secondary transition-colors hover:border-primary/50 hover:bg-primary-soft/60 hover:text-primary disabled:opacity-45"
          >
            <Plus className="h-4 w-4" strokeWidth={2} />
            添加景点（追加到当天末尾）
          </button>
        </div>
      )}

      {day.hotel && (
        <HotelCard
          hotel={day.hotel}
          dayIndex={dayIndex}
          city={city}
          returnTime={day.hotel_return_time}
          editMode={editMode}
          adjusting={adjusting}
          highlighted={isHighlighted(`card-day-${dayIndex}-hotel`)}
          mapHovered={isMapHovered(`card-day-${dayIndex}-hotel`)}
          matchedRequirements={matchedRequirementsByCardId[`card-day-${dayIndex}-hotel`]}
          onFocus={onFocus}
          onHoverCard={onHoverCard}
          onXhs={openXhsSearch}
          onNav={openAmapNav}
          onReplace={onReplaceHotel}
          editableTime={Boolean(onUpdateHotelReturnTime) && !adjusting}
          onEditTime={openHotelTimeEditor}
        />
      )}

      {alternatives.length > 0 && (
        <div
          id={`card-day-${dayIndex}-alternatives`}
          className="rounded-[16px] border border-dashed border-line bg-surface-soft/55 px-4 py-3"
        >
          <p className="text-xs font-bold text-ink-secondary">备选</p>
          <div className="mt-1.5 flex flex-wrap gap-1.5">
            {alternatives.map((attraction, index) => (
              <span
                key={`alt-${index}`}
                className="rounded-pill bg-surface px-2.5 py-0.5 text-xs font-medium text-ink-secondary shadow-sm"
              >
                {attraction.name}
              </span>
            ))}
          </div>
        </div>
      )}

      {timeEditor && (
        <TimeAdjustPopover
          key={`${dayIndex}-${timeEditor.target.kind}-${timeEditor.spotIndex ?? timeEditor.mealIndex ?? 'hotel'}`}
          open
          anchorEl={timeEditor.anchor}
          target={timeEditor.target}
          onClose={() => setTimeEditor(null)}
          onApply={applyTimeEditor}
        />
      )}
    </div>
  )
}
