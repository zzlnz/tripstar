import { useMemo } from 'react'
import {
  ArrowRight,
  BedDouble,
  Calendar,
  Compass,
  Heart,
  MapPinned,
  Route,
  ShieldCheck,
  Tag,
  TrainFront,
  Wallet,
} from 'lucide-react'
import type { CityStay } from '@/types/trip'

export interface PlanDraftPreview {
  cities: CityStay[]
  startDate: string
  budget: string
  transportation: string
  accommodation: string
  preferences: string[]
  mustSee: string[]
  freeText: string
}

interface PlanPreviewCardProps {
  preview: PlanDraftPreview
}

const computeEndDate = (startDate: string, totalDays: number): string => {
  if (!startDate || totalDays <= 0) return ''
  const match = startDate.match(/^(\d{4})-(\d{2})-(\d{2})$/)
  if (!match) return ''
  const parsed = new Date(Number(match[1]), Number(match[2]) - 1, Number(match[3]))
  if (Number.isNaN(parsed.getTime())) return ''
  parsed.setDate(parsed.getDate() + Math.max(0, totalDays - 1))
  const yyyy = parsed.getFullYear()
  const mm = String(parsed.getMonth() + 1).padStart(2, '0')
  const dd = String(parsed.getDate()).padStart(2, '0')
  return `${yyyy}-${mm}-${dd}`
}

