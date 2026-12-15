import { Button } from '@/components/ui/button'
import { Badge, Input } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { CATEGORY_META } from './PoiBrowseGrid'
import type { PoiSummary } from '@/types/ssm'

interface PoiAdminTableProps {
  isAdmin: boolean
  items: PoiSummary[]
  syncCity: string
  syncing: boolean
  onSyncCityChange: (val: string) => void
  onSyncAmap: () => void
  onOpenCreatePoi: () => void
  onOpenEditPoi: (poi: PoiSummary) => void
  onOpenSkuManage: (poiId: number | string) => void
  onRequestDeletePoi: (poi: PoiSummary) => void
  onGoLogin: () => void
}

/** 探索页管理员管理面板：城市高德同步、POI 数据维护与库存入口。 */
export default function PoiAdminTable({
  isAdmin,
  items,
  syncCity,
  syncing,
  onSyncCityChange,
  onSyncAmap,
  onOpenCreatePoi,
  onOpenEditPoi,
  onOpenSkuManage,
  onRequestDeletePoi,
  onGoLogin,
}: PoiAdminTableProps) {
  if (!isAdmin) {
    return (
      <div className="apple-card p-12 text-center">
        <span className="mx-auto mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-primary-soft text-primary">
          <AppIcon name="ri-shield-star-fill" size="xl" />
        </span>
        <h2 className="text-xl font-bold text-ink">需要管理员权限</h2>
        <p className="mt-1.5 text-sm text-ink-secondary">
          POI 数据维护、门票/房型库存编辑与城市批量同步仅限管理员账号操作。
        </p>
        <Button className="mt-5" onClick={onGoLogin}>
          <AppIcon name="ri-login-circle-line" size="sm" />
          切换管理员账号（admin / admin123）
        </Button>
      </div>
    )
  }

  return (
    <div className="space-y-4">
      <div className="apple-group flex flex-wrap items-center justify-between gap-3 border-primary/20 bg-primary/10 p-4">
        <div className="flex flex-wrap items-center gap-2.5">
          <span className="text-sm font-bold text-ink">高德城市批量同步：</span>
          <Input
            value={syncCity}
            onChange={(e) => onSyncCityChange(e.target.value)}
            placeholder="输入城市名，如 上海、西安"
            aria-label="同步目标城市"
            className="h-9 w-48 bg-surface"
          />
          <Button onClick={onSyncAmap} disabled={syncing}>
            <AppIcon name={syncing ? 'ri-loader-4-line' : 'ri-download-cloud-2-line'} size="sm" spin={syncing} />
            {syncing ? '同步中…' : '同步城市 POI 与默认库存'}
          </Button>
        </div>
        <Button variant="primary" onClick={onOpenCreatePoi}>
          <AppIcon name="ri-add-line" size="sm" /> 手动新增 POI
        </Button>
      </div>

      <div
        tabIndex={0}
        role="region"
        aria-label="POI 管理数据表"
        className="apple-card overflow-x-auto"
      >
        <table className="w-full border-collapse text-left text-sm">
          <caption className="sr-only">POI 数据管理列表</caption>
          <thead className="bg-surface-soft/75 text-xs uppercase text-ink-secondary">
            <tr>
              <th className="px-4 py-3 font-semibold">名称 / 地址</th>
              <th className="px-3 py-3 font-semibold">城市 / 分类</th>
              <th className="px-3 py-3 font-semibold">场景</th>
              <th className="px-3 py-3 font-semibold">最低价 / 余量</th>
              <th className="px-3 py-3 font-semibold">状态</th>
              <th className="px-4 py-3 text-right font-semibold">管理操作</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-line">
            {items.length === 0 ? (
              <tr>
                <td colSpan={6} className="px-4 py-10 text-center text-ink-muted">
                  当前筛选条件下暂无 POI 记录
                </td>
              </tr>
            ) : (
              items.map((poi) => (
                <tr key={poi.id} className="transition-colors hover:bg-surface-soft/45">
                  <th scope="row" className="px-4 py-3 font-semibold text-ink">
                    <div>{poi.name}</div>
                    <div className="max-w-[280px] truncate text-xs font-normal text-ink-muted">{poi.address}</div>
                  </th>
                  <td className="px-3 py-3">
                    <span className="font-medium text-ink">{poi.city}</span>
                    <span className="ml-1.5 text-xs text-ink-muted">{CATEGORY_META[poi.category]?.label}</span>
                  </td>
                  <td className="px-3 py-3">
                    {poi.isIndoor === 1 ? <Badge tone="success">室内</Badge> : <Badge tone="neutral">户外</Badge>}
                  </td>
                  <td className="px-3 py-3">
                    {(() => {
                      const displayPrice = poi.minPrice ?? poi.refPrice
                      if (displayPrice == null) {
                        return <div className="text-xs text-ink-muted">未定价</div>
                      }
                      const num = Number(displayPrice)
                      return (
                        <div className="font-semibold text-primary tabular-nums">
                          {num === 0 ? '免费' : `¥${num.toFixed(0)}`}
                        </div>
                      )
                    })()}
                    <div className="text-xs text-ink-muted tabular-nums">
                      SKU {poi.skuCount ?? 0} · 余 {poi.totalAvailableStock ?? 0}
                    </div>
                  </td>
                  <td className="px-3 py-3">
                    {poi.status === 1 ? <Badge tone="success">上架</Badge> : <Badge tone="warning">下架</Badge>}
                  </td>
                  <td className="px-4 py-3 text-right">
                    <div className="inline-flex items-center gap-1.5">
                      <Button size="sm" variant="soft" onClick={() => onOpenSkuManage(poi.id)}>
                        <AppIcon name="ri-ticket-2-line" size="xs" /> 票价库存
                      </Button>
                      <Button size="sm" variant="secondary" onClick={() => onOpenEditPoi(poi)}>
                        <AppIcon name="ri-edit-line" size="xs" /> 编辑
                      </Button>
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => onRequestDeletePoi(poi)}
                        aria-label={`删除 ${poi.name}`}
                        className="text-[var(--apple-danger-text)] hover:bg-[var(--apple-red-soft)]"
                      >
                        <AppIcon name="ri-delete-bin-line" size="xs" />
                      </Button>
                    </div>
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
    </div>
  )
}
