import { useEffect, useId, useLayoutEffect, useRef, type MutableRefObject } from 'react'
import { AppIcon } from '@/components/ui/icon'
import { cn } from '@/lib/utils'
import type { MapRouteMode, RouteSegment } from '@/hooks/useAmapDayRoute'

interface MapPanelProps {
  containerRef: MutableRefObject<HTMLDivElement | null>
  mode: MapRouteMode
  onModeChange: (mode: MapRouteMode) => void
  segments: RouteSegment[]
  selectedSegmentIndex: number | null
  onSelectSegment: (index: number | null) => void
  onFitAll: () => void
  onResize: () => void
  onHoverSegmentCard?: (cardId: string | null) => void
  expanded: boolean
  onExpandedChange: (expanded: boolean) => void
  error: string
  city: string
  dayLabel?: string
}

const MODES: Array<{ value: MapRouteMode; label: string; icon: string }> = [
  { value: 'transit', label: '公交', icon: 'ri-bus-line' },
  { value: 'driving', label: '驾车', icon: 'ri-car-line' },
  { value: 'walking', label: '步行', icon: 'ri-walk-line' },
]

const attachMapHost = (slot: HTMLDivElement | null, host: HTMLDivElement | null) => {
  if (!slot || !host) return
  if (host.parentElement === slot) return
  if ('moveBefore' in Element.prototype && typeof (slot as any).moveBefore === 'function') {
    try {
      ;(slot as any).moveBefore(host, null)
      return
    } catch {
      // 跨文档/未挂载节点时平滑回退到 appendChild
    }
  }
  slot.appendChild(host)
}

