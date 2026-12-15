import { Button } from '@/components/ui/button'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/overlay'
import { cn } from '@/lib/utils'
import { CATEGORY_META } from './PoiBrowseGrid'
import type { PoiDetail, PoiSummary } from '@/types/ssm'

interface PoiDetailDialogProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  loading: boolean
  poi: PoiDetail | null
  isInWishlist: boolean
  onToggleWishlist: (poi: PoiSummary) => void
}

/** POI 详情与实时可订 SKU 弹窗。 */
export default function PoiDetailDialog({
  open,
  onOpenChange,
  loading,
  poi,
  isInWishlist,
  onToggleWishlist,
}: PoiDetailDialogProps) {
  const handleToggle = () => {
    if (!poi) return
    onToggleWishlist({
      id: poi.id,
      amapPoiId: poi.amapPoiId,
      city: poi.city,
      name: poi.name,
      category: poi.category,
      address: poi.address,
      longitude: poi.longitude,
      latitude: poi.latitude,
      rating: poi.rating,
      openTime: poi.openTime,
      isIndoor: poi.isIndoor,
      suggestedDuration: poi.suggestedDuration,
      refPrice: poi.refPrice,
      tags: poi.tags,
      imageUrl: poi.imageUrl,
      description: poi.description,
      status: poi.status,
    })
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="tj-modal-scroll max-h-[90vh] max-w-xl overflow-y-auto">
        <DialogTitle>{poi?.name || '地点详情'}</DialogTitle>
        <DialogDescription>
          {poi ? `${poi.city} · ${CATEGORY_META[poi.category]?.label} · 开放时间 ${poi.openTime || '全天'}` : '加载中…'}
        </DialogDescription>
        {loading || !poi ? (
          <div className="flex items-center justify-center gap-2 py-10 text-ink-muted">
            <AppIcon name="ri-loader-4-line" size="md" spin className="text-primary" />
            正在查询详情与实时余量…
          </div>
        ) : (
          <div className="mt-4 space-y-4">
            {poi.imageUrl && (
              <img
                src={poi.imageUrl}
                alt={poi.name}
                className="h-44 w-full rounded-[16px] bg-surface-soft object-cover"
              />
            )}
            <p className="text-base leading-relaxed text-ink-secondary">{poi.description || poi.address}</p>
            <div className="rounded-[14px] bg-surface-soft/65 p-3.5 text-xs text-ink-secondary space-y-1">
              <div className="flex items-center gap-1.5">
                <AppIcon name="ri-map-pin-line" size="xs" className="text-primary" />
                <span>地址：{poi.address || '暂无'}</span>
              </div>
              <div className="flex items-center gap-1.5">
                <AppIcon name="ri-compass-3-line" size="xs" className="text-primary" />
                <span>
                  坐标：{poi.longitude ?? '-'}, {poi.latitude ?? '-'} · 建议时长：{poi.suggestedDuration} 分钟 ·{' '}
                  {poi.isIndoor === 1 ? '室内场所（雨天适宜）' : '户外场所'}
                </span>
              </div>
            </div>

            <div>
              <h3 className="mb-2.5 flex items-center gap-1.5 text-sm font-bold text-ink">
                <AppIcon name="ri-ticket-2-line" size="sm" className="text-primary" />
                可预订门票 / 房型
              </h3>
              {poi.skus.length === 0 ? (
                <p className="rounded-[12px] bg-surface-soft/50 px-3.5 py-3 text-sm text-ink-muted">
                  该地点暂无需要提前预订的票种或房型。
                </p>
              ) : (
                <div className="apple-group divide-y divide-line overflow-hidden">
                  {poi.skus.map((sku) => (
                    <div key={sku.id} className="flex items-center justify-between px-4 py-3">
                      <div>
                        <div className="font-semibold text-ink">{sku.skuName}</div>
                        <div className="mt-0.5 text-xs text-ink-muted">
                          {sku.skuType === 'ROOM' ? '酒店房型' : '景点门票'} · 剩余{' '}
                          <strong
                            className={
                              sku.availableStock <= 5
                                ? 'text-[var(--apple-danger-text)]'
                                : 'text-[var(--apple-success-text)]'
                            }
                          >
                            {sku.availableStock}
                          </strong>{' '}
                          / {sku.totalStock}
                        </div>
                      </div>
                      <div className="text-right">
                        <div className="text-lg font-bold text-primary tabular-nums">
                          {Number(sku.price) === 0 ? '免费' : `¥${Number(sku.price).toFixed(0)}`}
                        </div>
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </div>

            <div className="flex justify-end gap-2 border-t border-line pt-3.5">
              <Button
                type="button"
                variant={isInWishlist ? 'primary' : 'secondary'}
                onClick={handleToggle}
                className={cn(isInWishlist && 'bg-apple-pink hover:bg-apple-pink/90')}
              >
                <AppIcon name={isInWishlist ? 'ri-heart-fill' : 'ri-heart-line'} size="sm" />
                {isInWishlist ? '已加入想去清单' : '加入想去清单'}
              </Button>
            </div>
          </div>
        )}
      </DialogContent>
    </Dialog>
  )
}
