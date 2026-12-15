import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { CardGridSkeleton } from '@/components/ui/skeleton'
import { cn } from '@/lib/utils'
import type { PoiCategory, PoiSummary } from '@/types/ssm'

export const CATEGORY_META: Record<PoiCategory, { label: string; icon: React.ReactNode }> = {
  ATTRACTION: { label: '景点', icon: <AppIcon name="ri-ancient-pavilion-line" size="xs" /> },
  HOTEL: { label: '酒店', icon: <AppIcon name="ri-hotel-bed-line" size="xs" /> },
  RESTAURANT: { label: '餐饮', icon: <AppIcon name="ri-restaurant-line" size="xs" /> },
}

interface PoiBrowseGridProps {
  items: PoiSummary[]
  loading: boolean
  isInWishlist: (id: number | string) => boolean
  onToggleWishlist: (poi: PoiSummary) => void
  onOpenDetail: (id: number | string) => void
  onResetFilters: () => void
}

/** 探索页画廊网格：16:10 大圆角实景图 + 毛玻璃评分角标 + 严谨无造假票价展示 + 想去收藏操作。 */
export default function PoiBrowseGrid({
  items,
  loading,
  isInWishlist,
  onToggleWishlist,
  onOpenDetail,
  onResetFilters,
}: PoiBrowseGridProps) {
  if (loading) {
    return <CardGridSkeleton count={6} columns={3} />
  }

  if (items.length === 0) {
    return (
      <div className="apple-card p-12 text-center">
        <span className="mx-auto mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-surface-soft text-ink-muted">
          <AppIcon name="ri-compass-3-line" size="xl" />
        </span>
        <p className="text-xl font-bold text-ink">没有找到符合条件的地点</p>
        <p className="mt-1.5 text-sm text-ink-secondary">
          可以尝试更换关键词、放宽分类或室内筛选，或在上方输入任意全国城市名实时检索实景点位。
        </p>
        <Button type="button" variant="secondary" className="mt-5" onClick={onResetFilters}>
          <AppIcon name="ri-refresh-line" size="sm" />
          重置筛选条件
        </Button>
      </div>
    )
  }

  return (
    <div className="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3">
      {items.map((poi) => {
        const meta = CATEGORY_META[poi.category] || CATEGORY_META.ATTRACTION
        const wished = isInWishlist(poi.id)
        return (
          <article
            key={poi.id}
            className="apple-card group flex flex-col justify-between overflow-hidden transition-all duration-200 ease-apple hover:-translate-y-0.5 hover:border-primary/35 hover:shadow-md"
          >
            <div className="relative h-44 w-full overflow-hidden bg-surface-soft">
              {poi.imageUrl ? (
                <img
                  src={poi.imageUrl}
                  alt={poi.name}
                  loading="lazy"
                  className="h-full w-full rounded-none object-cover transition-transform duration-500 ease-apple group-hover:scale-105"
                />
              ) : (
                <div className="flex h-full w-full flex-col items-center justify-center gap-1.5 bg-gradient-to-br from-primary-soft via-surface-soft to-surface text-primary/60">
                  <AppIcon
                    name={
                      poi.category === 'HOTEL'
                        ? 'ri-hotel-bed-line'
                        : poi.category === 'RESTAURANT'
                          ? 'ri-restaurant-line'
                          : 'ri-landscape-line'
                    }
                    size="2xl"
                  />
                  <span className="text-xs font-medium text-ink-muted">{poi.city} · {meta.label}</span>
                </div>
              )}
              <div className="absolute right-3 top-3 flex items-center gap-1.5">
                {poi.isIndoor === 1 && (
                  <span className="apple-glass rounded-pill px-2.5 py-0.5 text-[11px] font-semibold text-ink shadow-sm">
                    室内
                  </span>
                )}
                <span className="apple-glass inline-flex items-center gap-0.5 rounded-pill px-2.5 py-0.5 text-xs font-bold text-ink shadow-sm tabular-nums">
                  <AppIcon name="ri-star-fill" size="xs" className="text-apple-orange" />
                  {Number(poi.rating ?? 4.5).toFixed(1)}
                </span>
              </div>
            </div>

            <div className="flex flex-1 flex-col justify-between p-4">
              <div>
                <div className="flex items-start justify-between gap-2">
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <Badge tone="primary" className="text-xs">
                        {meta.icon} {meta.label}
                      </Badge>
                      <Badge tone="neutral" className="text-xs">{poi.city}</Badge>
                    </div>
                    <h2 className="mt-2 truncate text-lg font-bold text-ink">{poi.name}</h2>
                  </div>
                </div>

                <p className="mt-1.5 flex items-center gap-1 text-xs text-ink-muted">
                  <AppIcon name="ri-map-pin-line" size="xs" className="shrink-0" />
                  <span className="truncate">{poi.address || '暂无详细地址'}</span>
                </p>
                <p className="mt-2 line-clamp-2 text-sm leading-relaxed text-ink-secondary">
                  {poi.description || '优质精选旅游点位。'}
                </p>
              </div>

              <div className="mt-4 flex items-center justify-between gap-2 border-t border-line pt-3.5">
                <div>
                  {(() => {
                    const resolvedPrice = poi.minPrice ?? poi.refPrice
                    if (resolvedPrice == null) return null
                    const priceNum = Number(resolvedPrice)
                    if (!Number.isFinite(priceNum) || priceNum < 0) return null
                    return (
                      <div className="text-md font-bold text-primary tabular-nums">
                        {priceNum === 0
                          ? '免费开放'
                          : poi.skuCount && poi.skuCount > 0
                            ? `¥${priceNum.toFixed(0)} 起`
                            : `¥${priceNum.toFixed(0)}`}
                      </div>
                    )
                  })()}
                  <div className="text-xs text-ink-muted">
                    {poi.skuCount && poi.skuCount > 0
                      ? `${poi.skuCount} 个可订项 · 余量 ${poi.totalAvailableStock ?? 0}`
                      : `开放：${poi.openTime || '09:00-18:00'}`}
                  </div>
                </div>
                <div className="flex items-center gap-1.5">
                  <Button
                    size="sm"
                    variant={wished ? 'primary' : 'secondary'}
                    onClick={() => onToggleWishlist(poi)}
                    title="加入想去清单，随时一键排入行程"
                    className={cn(wished && 'bg-apple-pink hover:bg-apple-pink/90')}
                  >
                    <AppIcon name={wished ? 'ri-heart-fill' : 'ri-heart-line'} size="xs" />
                    {wished ? '已想去' : '想去'}
                  </Button>
                  <Button size="sm" variant="soft" onClick={() => onOpenDetail(poi.id)}>
                    <AppIcon name="ri-eye-line" size="xs" /> 详情
                  </Button>
                </div>
              </div>
            </div>
          </article>
        )
      })}
    </div>
  )
}