/** 当日地图：Apple Maps 风格毛玻璃悬浮工具栏 + 分段路线控制 + 原生 <dialog> 大屏无损展开。 */
export default function MapPanel({
  containerRef,
  mode,
  onModeChange,
  segments,
  selectedSegmentIndex,
  onSelectSegment,
  onFitAll,
  onResize,
  onHoverSegmentCard,
  expanded,
  onExpandedChange,
  error,
  city,
  dayLabel,
}: MapPanelProps) {
  const dialogTitleId = useId()
  const dialogRef = useRef<HTMLDialogElement | null>(null)
  const inlineSlotRef = useRef<HTMLDivElement | null>(null)
  const modalSlotRef = useRef<HTMLDivElement | null>(null)
  const mapHostElRef = useRef<HTMLDivElement | null>(null)

  useLayoutEffect(() => {
    if (!mapHostElRef.current) {
      const host = document.createElement('div')
      host.className = 'h-full w-full'
      mapHostElRef.current = host
    }
    containerRef.current = mapHostElRef.current
    attachMapHost(inlineSlotRef.current, mapHostElRef.current)
    return () => {
      if (mapHostElRef.current?.parentElement) {
        mapHostElRef.current.parentElement.removeChild(mapHostElRef.current)
      }
      containerRef.current = null
    }
  }, [containerRef])

  useEffect(() => {
    const dialog = dialogRef.current
    const host = mapHostElRef.current
    if (!dialog || !host) return

    if (expanded) {
      if (!dialog.open && typeof dialog.showModal === 'function') {
        dialog.showModal()
      }
      attachMapHost(modalSlotRef.current, host)
    } else {
      attachMapHost(inlineSlotRef.current, host)
      if (dialog.open && typeof dialog.close === 'function') {
        dialog.close()
      }
    }

    const timer = window.setTimeout(() => {
      onResize()
    }, 60)
    return () => window.clearTimeout(timer)
  }, [expanded, onResize])

  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog || typeof HTMLDialogElement === 'undefined') return
    if ('closedBy' in HTMLDialogElement.prototype) return

    let pressedOutside = false
    const isOutside = (e: PointerEvent) => {
      const rect = dialog.getBoundingClientRect()
      return e.clientX < rect.left || e.clientX > rect.right || e.clientY < rect.top || e.clientY > rect.bottom
    }
    const handlePointerDown = (e: PointerEvent) => {
      pressedOutside = isOutside(e)
    }
    const handlePointerUp = (e: PointerEvent) => {
      if (pressedOutside && isOutside(e) && dialog.open) {
        dialog.close()
      }
      pressedOutside = false
    }
    dialog.addEventListener('pointerdown', handlePointerDown)
    dialog.addEventListener('pointerup', handlePointerUp)
    return () => {
      dialog.removeEventListener('pointerdown', handlePointerDown)
      dialog.removeEventListener('pointerup', handlePointerUp)
    }
  }, [])

  const renderModeSwitcher = () => (
    <div className="inline-flex rounded-[10px] bg-surface-soft/90 p-0.5" role="group" aria-label="交通方式切换">
      {MODES.map((item) => {
        const active = mode === item.value
        return (
          <button
            key={item.value}
            type="button"
            aria-pressed={active}
            onClick={() => onModeChange(item.value)}
            className={cn(
              'apple-press inline-flex items-center gap-1 rounded-[8px] px-2.5 py-1 text-xs font-semibold',
              active ? 'bg-surface text-primary shadow-sm' : 'text-ink-secondary hover:text-ink'
            )}
          >
            <AppIcon name={item.icon} size="xs" />
            {item.label}
          </button>
        )
      })}
    </div>
  )

  const renderTransitLegend = () => {
    if (mode === 'driving') {
      return (
        <div
          className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-[12px] bg-surface-soft/65 px-3 py-1.5 text-[11px] text-ink-secondary"
          aria-label="驾车路线图例"
        >
          <span className="inline-flex items-center gap-1.5">
            <span className="inline-block h-[3px] w-4 rounded-full bg-primary" aria-hidden="true" />
            驾车（至停车场）
          </span>
          <span className="inline-flex items-center gap-1">
            <span
              className="inline-flex h-3.5 w-3.5 items-center justify-center rounded-[4px] bg-primary text-[9px] font-bold text-white"
              aria-hidden="true"
            >
              P
            </span>
            停车点
          </span>
          <span className="inline-flex items-center gap-1.5">
            <span className="inline-block w-4 border-t-2 border-dashed border-ink-muted" aria-hidden="true" />
            停车后步行入园
          </span>
          <span className="text-ink-muted">点击路段看停车场与步行段</span>
        </div>
      )
    }
    if (mode !== 'transit') return null
    return (
      <div
        className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-[12px] bg-surface-soft/65 px-3 py-1.5 text-[11px] text-ink-secondary"
        aria-label="公交路线图例"
      >
        <span className="inline-flex items-center gap-1.5">
          <span className="inline-block h-[3px] w-4 rounded-full bg-primary" aria-hidden="true" />
          地铁（到站）
        </span>
        <span className="inline-flex items-center gap-1.5">
          <span className="inline-block h-[3px] w-4 rounded-full bg-apple-green" aria-hidden="true" />
          公交（到站）
        </span>
        <span className="inline-flex items-center gap-1.5">
          <span className="inline-block w-4 border-t-2 border-dashed border-ink-muted" aria-hidden="true" />
          步行接驳
        </span>
        <span className="inline-flex items-center gap-1 text-ink-muted">
          <span className="inline-block h-2 w-2 rounded-full border-2 border-primary bg-surface" aria-hidden="true" />
          点击路段看上下车站
        </span>
      </div>
    )
  }

  const renderSegmentsList = (maxHeightClass: string) => {
    if (segments.length === 0) return null
    const readyCount = segments.filter((s) => s.durationText !== '规划中...').length
    const allCached = segments.length > 0 && segments.every((s) => s.cached)
    return (
      <div className="apple-group overflow-hidden">
        <div className="flex items-center justify-between gap-2 border-b border-line bg-surface-soft/45 px-3 py-2 text-xs text-ink-muted">
          <span>
            共 {segments.length} 段行程连线
            {readyCount < segments.length
              ? ` · 已规划 ${readyCount}/${segments.length}`
              : allCached
                ? ' · 已缓存秒开'
                : ' · 点击路段单独聚焦'}
          </span>
          {selectedSegmentIndex !== null && (
            <button
              type="button"
              onClick={onFitAll}
              className="inline-flex items-center gap-1 font-semibold text-primary hover:underline"
            >
              <AppIcon name="ri-restart-line" size="xs" />
              恢复全览
            </button>
          )}
        </div>
        <div className={cn('divide-y divide-line overflow-y-auto', maxHeightClass)}>
          {segments.map((segment, index) => {
            const active = selectedSegmentIndex === index
            return (
              <button
                key={`${segment.from}-${segment.to}-${index}`}
                type="button"
                aria-pressed={active}
                onClick={() => onSelectSegment(index)}
                onMouseEnter={() => onHoverSegmentCard?.(segment.toCardId)}
                onMouseLeave={() => onHoverSegmentCard?.(null)}
                className={cn(
                  'flex w-full items-start gap-2.5 px-3 py-2.5 text-left transition-colors',
                  active ? 'bg-primary-soft' : 'hover:bg-surface-soft/55'
                )}
              >
                <span
                  className={cn(
                    'mt-0.5 flex h-5 w-5 flex-shrink-0 items-center justify-center rounded-full text-[11px] font-bold tabular-nums',
                    active ? 'bg-primary text-white' : 'bg-surface-soft text-ink-secondary'
                  )}
                >
                  {index + 1}
                </span>
                <span className="min-w-0 flex-1">
                  <span className="block truncate text-sm font-semibold text-ink">
                    {segment.from} → {segment.to}
                  </span>
                  <span className="mt-0.5 block text-xs text-ink-muted">
                    <span className={cn('font-semibold', active ? 'text-primary' : 'text-ink-secondary')}>
                      {segment.durationText}
                    </span>
                    {segment.stepsText ? ` · ${segment.stepsText}` : ''}
                  </span>
                </span>
              </button>
            )
          })}
        </div>
      </div>
    )
  }

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="flex items-center gap-1.5 text-base font-bold text-ink">
          <AppIcon name="ri-map-pin-range-fill" size="md" className="text-primary" />
          当日路线
          {city ? <span className="font-normal text-ink-muted">· {city}</span> : null}
        </p>
        {renderModeSwitcher()}
      </div>

      <div className="relative overflow-hidden rounded-[16px] border border-line bg-surface-soft">
        <div ref={inlineSlotRef} className="h-[420px] w-full xl:h-[460px]" />

        {/* Apple Maps 悬浮毛玻璃工具栏 */}
        {!expanded && (
          <div className="pointer-events-auto absolute right-3 top-3 z-10 flex items-center gap-1.5">
            <button
              type="button"
              onClick={onFitAll}
              title="重置视角查看当天全部点位"
              aria-label="重置地图全览"
              className="apple-glass apple-press inline-flex items-center gap-1 rounded-pill border border-[var(--apple-glass-border)] px-3 py-1.5 text-xs font-semibold text-ink shadow-md hover:text-primary"
            >
              <AppIcon name="ri-focus-3-line" size="xs" />
              全览
            </button>
            <button
              type="button"
              onClick={() => onExpandedChange(true)}
              title="展开大屏交互地图"
              aria-label="展开大屏地图"
              className="apple-glass apple-press inline-flex items-center gap-1 rounded-pill border border-[var(--apple-glass-border)] px-3 py-1.5 text-xs font-semibold text-ink shadow-md hover:text-primary"
            >
              <AppIcon name="ri-fullscreen-line" size="xs" />
              放大
            </button>
          </div>
        )}

        {error && !expanded && (
          <div className="apple-glass-strong absolute inset-0 flex items-center justify-center p-4 text-center text-md font-medium text-[var(--apple-warning-text)]">
            {error}
          </div>
        )}
      </div>

      {renderTransitLegend()}

      {renderSegmentsList('max-h-52')}

      {/* 原生模态 <dialog> 大屏地图 */}
      <dialog
        ref={dialogRef}
        aria-labelledby={dialogTitleId}
        {...({ closedby: 'any' } as Record<string, string>)}
        onClose={() => {
          if (expanded) onExpandedChange(false)
        }}
        className="tj-map-dialog"
      >
        <div className="apple-glass flex flex-wrap items-center justify-between gap-2 border-b border-line px-5 py-3">
          <div className="flex items-center gap-2">
            <AppIcon name="ri-map-pin-range-fill" size="lg" className="text-primary" />
            <h1 id={dialogTitleId} className="text-lg font-bold text-ink">
              {dayLabel ? `${dayLabel} · ` : ''}当日路线大图{city ? `（${city}）` : ''}
            </h1>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            {renderModeSwitcher()}
            <button
              type="button"
              onClick={onFitAll}
              className="apple-press inline-flex items-center gap-1 rounded-pill bg-surface-soft px-3 py-1.5 text-xs font-semibold text-ink-secondary hover:text-primary"
            >
              <AppIcon name="ri-focus-3-line" size="xs" />
              全览
            </button>
            <button
              type="button"
              onClick={() => onExpandedChange(false)}
              aria-label="关闭大屏地图"
              className="apple-press inline-flex items-center gap-1 rounded-pill bg-surface-soft px-3 py-1.5 text-xs font-semibold text-ink-secondary hover:text-ink"
            >
              <AppIcon name="ri-close-line" size="sm" />
              关闭
            </button>
          </div>
        </div>

        <div className="grid min-h-0 flex-1 grid-cols-1 lg:grid-cols-[minmax(0,1fr)_340px]">
          <div className="relative min-h-[360px] bg-surface-soft">
            <div ref={modalSlotRef} className="h-full w-full" />
            {error && expanded && (
              <div className="apple-glass-strong absolute inset-0 flex items-center justify-center p-4 text-center text-md font-medium text-[var(--apple-warning-text)]">
                {error}
              </div>
            )}
          </div>
          <div className="flex min-h-0 flex-col border-t border-line bg-surface p-3.5 lg:border-l lg:border-t-0">
            <p className="mb-2 text-xs font-medium text-ink-muted">
              点击路段高亮轨迹；点击地图标记可跳转对应行程卡片
            </p>
            <div className="mb-2.5">{renderTransitLegend()}</div>
            <div className="min-h-0 flex-1 overflow-y-auto">{renderSegmentsList('max-h-none')}</div>
          </div>
        </div>
      </dialog>
    </div>
  )
}
