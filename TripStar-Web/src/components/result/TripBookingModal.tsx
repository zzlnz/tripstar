import { useEffect, useMemo, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Badge, Input, Label } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/overlay'
import { useAuth } from '@/lib/auth'
import { createBookingOrderApi, previewBookingFromPlanApi } from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import type { BookingPreviewItem } from '@/types/ssm'
import type { TripPlan } from '@/types/trip'

interface TripBookingModalProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  tripPlanId?: number | string | null
  plan: TripPlan | null
  targetBudget?: number | null
}

interface EditableBookingItem extends BookingPreviewItem {
  quantity: number
  checked: boolean
}

export default function TripBookingModal({
  open,
  onOpenChange,
  tripPlanId,
  plan,
  targetBudget,
}: TripBookingModalProps) {
  const navigate = useNavigate()
  const { user, isAuthenticated } = useAuth()

  const [loading, setLoading] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [tripTitle, setTripTitle] = useState('')
  const [items, setItems] = useState<EditableBookingItem[]>([])
  const [unmatched, setUnmatched] = useState<string[]>([])
  const [contactName, setContactName] = useState('')
  const [contactPhone, setContactPhone] = useState('')
  const [idempotencyKey, setIdempotencyKey] = useState('')

  useEffect(() => {
    if (!open || !plan) return
    if (!isAuthenticated) {
      toast.info('预订订单需先登录，正在跳转登录页')
      onOpenChange(false)
      navigate('/login', { state: { from: window.location.pathname + window.location.search } })
      return
    }
    setContactName(user?.nickname || user?.username || '演示游客')
    setContactPhone(user?.phone || '13800138000')
    setIdempotencyKey(`ORD-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`)

    setLoading(true)
    previewBookingFromPlanApi({
      tripPlanId: tripPlanId ?? null,
      plan,
      targetBudget: targetBudget ?? null,
    })
      .then((res) => {
        setTripTitle(res.tripTitle || plan.title || `${plan.city}行程`)
        setItems(
          res.items.map((it) => ({
            ...it,
            quantity: Math.max(1, it.suggestedQuantity || 1),
            checked: it.selected && it.availableStock > 0,
          }))
        )
        setUnmatched(res.unmatchedItems || [])
      })
      .catch((err) => {
        toast.error(err?.message || '生成预订清单失败')
        onOpenChange(false)
      })
      .finally(() => setLoading(false))
  }, [isAuthenticated, navigate, onOpenChange, open, plan, targetBudget, tripPlanId, user])

  const selectedItems = useMemo(() => items.filter((it) => it.checked && it.quantity > 0), [items])
  const totalAmount = useMemo(
    () => selectedItems.reduce((sum, it) => sum + Number(it.unitPrice) * it.quantity, 0),
    [selectedItems]
  )

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (selectedItems.length === 0) {
      toast.error('请至少勾选一项门票或酒店房型')
      return
    }
    if (!contactName.trim() || !contactPhone.trim()) {
      toast.error('请填写联系人姓名与手机号')
      return
    }
    setSubmitting(true)
    try {
      const order = await createBookingOrderApi({
        tripPlanId: tripPlanId ?? null,
        tripTitle,
        idempotencyKey,
        contactName: contactName.trim(),
        contactPhone: contactPhone.trim(),
        items: selectedItems.map((it) => ({
          skuId: it.skuId,
          useDate: it.useDate,
          quantity: it.quantity,
        })),
      })
      toast.success(`下单成功！订单号 ${order.orderNo}，已通过乐观锁锁定库存`)
      onOpenChange(false)
      navigate('/orders')
    } catch (err: any) {
      toast.error(err?.message || '下单失败')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="tj-modal-scroll max-h-[90vh] max-w-2xl overflow-y-auto">
        <DialogTitle className="flex items-center gap-2">
          <AppIcon name="ri-bill-fill" size="lg" className="text-primary" />
          一键预订本行程
        </DialogTitle>
        <DialogDescription>
          自动匹配行程中的景点门票与酒店房型，确认数量与联系人即可锁定库存下单。
        </DialogDescription>

        {loading ? (
          <div className="flex items-center justify-center gap-2 py-12 text-ink-muted">
            <AppIcon name="ri-loader-4-line" size="md" spin className="text-primary" />
            正在匹配本地 POI 门票与房型实时库存…
          </div>
        ) : (
          <form onSubmit={handleSubmit} className="mt-4 space-y-4">
            <div className="space-y-2.5">
              {items.length === 0 ? (
                <div className="rounded-[14px] bg-[var(--apple-orange-soft)] p-4 text-sm text-[var(--apple-warning-text)]">
                  当前行程中的点位尚未在本地 POI 库存表建档，请先在「探索与 POI」同步该城市或添加 SKU。
                </div>
              ) : (
                items.map((it, idx) => (
                  <div
                    key={`${it.skuId}-${it.useDate}-${idx}`}
                    className={cn(
                      'flex flex-wrap items-center justify-between gap-3 rounded-[14px] border p-3.5 transition',
                      it.checked
                        ? 'border-primary/45 bg-primary/10'
                        : 'border-line bg-surface-soft/45 opacity-70'
                    )}
                  >
                    <label className="flex flex-1 cursor-pointer items-start gap-2.5">
                      <input
                        type="checkbox"
                        checked={it.checked}
                        disabled={it.availableStock <= 0}
                        onChange={(e) =>
                          setItems((prev) => prev.map((row, i) => (i === idx ? { ...row, checked: e.target.checked } : row)))
                        }
                        className="mt-1 h-4 w-4 accent-primary"
                      />
                      <div>
                        <div className="flex flex-wrap items-center gap-1.5">
                          {it.skuType === 'ROOM' ? (
                            <Badge tone="accent">
                              <AppIcon name="ri-hotel-bed-line" size="xs" /> 酒店房型
                            </Badge>
                          ) : (
                            <Badge tone="primary">
                              <AppIcon name="ri-ticket-2-line" size="xs" /> 景点门票
                            </Badge>
                          )}
                          <span className="font-semibold text-ink">{it.poiName}</span>
                          <span className="text-xs text-ink-muted">第 {it.dayIndex + 1} 天 · {it.useDate}</span>
                        </div>
                        <div className="mt-1 text-xs text-ink-secondary">
                          {it.skuName} · 单价 <strong className="tabular-nums">¥{Number(it.unitPrice).toFixed(0)}</strong> · 实时余量{' '}
                          <strong
                            className={
                              it.availableStock <= 5
                                ? 'text-[var(--apple-danger-text)]'
                                : 'text-[var(--apple-success-text)]'
                            }
                          >
                            {it.availableStock}
                          </strong>
                        </div>
                      </div>
                    </label>

                    <div className="flex items-center gap-2">
                      <Label htmlFor={`qty-${idx}`} className="mb-0 text-xs">数量</Label>
                      <Input
                        id={`qty-${idx}`}
                        type="number"
                        min={1}
                        max={Math.max(1, it.availableStock)}
                        value={it.quantity}
                        disabled={!it.checked}
                        onChange={(e) =>
                          setItems((prev) =>
                            prev.map((row, i) =>
                              i === idx ? { ...row, quantity: Math.max(1, Number(e.target.value) || 1) } : row
                            )
                          )
                        }
                        className="h-8 w-16 text-center tabular-nums"
                      />
                      <div className="w-16 text-right text-sm font-bold text-primary tabular-nums">
                        ¥{(Number(it.unitPrice) * it.quantity).toFixed(0)}
                      </div>
                    </div>
                  </div>
                ))
              )}
            </div>

            {unmatched.length > 0 && (
              <div className="flex items-start gap-2 rounded-[12px] bg-surface-soft/65 p-3 text-xs text-ink-muted">
                <AppIcon name="ri-information-line" size="sm" className="mt-0.5 shrink-0" />
                <div>以下点位暂无需提前购票或未关联本地 SKU（已跳过）：{unmatched.join('、')}</div>
              </div>
            )}

            <div className="grid grid-cols-2 gap-3 rounded-[14px] bg-surface-soft/55 p-3.5">
              <div>
                <Label htmlFor="book-name">联系人姓名 *</Label>
                <Input
                  id="book-name"
                  required
                  value={contactName}
                  onChange={(e) => setContactName(e.target.value)}
                  autoComplete="name"
                />
              </div>
              <div>
                <Label htmlFor="book-phone">联系电话 *</Label>
                <Input
                  id="book-phone"
                  type="tel"
                  inputMode="numeric"
                  required
                  value={contactPhone}
                  onChange={(e) => setContactPhone(e.target.value)}
                  autoComplete="tel"
                />
              </div>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-3 border-t border-line pt-4">
              <div>
                <div className="text-sm text-ink-secondary">
                  已选 <strong>{selectedItems.length}</strong> 项，应付总额：
                  <span className="ml-1 text-xl font-bold text-primary tabular-nums">¥{totalAmount.toFixed(2)}</span>
                </div>
                {targetBudget && targetBudget > 0 && (
                  <div className="text-xs text-ink-muted">
                    {totalAmount <= targetBudget
                      ? `符合预算目标（预算 ¥${targetBudget}）`
                      : `注意：超出目标预算 ¥${(totalAmount - targetBudget).toFixed(0)}`}
                  </div>
                )}
              </div>
              <div className="flex gap-2">
                <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
                  取消
                </Button>
                <Button type="submit" disabled={submitting || selectedItems.length === 0}>
                  <AppIcon name={submitting ? 'ri-loader-4-line' : 'ri-checkbox-circle-fill'} size="sm" spin={submitting} />
                  {submitting ? '锁库存下单中…' : `确认下单（¥${totalAmount.toFixed(0)}）`}
                </Button>
              </div>
            </div>
          </form>
        )}
      </DialogContent>
    </Dialog>
  )
}
