import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { Check, Clock3, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'
import {
  clockDuration,
  endFromDuration,
  formatDurationCN,
  parseClock,
  shiftClock,
  validateTimeRange,
} from '@/lib/timeAdjust'

/** 时间轴左侧可调控的时间目标：景点用起止区间，餐饮/酒店用单个时间点。 */
export type TimelineTimeTarget =
  | {
      kind: 'spot'
      name: string
      subtitle: string
      start: string
      end: string
    }
  | {
      kind: 'meal' | 'hotel'
      name: string
      subtitle: string
      time: string
      presetTime: string
    }

export interface TimeAdjustApplyPayload {
  kind: 'spot' | 'meal' | 'hotel'
  start?: string
  end?: string
  time?: string
  shiftFollowing?: boolean
}

interface TimeAdjustPopoverProps {
  open: boolean
  anchorEl: HTMLElement | null
  target: TimelineTimeTarget | null
  onClose: () => void
  onApply: (payload: TimeAdjustApplyPayload) => void
}

const SHIFT_OPTIONS = [-30, -15, 15, 30] as const
const DURATION_OPTIONS = [60, 90, 120, 150] as const
const POPOVER_WIDTH = 322

const chipClass =
  'rounded-[9px] border border-line bg-surface px-1 py-1.5 text-[12px] font-semibold text-ink-secondary tabular-nums transition-colors hover:border-primary/40 hover:text-primary disabled:pointer-events-none disabled:opacity-40'

/** 点击左侧时间后在时间列旁展开的轻量时间调控器。 */
export default function TimeAdjustPopover({
  open,
  anchorEl,
  target,
  onClose,
  onApply,
}: TimeAdjustPopoverProps) {
  const popoverRef = useRef<HTMLDivElement | null>(null)
  const [position, setPosition] = useState<{ left: number; top: number } | null>(null)
  const [mobile, setMobile] = useState(false)
  const [start, setStart] = useState(target?.kind === 'spot' ? target.start : '')
  const [end, setEnd] = useState(target?.kind === 'spot' ? target.end : '')
  const [pointTime, setPointTime] = useState(target && target.kind !== 'spot' ? target.time : '')
  const [shiftFollowing, setShiftFollowing] = useState(true)
  const [error, setError] = useState('')

  const rangeDuration = target?.kind === 'spot' ? clockDuration(start, end) : null
  const startDelta = useMemo(() => {
    if (target?.kind !== 'spot') return 0
    const before = parseClock(target.start)
    const after = parseClock(start)
    if (before === null || after === null) return 0
    return after - before
  }, [start, target])

  const reposition = useCallback(() => {
    if (!anchorEl || typeof window === 'undefined') return
    const rect = anchorEl.getBoundingClientRect()
    if (window.innerWidth < 640) {
      setMobile(true)
      setPosition(null)
      return
    }
    setMobile(false)
    const height = popoverRef.current?.offsetHeight ?? (target?.kind === 'spot' ? 404 : 300)
    let left = rect.right + 14
    if (left + POPOVER_WIDTH > window.innerWidth - 12) {
      left = rect.left - POPOVER_WIDTH - 14
    }
    if (left < 12) left = Math.max(12, (window.innerWidth - POPOVER_WIDTH) / 2)
    let top = rect.top - 10
    top = Math.min(top, window.innerHeight - height - 12)
    top = Math.max(12, top)
    setPosition({ left, top })
  }, [anchorEl, target?.kind])

  // 打开后按实际内容高度定位，并跟随页面滚动/窗口缩放重新贴靠时间列
  useLayoutEffect(() => {
    if (!open) return
    reposition()
  }, [open, reposition, error])

  useEffect(() => {
    if (!open) return
    const onScrollOrResize = () => reposition()
    window.addEventListener('scroll', onScrollOrResize, true)
    window.addEventListener('resize', onScrollOrResize)
    return () => {
      window.removeEventListener('scroll', onScrollOrResize, true)
      window.removeEventListener('resize', onScrollOrResize)
    }
  }, [open, reposition])

  // 点击外部或按 Esc 关闭
  useEffect(() => {
    if (!open) return
    const onPointerDown = (event: PointerEvent) => {
      const node = event.target as Node | null
      if (!node) return
      if (popoverRef.current?.contains(node)) return
      if (anchorEl?.contains(node)) return
      onClose()
    }
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return
      event.stopPropagation()
      onClose()
    }
    document.addEventListener('pointerdown', onPointerDown, true)
    document.addEventListener('keydown', onKeyDown, true)
    return () => {
      document.removeEventListener('pointerdown', onPointerDown, true)
      document.removeEventListener('keydown', onKeyDown, true)
    }
  }, [anchorEl, onClose, open])

  if (!open || !target) return null

  const handleShift = (deltaMinutes: number) => {
    if (target.kind === 'spot') {
      const nextStart = shiftClock(start, deltaMinutes)
      const nextEnd = shiftClock(end, deltaMinutes)
      if (!nextStart || !nextEnd) {
        setError('平移后会超出当天 00:00–23:59 范围')
        return
      }
      setError('')
      setStart(nextStart)
      setEnd(nextEnd)
      return
    }
    const next = shiftClock(pointTime, deltaMinutes)
    if (!next) {
      setError('平移后会超出当天 00:00–23:59 范围')
      return
    }
    setError('')
    setPointTime(next)
  }

  const handleDuration = (minutes: number) => {
    const nextEnd = endFromDuration(start, minutes)
    if (!nextEnd) {
      setError('该开始时间放不下这个游玩时长')
      return
    }
    setError('')
    setEnd(nextEnd)
  }

  const handleApply = () => {
    if (target.kind === 'spot') {
      const validation = validateTimeRange(start, end)
      if (!validation.ok) {
        setError(validation.message)
        return
      }
      onApply({ kind: 'spot', start, end, shiftFollowing: shiftFollowing && startDelta !== 0 })
      return
    }
    if (parseClock(pointTime) === null) {
      setError('时间格式应为 HH:mm')
      return
    }
    onApply({ kind: target.kind, time: pointTime })
  }

  const content = (
    <div
      ref={popoverRef}
      role="dialog"
      aria-modal="false"
      aria-label={`调整「${target.name}」时间`}
      style={mobile ? undefined : { left: position?.left ?? -9999, top: position?.top ?? -9999 }}
      className={cn(
        'apple-glass-strong fixed z-[60] rounded-[18px] border border-[var(--apple-glass-border)] p-3.5 shadow-xl',
        mobile ? 'bottom-3 left-3 right-3 w-auto' : 'w-[322px]'
      )}
    >
      <div className="flex items-start gap-2">
        <span className="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-primary-soft text-primary">
          <Clock3 className="h-3.5 w-3.5" strokeWidth={2.2} />
        </span>
        <div className="min-w-0 flex-1">
          <p className="text-[13px] font-bold text-ink">调整时间</p>
          <p className="truncate text-[11px] text-ink-muted">
            {target.name}
            {target.subtitle ? ` · ${target.subtitle}` : ''}
          </p>
        </div>
        <button
          type="button"
          aria-label="关闭时间调整"
          onClick={onClose}
          className="apple-press -mr-1 -mt-1 flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-ink-muted transition-colors hover:bg-surface-soft hover:text-ink"
        >
          <X className="h-4 w-4" />
        </button>
      </div>

      {target.kind === 'spot' ? (
        <>
          <div className="mt-3 grid grid-cols-2 gap-2">
            <label className="block">
              <span className="mb-1 block text-[11px] font-semibold text-ink-muted">开始时间</span>
              <input
                type="time"
                step={300}
                value={start}
                aria-label="开始时间"
                onChange={(event) => {
                  setError('')
                  setStart(event.target.value)
                }}
                className="w-full rounded-[10px] border border-line bg-surface px-2.5 py-2 text-[15px] font-bold text-ink tabular-nums outline-none transition focus:border-primary focus:ring-2 focus:ring-primary/25"
              />
            </label>
            <label className="block">
              <span className="mb-1 block text-[11px] font-semibold text-ink-muted">结束时间</span>
              <input
                type="time"
                step={300}
                value={end}
                aria-label="结束时间"
                onChange={(event) => {
                  setError('')
                  setEnd(event.target.value)
                }}
                className="w-full rounded-[10px] border border-line bg-surface px-2.5 py-2 text-[15px] font-bold text-ink tabular-nums outline-none transition focus:border-primary focus:ring-2 focus:ring-primary/25"
              />
            </label>
          </div>

          <div className="mt-2 flex items-center justify-between rounded-[10px] bg-surface-soft/75 px-2.5 py-1.5 text-[12px]">
            <span className="text-ink-muted">游玩时长</span>
            <span className="font-bold text-ink tabular-nums">{formatDurationCN(rangeDuration)}</span>
          </div>

          <p className="mt-3 text-[11px] font-semibold text-ink-muted">整体平移</p>
          <div className="mt-1.5 grid grid-cols-4 gap-1.5">
            {SHIFT_OPTIONS.map((delta) => (
              <button key={delta} type="button" className={chipClass} onClick={() => handleShift(delta)}>
                {delta > 0 ? `+${delta}` : delta} 分
              </button>
            ))}
          </div>

          <p className="mt-2.5 text-[11px] font-semibold text-ink-muted">游玩时长快捷</p>
          <div className="mt-1.5 grid grid-cols-4 gap-1.5">
            {DURATION_OPTIONS.map((minutes) => (
              <button
                key={minutes}
                type="button"
                className={cn(chipClass, rangeDuration === minutes && 'border-primary/50 bg-primary-soft text-primary')}
                onClick={() => handleDuration(minutes)}
              >
                {minutes / 60} 小时
              </button>
            ))}
          </div>

          {startDelta !== 0 && (
            <label className="mt-2.5 flex cursor-pointer items-start gap-2 rounded-[10px] bg-primary-soft/45 px-2.5 py-2">
              <input
                type="checkbox"
                checked={shiftFollowing}
                aria-label="顺延当天后续行程"
                onChange={(event) => setShiftFollowing(event.target.checked)}
                className="mt-0.5 h-3.5 w-3.5 shrink-0 accent-primary"
              />
              <span className="text-[11px] leading-snug text-ink-secondary">
                顺延当天后续行程
                <span className="block text-ink-muted">
                  后续景点同步{startDelta > 0 ? '后移' : '前移'} {Math.abs(startDelta)} 分钟
                </span>
              </span>
            </label>
          )}
        </>
      ) : (
        <>
          <div className="mt-3">
            <label className="block">
              <span className="mb-1 block text-[11px] font-semibold text-ink-muted">
                {target.kind === 'hotel' ? '回到酒店时间' : '用餐时间'}
              </span>
              <input
                type="time"
                step={300}
                value={pointTime}
                aria-label={target.kind === 'hotel' ? '回到酒店时间' : '用餐时间'}
                onChange={(event) => {
                  setError('')
                  setPointTime(event.target.value)
                }}
                className="w-full rounded-[10px] border border-line bg-surface px-2.5 py-2 text-[16px] font-bold text-ink tabular-nums outline-none transition focus:border-primary focus:ring-2 focus:ring-primary/25"
              />
            </label>
          </div>

          <p className="mt-3 text-[11px] font-semibold text-ink-muted">快捷平移</p>
          <div className="mt-1.5 grid grid-cols-4 gap-1.5">
            {SHIFT_OPTIONS.map((delta) => (
              <button key={delta} type="button" className={chipClass} onClick={() => handleShift(delta)}>
                {delta > 0 ? `+${delta}` : delta} 分
              </button>
            ))}
          </div>

          <button
            type="button"
            onClick={() => {
              setError('')
              setPointTime(target.presetTime)
            }}
            className="mt-2.5 inline-flex items-center gap-1.5 rounded-pill bg-surface-soft px-2.5 py-1 text-[11px] font-semibold text-ink-secondary transition-colors hover:bg-primary-soft hover:text-primary"
          >
            <Clock3 className="h-3 w-3" />
            恢复默认 {target.presetTime}
          </button>
        </>
      )}

      {error && (
        <p role="alert" className="mt-2 text-[11px] font-semibold text-[var(--apple-danger-text)]">
          {error}
        </p>
      )}

      <div className="mt-3 flex items-center justify-end gap-2 border-t border-line pt-2.5">
        <Button size="sm" variant="ghost" onClick={onClose}>
          取消
        </Button>
        <Button size="sm" onClick={handleApply}>
          <Check className="h-3.5 w-3.5" strokeWidth={2.4} />
          应用
        </Button>
      </div>
    </div>
  )

  return typeof document === 'undefined' ? content : createPortal(content, document.body)
}