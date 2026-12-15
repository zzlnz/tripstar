import { useEffect, useMemo, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import * as DialogPrimitive from '@radix-ui/react-dialog'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Badge } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { setPendingTransfer } from '@/lib/drafts'
import { cn } from '@/lib/utils'
import { useWishlist, type WishlistItem } from '@/lib/wishlist'

interface WishlistDrawerProps {
  open: boolean
  onOpenChange: (open: boolean) => void
}

const categoryLabel = (category: WishlistItem['category']) => {
  if (category === 'HOTEL') return '酒店'
  if (category === 'RESTAURANT') return '餐饮'
  return '景点'
}

/**
 * 全局「想去清单」Apple 毛玻璃侧边抽屉：
 * 支持按城市分组展示、单选/按城市批量选择/全选，并把已勾选的高优先级地点带入 AI 规划或手动排程。
 */
export default function WishlistDrawer({ open, onOpenChange }: WishlistDrawerProps) {
  const navigate = useNavigate()
  const wishlist = useWishlist()
  const [confirmClearOpen, setConfirmClearOpen] = useState(false)
  const [selectedIds, setSelectedIds] = useState<string[]>([])

  const groupedByCity = useMemo(() => {
    const groups = new Map<string, WishlistItem[]>()
    wishlist.items.forEach((item) => {
      const city = item.city || '未指定城市'
      const existing = groups.get(city) || []
      existing.push(item)
      groups.set(city, existing)
    })
    return Array.from(groups.entries())
  }, [wishlist.items])

  useEffect(() => {
    const validIds = new Set(wishlist.items.map((i) => i.id))
    setSelectedIds((prev) => {
      const kept = prev.filter((id) => validIds.has(id))
      if (kept.length > 0 || wishlist.items.length === 0) return kept
      const firstCityItems = groupedByCity[0]?.[1] ?? []
      return firstCityItems.map((i) => i.id)
    })
  }, [open, wishlist.items, groupedByCity])

  const selectedSet = useMemo(() => new Set(selectedIds), [selectedIds])
  const selectedItems = useMemo(
    () => wishlist.items.filter((item) => selectedSet.has(item.id)),
    [wishlist.items, selectedSet]
  )
  const selectedCitiesCount = useMemo(() => {
    const cities = new Set(selectedItems.map((i) => i.city || '未指定城市'))
    return cities.size
  }, [selectedItems])

  const allSelected = wishlist.items.length > 0 && selectedItems.length === wishlist.items.length

  const toggleItem = (id: string) => {
    setSelectedIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const toggleCity = (cityItems: WishlistItem[]) => {
    const cityIds = cityItems.map((i) => i.id)
    const allInCitySelected = cityIds.every((id) => selectedSet.has(id))
    if (allInCitySelected) {
      setSelectedIds((prev) => prev.filter((id) => !cityIds.includes(id)))
    } else {
      setSelectedIds((prev) => Array.from(new Set([...prev, ...cityIds])))
    }
  }

  const toggleSelectAll = () => {
    if (allSelected) {
      setSelectedIds([])
    } else {
      setSelectedIds(wishlist.items.map((i) => i.id))
    }
  }

  const handleTransfer = (target: 'form' | 'manual') => {
    if (selectedItems.length === 0) {
      toast.warning('请先勾选至少一个想去的地点')
      return
    }
    setPendingTransfer({
      target,
      source: 'wishlist',
      items: selectedItems,
      createdAt: Date.now(),
    })
    onOpenChange(false)
    navigate(`/?tab=${target}`)
    toast.success(
      target === 'form'
        ? `已将已选 ${selectedItems.length} 个高优先级想去地点带入 AI 规划`
        : `已将已选 ${selectedItems.length} 个地点导入手动排程`
    )
  }

  return (
    <>
      <DialogPrimitive.Root open={open} onOpenChange={onOpenChange}>
        <DialogPrimitive.Portal>
          <DialogPrimitive.Overlay className="fixed inset-0 z-40 bg-black/35 backdrop-blur-[5px]" />
          <DialogPrimitive.Content className="apple-glass-strong tj-modal-scroll fixed right-0 top-0 z-50 flex h-full w-full max-w-[430px] flex-col border-l border-[var(--apple-glass-border)] shadow-xl focus:outline-none">
            <div className="flex items-center justify-between border-b border-line px-5 py-4">
              <div className="flex items-center gap-3">
                <span className="flex h-9 w-9 items-center justify-center rounded-[12px] bg-[var(--apple-pink-soft)] text-apple-pink">
                  <AppIcon name="ri-heart-fill" size="md" />
                </span>
                <div>
                  <DialogPrimitive.Title className="text-lg font-bold text-ink">
                    想去清单（{wishlist.items.length}）
                  </DialogPrimitive.Title>
                  <DialogPrimitive.Description className="text-xs text-ink-secondary">
                    按城市批量或单选，带入后自动设为高优先级必去
                  </DialogPrimitive.Description>
                </div>
              </div>
              <DialogPrimitive.Close
                aria-label="关闭想去清单"
                className="apple-press flex h-7 w-7 items-center justify-center rounded-full bg-surface-soft text-ink-secondary hover:text-ink"
              >
                <AppIcon name="ri-close-line" size="md" />
              </DialogPrimitive.Close>
            </div>

            {wishlist.items.length > 0 && (
              <div className="flex items-center justify-between border-b border-line bg-surface-soft/45 px-5 py-2.5 text-xs">
                <button
                  type="button"
                  onClick={toggleSelectAll}
                  className="inline-flex items-center gap-1.5 font-semibold text-ink-secondary transition hover:text-primary"
                >
                  <AppIcon
                    name={allSelected ? 'ri-checkbox-fill' : 'ri-checkbox-blank-line'}
                    size="sm"
                    className={allSelected ? 'text-primary' : ''}
                  />
                  {allSelected ? '取消全选' : `全选全部（${wishlist.items.length}）`}
                </button>
                <span className="text-ink-muted tabular-nums">
                  已选 <strong className="text-primary">{selectedItems.length}</strong> 处
                  {selectedCitiesCount > 0 ? ` · ${selectedCitiesCount} 个城市` : ''}
                </span>
              </div>
            )}

            <div className="flex-1 overflow-y-auto px-5 py-4">
              {wishlist.items.length === 0 ? (
                <div className="flex h-full min-h-[280px] flex-col items-center justify-center text-center">
                  <div className="mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-surface-soft text-ink-muted">
                    <AppIcon name="ri-compass-3-line" size="xl" />
                  </div>
                  <p className="text-lg font-bold text-ink">想去清单还是空的</p>
                  <p className="mt-1.5 max-w-xs text-sm leading-relaxed text-ink-secondary">
                    在「探索与 POI」浏览城市亮点，或通过「攻略提取」解析游记，点击「想去」即可在这里集中管理。
                  </p>
                  <Button
                    size="sm"
                    variant="soft"
                    className="mt-4"
                    onClick={() => {
                      onOpenChange(false)
                      navigate('/pois')
                    }}
                  >
                    <AppIcon name="ri-map-pin-2-line" size="sm" />
                    去探索目的地
                  </Button>
                </div>
              ) : (
                <div className="space-y-4">
                  {groupedByCity.map(([city, cityItems]) => {
                    const selectedInCity = cityItems.filter((i) => selectedSet.has(i.id)).length
                    const allCityChecked = selectedInCity === cityItems.length
                    return (
                      <section key={city} className="space-y-2">
                        <div className="flex items-center justify-between gap-2 px-1">
                          <h3 className="flex items-center gap-1.5 text-xs font-bold tracking-wide text-ink-secondary">
                            <AppIcon name="ri-map-pin-2-fill" size="xs" className="text-primary" />
                            <span>{city}</span>
                            <span className="rounded-pill bg-surface-soft px-2 py-0.5 text-[11px] font-semibold text-ink-muted tabular-nums">
                              {selectedInCity}/{cityItems.length}
                            </span>
                          </h3>
                          <button
                            type="button"
                            onClick={() => toggleCity(cityItems)}
                            className="text-xs font-semibold text-primary hover:underline"
                          >
                            {allCityChecked ? '取消该城' : `选 ${city} 全部`}
                          </button>
                        </div>
                        <ul className="apple-group divide-y divide-line overflow-hidden">
                          {cityItems.map((item) => {
                            const checked = selectedSet.has(item.id)
                            return (
                              <li
                                key={item.id}
                                className={cn(
                                  'flex items-center gap-3 p-3 transition-colors',
                                  checked ? 'bg-primary-soft' : 'hover:bg-surface-soft/50'
                                )}
                              >
                                <input
                                  type="checkbox"
                                  checked={checked}
                                  onChange={() => toggleItem(item.id)}
                                  aria-label={`选择 ${item.name}`}
                                  className="h-4 w-4 shrink-0 cursor-pointer accent-primary"
                                />
                                {item.imageUrl ? (
                                  <img
                                    src={item.imageUrl}
                                    alt={item.name}
                                    className="h-11 w-14 shrink-0 rounded-[10px] bg-surface-soft object-cover"
                                  />
                                ) : (
                                  <div className="flex h-11 w-14 shrink-0 items-center justify-center rounded-[10px] bg-surface-soft text-ink-muted">
                                    <AppIcon name="ri-map-pin-line" size="md" />
                                  </div>
                                )}
                                <div
                                  className="min-w-0 flex-1 cursor-pointer"
                                  onClick={() => toggleItem(item.id)}
                                >
                                  <div className="flex items-center gap-1.5">
                                    <span className="truncate text-base font-semibold text-ink">{item.name}</span>
                                    <Badge tone="neutral" className="px-1.5 py-0 text-[11px]">
                                      {categoryLabel(item.category)}
                                    </Badge>
                                  </div>
                                  <div className="mt-0.5 flex items-center gap-2 text-xs text-ink-muted">
                                    {item.minPrice != null && Number.isFinite(Number(item.minPrice)) && (
                                      <span className="font-semibold text-primary">
                                        {Number(item.minPrice) === 0 ? '免费' : `¥${Number(item.minPrice).toFixed(0)}`}
                                      </span>
                                    )}
                                    {item.address && <span className="truncate">{item.address}</span>}
                                  </div>
                                </div>
                                <button
                                  type="button"
                                  onClick={() => wishlist.remove(item.id)}
                                  aria-label={`从想去清单移除 ${item.name}`}
                                  className="apple-press flex h-7 w-7 items-center justify-center rounded-full text-ink-muted hover:bg-[var(--apple-red-soft)] hover:text-apple-red"
                                >
                                  <AppIcon name="ri-delete-bin-line" size="sm" />
                                </button>
                              </li>
                            )
                          })}
                        </ul>
                      </section>
                    )
                  })}
                </div>
              )}
            </div>

            {wishlist.items.length > 0 && (
              <div className="space-y-3 border-t border-line bg-surface-soft/35 px-5 py-4">
                <div className="grid grid-cols-2 gap-2.5">
                  <Button
                    type="button"
                    disabled={selectedItems.length === 0}
                    onClick={() => handleTransfer('form')}
                  >
                    <AppIcon name="ri-sparkling-2-line" size="sm" />
                    带入 AI 规划{selectedItems.length > 0 ? ` (${selectedItems.length})` : ''}
                  </Button>
                  <Button
                    type="button"
                    variant="secondary"
                    disabled={selectedItems.length === 0}
                    onClick={() => handleTransfer('manual')}
                  >
                    <AppIcon name="ri-hand-heart-line" size="sm" />
                    导入手动排程{selectedItems.length > 0 ? ` (${selectedItems.length})` : ''}
                  </Button>
                </div>
                <div className="flex items-center justify-between text-xs text-ink-muted">
                  <span>共 {groupedByCity.length} 个城市 · {wishlist.items.length} 个地点</span>
                  <button
                    type="button"
                    onClick={() => setConfirmClearOpen(true)}
                    className="font-semibold text-[var(--apple-danger-text)] hover:underline"
                  >
                    清空清单
                  </button>
                </div>
              </div>
            )}
          </DialogPrimitive.Content>
        </DialogPrimitive.Portal>
      </DialogPrimitive.Root>

      <ConfirmDialog
        open={confirmClearOpen}
        onOpenChange={setConfirmClearOpen}
        title="清空想去清单？"
        description={`确定移除清单中的全部 ${wishlist.items.length} 个地点吗？清空后需要重新收藏。`}
        confirmText="确认清空"
        tone="danger"
        onConfirm={() => {
          wishlist.clear()
          setSelectedIds([])
          toast.success('已清空想去清单')
        }}
      />
    </>
  )
}