/** 右侧悬浮毛玻璃旅程通行证预览卡：实时汇总当前规划参数，生成启动后无缝切换为实时进度卡。 */
export default function PlanPreviewCard({ preview }: PlanPreviewCardProps) {
  const filledCities = useMemo(
    () => preview.cities.filter((item) => item.city.trim()),
    [preview.cities]
  )
  const totalDays = filledCities.reduce((sum, item) => sum + Math.max(1, Number(item.days) || 1), 0)
  const endDate = useMemo(
    () => computeEndDate(preview.startDate, totalDays || 2),
    [preview.startDate, totalDays]
  )
  const budgetNumber = Number(preview.budget)

  return (
    <div className="apple-glass-card overflow-hidden">
      {/* 顶部旅程通行证头 */}
      <div className="relative border-b border-line bg-gradient-to-br from-primary/[0.09] via-primary/[0.03] to-transparent px-6 pb-5 pt-5">
        <div className="flex items-center justify-between gap-2">
          <span className="inline-flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-[0.06em] text-primary">
            <Compass className="h-3.5 w-3.5" strokeWidth={2.2} />
            旅程实时预览
          </span>
          {totalDays > 0 && (
            <span className="rounded-pill bg-primary-soft px-2.5 py-0.5 text-[12px] font-semibold text-primary tabular-nums">
              {totalDays} 天{filledCities.length > 1 ? ` · ${filledCities.length} 城` : ''}
            </span>
          )}
        </div>

        <div className="mt-3.5">
          {filledCities.length > 0 ? (
            <div className="flex flex-wrap items-baseline gap-x-2 gap-y-1 text-[24px] font-bold leading-tight tracking-[-0.03em] text-ink">
              {filledCities.map((c, idx) => (
                <span key={`${c.city}-${idx}`} className="inline-flex items-baseline gap-1.5">
                  {idx > 0 && (
                    <ArrowRight className="h-4 w-4 self-center text-ink-muted" strokeWidth={2} />
                  )}
                  <span>{c.city.trim()}</span>
                  <span className="text-[13px] font-medium text-ink-muted tabular-nums">
                    {c.days}天
                  </span>
                </span>
              ))}
            </div>
          ) : (
            <p className="text-[22px] font-semibold tracking-[-0.025em] text-ink-muted">
              等待选择目的地…
            </p>
          )}
        </div>

        <p className="mt-2 inline-flex items-center gap-1.5 text-[12px] font-medium text-ink-secondary tabular-nums">
          <Calendar className="h-3.5 w-3.5 text-ink-muted" strokeWidth={1.9} />
          {preview.startDate
            ? endDate && totalDays > 0
              ? `${preview.startDate} 出发 — ${endDate} 返程`
              : `${preview.startDate} 出发`
            : '请选择出发日期'}
        </p>
      </div>

      {/* Inset Grouped 键值摘要 */}
      <div className="divide-y divide-line px-6">
        <div className="flex items-center justify-between py-3.5 text-[13px]">
          <span className="inline-flex items-center gap-2 text-ink-secondary">
            <Wallet className="h-4 w-4 text-primary" strokeWidth={1.85} />
            目标预算
          </span>
          <span className="font-semibold text-ink tabular-nums">
            {budgetNumber > 0 ? `¥${budgetNumber.toLocaleString()}` : '不限预算'}
          </span>
        </div>

        <div className="flex items-center justify-between py-3.5 text-[13px]">
          <span className="inline-flex items-center gap-2 text-ink-secondary">
            <TrainFront className="h-4 w-4 text-primary" strokeWidth={1.85} />
            市内交通
          </span>
          <span className="font-semibold text-ink">{preview.transportation || '公共交通'}</span>
        </div>

        <div className="flex items-center justify-between py-3.5 text-[13px]">
          <span className="inline-flex items-center gap-2 text-ink-secondary">
            <BedDouble className="h-4 w-4 text-primary" strokeWidth={1.85} />
            住宿档次
          </span>
          <span className="font-semibold text-ink">{preview.accommodation || '中端舒适'}</span>
        </div>

        {preview.preferences.length > 0 && (
          <div className="py-3.5">
            <p className="mb-2 flex items-center gap-1.5 text-[11px] font-semibold text-ink-muted">
              <Tag className="h-3.5 w-3.5" strokeWidth={1.9} />
              兴趣偏好
            </p>
            <div className="flex flex-wrap gap-1.5">
              {preview.preferences.map((pref) => (
                <span
                  key={pref}
                  className="rounded-pill bg-surface-soft px-2.5 py-0.5 text-[12px] font-medium text-ink-secondary"
                >
                  {pref}
                </span>
              ))}
            </div>
          </div>
        )}

        {preview.mustSee.length > 0 && (
          <div className="py-3.5">
            <p className="mb-2 flex items-center gap-1.5 text-[11px] font-semibold text-apple-pink">
              <Heart className="h-3.5 w-3.5" strokeWidth={2} fill="currentColor" />
              必去地点（{preview.mustSee.length}）
            </p>
            <div className="flex flex-wrap gap-1.5">
              {preview.mustSee.slice(0, 8).map((name) => (
                <span
                  key={name}
                  className="rounded-pill bg-[var(--apple-orange-soft)] px-2.5 py-0.5 text-[12px] font-medium text-[var(--apple-warning-text)]"
                >
                  {name}
                </span>
              ))}
              {preview.mustSee.length > 8 && (
                <span className="self-center text-[12px] text-ink-muted">
                  +{preview.mustSee.length - 8} 处
                </span>
              )}
            </div>
          </div>
        )}
      </div>

      {/* 底部智能引擎保障 */}
      <div className="border-t border-line bg-surface-soft/45 px-6 py-4">
        <p className="mb-2.5 text-[11px] font-semibold uppercase tracking-[0.04em] text-ink-muted">
          智能编排保障
        </p>
        <ul className="space-y-2.5 text-[12px] leading-relaxed text-ink-secondary">
          <li className="flex items-start gap-2.5">
            <MapPinned className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" strokeWidth={2} />
            <span>严选高评分景点、地道餐馆与口碑连锁酒店，自动核验开放时间与门票</span>
          </li>
          <li className="flex items-start gap-2.5">
            <Route className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" strokeWidth={2} />
            <span>按地理片区编排顺路动线，计算高德真实站间通勤与天气建议</span>
          </li>
          <li className="flex items-start gap-2.5">
            <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" strokeWidth={2} />
            <span>生成五维质量体检报告，支持地图双向定位、拖拽重排与一键预订</span>
          </li>
        </ul>
      </div>
    </div>
  )
}
