import { Button } from '@/components/ui/button'
import { Input, Label, Textarea } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/overlay'
import type { PoiCategory, PoiDetail, PoiSavePayload, PoiSku, PoiSkuSavePayload } from '@/types/ssm'

interface PoiFormModalProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  editingPoiId: number | string | null
  poiForm: PoiSavePayload
  setPoiForm: React.Dispatch<React.SetStateAction<PoiSavePayload>>
  saving: boolean
  onSubmit: (e: React.FormEvent) => void
}

export function PoiFormModal({
  open,
  onOpenChange,
  editingPoiId,
  poiForm,
  setPoiForm,
  saving,
  onSubmit,
}: PoiFormModalProps) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="tj-modal-scroll max-h-[90vh] max-w-xl overflow-y-auto">
        <DialogTitle>{editingPoiId ? '编辑 POI' : '新增 POI'}</DialogTitle>
        <DialogDescription>提交后将同步更新地点主数据与缓存展示信息。</DialogDescription>
        <form onSubmit={onSubmit} className="mt-4 space-y-3.5">
          <div className="grid grid-cols-2 gap-3">
            <div>
              <Label htmlFor="f-city">城市 *</Label>
              <Input
                id="f-city"
                required
                value={poiForm.city}
                onChange={(e) => setPoiForm({ ...poiForm, city: e.target.value })}
              />
            </div>
            <div>
              <Label htmlFor="f-cat">分类 *</Label>
              <select
                id="f-cat"
                value={poiForm.category}
                onChange={(e) => setPoiForm({ ...poiForm, category: e.target.value as PoiCategory })}
                className="tj-input"
              >
                <option value="ATTRACTION">景点</option>
                <option value="HOTEL">酒店</option>
                <option value="RESTAURANT">餐饮</option>
              </select>
            </div>
          </div>
          <div>
            <Label htmlFor="f-name">名称 *</Label>
            <Input
              id="f-name"
              required
              value={poiForm.name}
              onChange={(e) => setPoiForm({ ...poiForm, name: e.target.value })}
            />
          </div>
          <div>
            <Label htmlFor="f-addr">地址</Label>
            <Input
              id="f-addr"
              value={poiForm.address || ''}
              onChange={(e) => setPoiForm({ ...poiForm, address: e.target.value })}
            />
          </div>
          <div className="grid grid-cols-3 gap-3">
            <div>
              <Label htmlFor="f-lng">经度</Label>
              <Input
                id="f-lng"
                type="number"
                step="0.000001"
                value={poiForm.longitude ?? ''}
                onChange={(e) => setPoiForm({ ...poiForm, longitude: e.target.value ? Number(e.target.value) : null })}
              />
            </div>
            <div>
              <Label htmlFor="f-lat">纬度</Label>
              <Input
                id="f-lat"
                type="number"
                step="0.000001"
                value={poiForm.latitude ?? ''}
                onChange={(e) => setPoiForm({ ...poiForm, latitude: e.target.value ? Number(e.target.value) : null })}
              />
            </div>
            <div>
              <Label htmlFor="f-price">参考价（元，选填）</Label>
              <Input
                id="f-price"
                type="number"
                min={0}
                placeholder="选填"
                value={poiForm.refPrice ?? ''}
                onChange={(e) =>
                  setPoiForm({
                    ...poiForm,
                    refPrice: e.target.value === '' ? undefined : Number(e.target.value),
                  })
                }
              />
            </div>
          </div>
          <div className="grid grid-cols-3 gap-3">
            <div>
              <Label htmlFor="f-open">开放时间</Label>
              <Input
                id="f-open"
                value={poiForm.openTime || ''}
                onChange={(e) => setPoiForm({ ...poiForm, openTime: e.target.value })}
              />
            </div>
            <div>
              <Label htmlFor="f-indoor">室内/户外</Label>
              <select
                id="f-indoor"
                value={poiForm.isIndoor ?? 0}
                onChange={(e) => setPoiForm({ ...poiForm, isIndoor: Number(e.target.value) })}
                className="tj-input"
              >
                <option value={0}>户外</option>
                <option value={1}>室内（雨天可选）</option>
              </select>
            </div>
            <div>
              <Label htmlFor="f-status">上下架状态</Label>
              <select
                id="f-status"
                value={poiForm.status ?? 1}
                onChange={(e) => setPoiForm({ ...poiForm, status: Number(e.target.value) })}
                className="tj-input"
              >
                <option value={1}>上架</option>
                <option value={0}>下架</option>
              </select>
            </div>
          </div>
          <div>
            <Label htmlFor="f-desc">简介</Label>
            <Textarea
              id="f-desc"
              value={poiForm.description || ''}
              onChange={(e) => setPoiForm({ ...poiForm, description: e.target.value })}
            />
          </div>

          {!editingPoiId && poiForm.category !== 'RESTAURANT' && (
            <div className="rounded-[14px] bg-surface-soft/65 p-3.5">
              <p className="mb-2 text-xs font-bold text-ink">同时创建默认可预订 SKU：</p>
              <div className="grid grid-cols-3 gap-2.5">
                <div>
                  <Label htmlFor="f-sku-name">票种/房型名</Label>
                  <Input
                    id="f-sku-name"
                    value={poiForm.defaultSkuName || ''}
                    onChange={(e) => setPoiForm({ ...poiForm, defaultSkuName: e.target.value })}
                  />
                </div>
                <div>
                  <Label htmlFor="f-sku-price">售价</Label>
                  <Input
                    id="f-sku-price"
                    type="number"
                    min={0}
                    value={poiForm.defaultSkuPrice ?? 0}
                    onChange={(e) => setPoiForm({ ...poiForm, defaultSkuPrice: Number(e.target.value) })}
                  />
                </div>
                <div>
                  <Label htmlFor="f-sku-stock">初始库存</Label>
                  <Input
                    id="f-sku-stock"
                    type="number"
                    min={1}
                    value={poiForm.defaultSkuStock ?? 100}
                    onChange={(e) => setPoiForm({ ...poiForm, defaultSkuStock: Number(e.target.value) })}
                  />
                </div>
              </div>
            </div>
          )}

          <div className="flex justify-end gap-2 pt-2">
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
              取消
            </Button>
            <Button type="submit" disabled={saving}>
              {saving ? '保存中…' : '保存'}
            </Button>
          </div>
        </form>
      </DialogContent>
    </Dialog>
  )
}

