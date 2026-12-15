import { useCallback, useEffect, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/overlay'
import { fetchTripAlternatives } from '@/lib/api'
import { cn } from '@/lib/utils'
import type { AlternativeOption, AlternativeResponse, TripPlan } from '@/types/trip'

export interface AlternativeTarget {
  dayIndex: number
  targetType: 'attraction' | 'meal' | 'hotel'
  itemIndex?: number
  mealType?: string
  currentName: string
}

interface AlternativePickerModalProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  plan: TripPlan
  target: AlternativeTarget | null
  submitting: boolean
  onConfirm: (option: AlternativeOption, options: { applyAllCityDays: boolean }) => Promise<void>
}

const TYPE_BADGE: Record<'attraction' | 'meal' | 'hotel', string> = {
  attraction: '更换景点',
  meal: '更换餐厅',
  hotel: '更换酒店',
}

export default function AlternativePickerModal({
  open,
  onOpenChange,
  plan,
  target,
  submitting,
  onConfirm,
}: AlternativePickerModalProps) {
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [direction, setDirection] = useState('')
  const [response, setResponse] = useState<AlternativeResponse | null>(null)
  const [applyAllCityDays, setApplyAllCityDays] = useState(true)

  const loadDirection = useCallback(
    async (nextDir?: string) => {
      if (!target) return
      setLoading(true)
      setError('')
      try {
        const res = await fetchTripAlternatives({
          plan,
          day_index: target.dayIndex,
          target_type: target.targetType,
          item_index: target.itemIndex,
          meal_type: target.mealType,
          direction: nextDir,
        })
        setResponse(res)
        setDirection(res.direction)
      } catch (err: any) {
        const msg = err?.message || '获取替换推荐失败'
        setError(msg)
        toast.error(msg)
      } finally {
        setLoading(false)
      }
    },
    [plan, target]
  )

  useEffect(() => {
    if (!open || !target) return
    setResponse(null)
    setDirection('')
    setApplyAllCityDays(true)
    void loadDirection(undefined)
  }, [open, target, loadDirection])

  const renderPriceTag = (opt: AlternativeOption) => {
    if (opt.estimated_price === 0) {
      return <Badge tone="success">免费开放</Badge>
    }
    if (opt.estimated_price != null && opt.estimated_price > 0) {
      const unit = target?.targetType === 'hotel' ? '/晚' : target?.targetType === 'meal' ? '/人' : ''
      return <Badge tone="neutral" className="tabular-nums">约 ¥{opt.estimated_price}{unit}</Badge>
    }
    return <Badge tone="neutral">价格以现场为准</Badge>
  }

  const renderDeltaTag = (opt: AlternativeOption) => {
    if (opt.price_delta == null || opt.price_delta === 0) return null
    if (opt.price_delta < 0) {
      return (
        <span className="rounded-pill bg-[var(--apple-green-soft)] px-2 py-0.5 text-[11px] font-bold text-[var(--apple-success-text)] tabular-nums">
          省 ¥{Math.abs(opt.price_delta)}
        </span>
      )
    }
    return (
      <span className="rounded-pill bg-[var(--apple-orange-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--apple-warning-text)] tabular-nums">
        +¥{opt.price_delta}
      </span>
    )
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-h-[86vh] max-w-2xl overflow-hidden p-0">
        <div className="border-b border-line bg-surface-soft/55 px-6 py-4">
          <div className="flex flex-wrap items-center gap-2 pr-8">
            {target && <Badge tone="primary">{TYPE_BADGE[target.targetType]}</Badge>}
            <DialogTitle className="pr-0 text-lg font-bold text-ink">
              为第 {(target?.dayIndex ?? 0) + 1} 天挑选替换方案
            </DialogTitle>
          </div>
          <DialogDescription className="mt-1 text-xs text-ink-muted">
            当前安排：<strong className="text-ink-secondary">{target?.currentName || '未命名'}</strong> · 可按不同动机切换推荐方向
          </DialogDescription>

          {response && response.directions.length > 0 && (
            <div className="mt-3 flex flex-wrap gap-1.5">
              {response.directions.map((dir) => {
                const active = direction === dir.key
                return (
                  <button
                    key={dir.key}
                    type="button"
                    disabled={loading || submitting}
                    onClick={() => void loadDirection(dir.key)}
                    title={dir.description}
                    className={cn(
                      'apple-press rounded-pill px-3 py-1 text-xs font-semibold',
                      active
                        ? 'bg-primary text-white shadow-sm'
                        : 'bg-surface text-ink-secondary shadow-sm hover:text-primary'
                    )}
                  >
                    {dir.label}
                  </button>
                )
              })}
            </div>
          )}
        </div>

        <div className="max-h-[56vh] space-y-2.5 overflow-y-auto px-6 py-4">
          {target?.targetType === 'hotel' && (
            <label className="flex cursor-pointer items-center gap-2 rounded-[12px] bg-primary/10 px-3.5 py-2.5 text-xs font-semibold text-ink-secondary">
              <input
                type="checkbox"
                checked={applyAllCityDays}
                onChange={(e) => setApplyAllCityDays(e.target.checked)}
                className="h-4 w-4 accent-primary"
              />
              同步替换该城市全部连续入住日酒店（推荐，避免频繁换酒店折腾）
            </label>
          )}

          {loading ? (
            <div className="flex flex-col items-center justify-center gap-2.5 py-12 text-sm text-ink-muted">
              <AppIcon name="ri-loader-4-line" size="xl" spin className="text-primary" />
              正在为你筛选真实可替换地点并核算距离与价差…
            </div>
          ) : error ? (
            <div className="flex flex-col items-center gap-2.5 rounded-[14px] bg-[var(--apple-red-soft)] p-5 text-center text-sm text-[var(--apple-danger-text)]">
              <p>{error}</p>
              <Button size="sm" variant="secondary" onClick={() => void loadDirection(direction || undefined)}>
                <AppIcon name="ri-refresh-line" size="xs" /> 重试推荐
              </Button>
            </div>
          ) : response && response.options.length > 0 ? (
            response.options.map((opt) => (
              <div
                key={opt.name}
                className="apple-group flex flex-col gap-3 p-3.5 transition hover:border-primary/40 sm:flex-row sm:items-center"
              >
                {opt.image_url ? (
                  <img
                    src={opt.image_url}
                    alt={opt.name}
                    className="h-16 w-22 flex-shrink-0 rounded-[10px] object-cover"
                    loading="lazy"
                  />
                ) : null}
                <div className="min-w-0 flex-1 space-y-1">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <h4 className="text-md font-bold text-ink">{opt.name}</h4>
                    {opt.chain_brand ? (
                      <span className="inline-flex items-center gap-0.5 rounded-pill bg-[var(--apple-green-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--apple-success-text)]">
                        <AppIcon name="ri-shield-check-fill" size="xs" />
                        {opt.chain_brand}
                      </span>
                    ) : (
                      <Badge tone="neutral" className="text-[11px]">{opt.category}</Badge>
                    )}
                    {opt.rating && (
                      <span className="inline-flex items-center gap-0.5 text-xs font-bold text-[var(--apple-warning-text)]">
                        <AppIcon name="ri-star-fill" size="xs" />
                        {opt.rating}
                      </span>
                    )}
                    {renderPriceTag(opt)}
                    {renderDeltaTag(opt)}
                  </div>
                  <p className="inline-flex items-center gap-1 text-xs font-medium text-primary">
                    <AppIcon name="ri-sparkling-2-line" size="xs" />
                    {opt.reason}
                  </p>
                  <div className="flex flex-wrap items-center gap-2 text-xs text-ink-muted">
                    {opt.distance_text && (
                      <span className="inline-flex items-center gap-0.5">
                        <AppIcon name="ri-map-pin-line" size="xs" />
                        {opt.distance_text}
                      </span>
                    )}
                    {opt.address && <span className="truncate">· {opt.address}</span>}
                  </div>
                </div>
                <Button
                  size="sm"
                  disabled={submitting}
                  onClick={() => void onConfirm(opt, { applyAllCityDays })}
                  className="flex-shrink-0"
                >
                  <AppIcon name={submitting ? 'ri-loader-4-line' : 'ri-check-line'} size="xs" spin={submitting} />
                  选这个替换
                </Button>
              </div>
            ))
          ) : (
            <div className="rounded-[14px] border border-dashed border-line bg-surface-soft/50 py-10 text-center text-sm text-ink-muted">
              当前方向暂无更多候选，可以切换上方其他推荐方向试试。
            </div>
          )}
        </div>
      </DialogContent>
    </Dialog>
  )
}