interface SkuManageModalProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  targetPoi: PoiDetail | null
  editingSkuId: number | string | null
  skuForm: PoiSkuSavePayload
  setSkuForm: React.Dispatch<React.SetStateAction<PoiSkuSavePayload>>
  saving: boolean
  onEditSkuRow: (sku: PoiSku) => void
  onCancelEditSku: () => void
  onRequestDeleteSku: (sku: PoiSku) => void
  onSubmitSku: (e: React.FormEvent) => void
}

export function SkuManageModal({
  open,
  onOpenChange,
  targetPoi,
  editingSkuId,
  skuForm,
  setSkuForm,
  saving,
  onEditSkuRow,
  onCancelEditSku,
  onRequestDeleteSku,
  onSubmitSku,
}: SkuManageModalProps) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="tj-modal-scroll max-h-[90vh] max-w-xl overflow-y-auto">
        <DialogTitle>票价与库存管理 · {targetPoi?.name}</DialogTitle>
        <DialogDescription>维护当前地点的门票或房型价格与可售余量。</DialogDescription>

        <div className="mt-4 space-y-2">
          {(targetPoi?.skus || []).map((sku) => (
            <div key={sku.id} className="flex items-center justify-between rounded-[12px] bg-surface-soft/65 p-3 text-sm">
              <div>
                <div className="font-semibold text-ink">{sku.skuName}</div>
                <div className="text-xs text-ink-muted tabular-nums">
                  ¥{Number(sku.price).toFixed(0)} · 余量 {sku.availableStock}/{sku.totalStock} · v{sku.version}
                </div>
              </div>
              <div className="flex gap-1.5">
                <Button size="sm" variant="secondary" onClick={() => onEditSkuRow(sku)}>
                  编辑
                </Button>
                <Button
                  size="sm"
                  variant="ghost"
                  className="text-[var(--apple-danger-text)] hover:bg-[var(--apple-red-soft)]"
                  aria-label={`删除 ${sku.skuName}`}
                  onClick={() => onRequestDeleteSku(sku)}
                >
                  <AppIcon name="ri-delete-bin-line" size="xs" />
                </Button>
              </div>
            </div>
          ))}
        </div>

        <form onSubmit={onSubmitSku} className="mt-4 space-y-3 border-t border-line pt-4">
          <h3 className="text-sm font-bold text-ink">{editingSkuId ? '修改选中 SKU' : '新增门票/房型 SKU'}</h3>
          <div className="grid grid-cols-2 gap-3">
            <div>
              <Label htmlFor="sku-name">名称 *</Label>
              <Input
                id="sku-name"
                required
                value={skuForm.skuName}
                onChange={(e) => setSkuForm({ ...skuForm, skuName: e.target.value })}
              />
            </div>
            <div>
              <Label htmlFor="sku-type">类型</Label>
              <select
                id="sku-type"
                value={skuForm.skuType}
                onChange={(e) => setSkuForm({ ...skuForm, skuType: e.target.value as 'TICKET' | 'ROOM' })}
                className="tj-input"
              >
                <option value="TICKET">门票 (TICKET)</option>
                <option value="ROOM">房型 (ROOM)</option>
              </select>
            </div>
          </div>
          <div className="grid grid-cols-3 gap-3">
            <div>
              <Label htmlFor="sku-price">售价（元）</Label>
              <Input
                id="sku-price"
                type="number"
                min={0}
                value={skuForm.price}
                onChange={(e) => setSkuForm({ ...skuForm, price: Number(e.target.value) })}
              />
            </div>
            <div>
              <Label htmlFor="sku-total">总库存</Label>
              <Input
                id="sku-total"
                type="number"
                min={0}
                value={skuForm.totalStock}
                onChange={(e) => setSkuForm({ ...skuForm, totalStock: Number(e.target.value) })}
              />
            </div>
            <div>
              <Label htmlFor="sku-avail">当前余量</Label>
              <Input
                id="sku-avail"
                type="number"
                min={0}
                value={skuForm.availableStock ?? 0}
                onChange={(e) => setSkuForm({ ...skuForm, availableStock: Number(e.target.value) })}
              />
            </div>
          </div>
          <div className="flex justify-end gap-2">
            {editingSkuId && (
              <Button type="button" variant="secondary" onClick={onCancelEditSku}>
                取消编辑
              </Button>
            )}
            <Button type="submit" disabled={saving}>
              {saving ? '提交中…' : editingSkuId ? '更新 SKU' : '新增 SKU'}
            </Button>
          </div>
        </form>
      </DialogContent>
    </Dialog>
  )
}
