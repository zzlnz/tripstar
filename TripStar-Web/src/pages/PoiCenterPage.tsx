import { useCallback, useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { toast } from 'sonner'
import NavBar from '@/components/layout/NavBar'
import PoiBrowseGrid from '@/components/poi/PoiBrowseGrid'
import PoiAdminTable from '@/components/poi/PoiAdminTable'
import PoiDetailDialog from '@/components/poi/PoiDetailDialog'
import { PoiFormModal, SkuManageModal } from '@/components/poi/PoiAdminModals'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Input } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/overlay'
import { useAuth } from '@/lib/auth'
import { useWishlist } from '@/lib/wishlist'
import {
  createPoiApi,
  createPoiSkuApi,
  deletePoiApi,
  deletePoiSkuApi,
  fetchPoiCities,
  fetchPoiDetail,
  fetchPoiPage,
  syncAmapPoisApi,
  updatePoiApi,
  updatePoiSkuApi,
} from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import type {
  CityStat,
  PoiDetail,
  PoiSavePayload,
  PoiSku,
  PoiSkuSavePayload,
  PoiSummary,
} from '@/types/ssm'

const EMPTY_POI_FORM: PoiSavePayload = {
  city: '北京',
  name: '',
  category: 'ATTRACTION',
  address: '',
  longitude: 116.397,
  latitude: 39.918,
  rating: 4.7,
  openTime: '09:00-18:00',
  isIndoor: 0,
  suggestedDuration: 120,
  refPrice: 60,
  tags: '',
  description: '',
  status: 1,
  defaultSkuName: '标准成人票',
  defaultSkuPrice: 60,
  defaultSkuStock: 100,
}

const CATEGORY_TABS = [
  { value: '', label: '全部' },
  { value: 'ATTRACTION', label: '景点' },
  { value: 'HOTEL', label: '酒店' },
  { value: 'RESTAURANT', label: '餐饮' },
] as const

/** 探索与 POI 数据中心：一体化 Apple 搜索筛选卡 + 管理员权限收敛展示。 */
export default function PoiCenterPage() {
  const navigate = useNavigate()
  const [searchParams, setSearchParams] = useSearchParams()
  const { isAdmin } = useAuth()
  const wishlist = useWishlist()

  const requestedAdmin = searchParams.get('tab') === 'admin'
  const [activeTab, setActiveTab] = useState<'browse' | 'admin'>(requestedAdmin ? 'admin' : 'browse')
  const [cities, setCities] = useState<CityStat[]>([])
  const [city, setCity] = useState(() => searchParams.get('city') || '')
  const [customCityInput, setCustomCityInput] = useState('')
  const [category, setCategory] = useState(() => searchParams.get('category') || '')
  const [indoorOnly, setIndoorOnly] = useState(() => searchParams.get('indoor') === '1')
  const [keyword, setKeyword] = useState(() => searchParams.get('q') || '')
  const [debouncedKeyword, setDebouncedKeyword] = useState(() => searchParams.get('q') || '')
  const [pageNum, setPageNum] = useState(1)
  const [loading, setLoading] = useState(false)
  const [items, setItems] = useState<PoiSummary[]>([])
  const [total, setTotal] = useState(0)

  const [detailOpen, setDetailOpen] = useState(false)
  const [detailPoi, setDetailPoi] = useState<PoiDetail | null>(null)
  const [detailLoading, setDetailLoading] = useState(false)

  const [poiFormOpen, setPoiFormOpen] = useState(false)
  const [editingPoiId, setEditingPoiId] = useState<number | string | null>(null)
  const [poiForm, setPoiForm] = useState<PoiSavePayload>(EMPTY_POI_FORM)
  const [savingPoi, setSavingPoi] = useState(false)
  const [deletePoiTarget, setDeletePoiTarget] = useState<PoiSummary | null>(null)

  const [skuFormOpen, setSkuFormOpen] = useState(false)
  const [skuTargetPoi, setSkuTargetPoi] = useState<PoiDetail | null>(null)
  const [editingSkuId, setEditingSkuId] = useState<number | string | null>(null)
  const [skuForm, setSkuForm] = useState<PoiSkuSavePayload>({
    skuName: '',
    skuType: 'TICKET',
    price: 50,
    totalStock: 100,
    availableStock: 100,
    status: 1,
  })
  const [savingSku, setSavingSku] = useState(false)
  const [deleteSkuTarget, setDeleteSkuTarget] = useState<PoiSku | null>(null)

  const [syncCity, setSyncCity] = useState('上海')
  const [syncing, setSyncing] = useState(false)

  const pageSize = 12

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedKeyword(keyword.trim())
      setPageNum(1)
    }, 350)
    return () => window.clearTimeout(timer)
  }, [keyword])

  useEffect(() => {
    const next: Record<string, string> = {}
    if (activeTab === 'admin') next.tab = 'admin'
    if (city) next.city = city
    if (category) next.category = category
    if (indoorOnly) next.indoor = '1'
    if (debouncedKeyword) next.q = debouncedKeyword
    setSearchParams(next, { replace: true })
  }, [activeTab, category, city, debouncedKeyword, indoorOnly, setSearchParams])

  const loadCities = useCallback(async () => {
    try {
      const data = await fetchPoiCities()
      setCities(data)
    } catch {
      // 忽略城市统计加载异常
    }
  }, [])

  const loadPois = useCallback(
    async (keywordOverride?: string) => {
      const kw = keywordOverride !== undefined ? keywordOverride.trim() : debouncedKeyword
      setLoading(true)
      try {
        const res = await fetchPoiPage({
          city: city || undefined,
          category: category || undefined,
          keyword: kw || undefined,
          indoorOnly: indoorOnly || undefined,
          includeDisabled: activeTab === 'admin' && isAdmin,
          pageNum,
          pageSize,
        })
        setItems(res.records)
        setTotal(res.total)
      } catch (err: any) {
        toast.error(err?.message || '加载 POI 失败')
      } finally {
        setLoading(false)
      }
    },
    [activeTab, category, city, debouncedKeyword, indoorOnly, isAdmin, pageNum]
  )

  useEffect(() => {
    loadCities()
  }, [loadCities])

  useEffect(() => {
    loadPois()
  }, [loadPois])

  const handleToggleWishlist = (poi: PoiSummary) => {
    const added = wishlist.toggle(poi)
    if (added) {
      toast.success(`已加入想去清单：${poi.name}`, {
        action: {
          label: '查看清单',
          onClick: () => window.dispatchEvent(new CustomEvent('tripstar:open-wishlist')),
        },
      })
    } else {
      toast.success(`已移出想去清单：${poi.name}`)
    }
  }

  const openDetail = async (id: number | string) => {
    setDetailOpen(true)
    setDetailLoading(true)
    try {
      const data = await fetchPoiDetail(id)
      setDetailPoi(data)
    } catch (err: any) {
      toast.error(err?.message || '读取 POI 详情失败')
      setDetailOpen(false)
    } finally {
      setDetailLoading(false)
    }
  }

  const handleOpenCreatePoi = () => {
    setEditingPoiId(null)
    setPoiForm({ ...EMPTY_POI_FORM, city: city || '北京' })
    setPoiFormOpen(true)
  }

  const handleOpenEditPoi = (poi: PoiSummary) => {
    setEditingPoiId(poi.id)
    setPoiForm({
      city: poi.city,
      name: poi.name,
      category: poi.category,
      address: poi.address || '',
      longitude: poi.longitude ?? undefined,
      latitude: poi.latitude ?? undefined,
      rating: poi.rating ?? 4.5,
      openTime: poi.openTime || '09:00-18:00',
      isIndoor: poi.isIndoor ?? 0,
      suggestedDuration: poi.suggestedDuration ?? 120,
      refPrice: poi.refPrice ?? undefined,
      tags: poi.tags || '',
      description: poi.description || '',
      status: poi.status ?? 1,
    })
    setPoiFormOpen(true)
  }

  const handleSavePoi = async (e: React.FormEvent) => {
    e.preventDefault()
    setSavingPoi(true)
    try {
      if (editingPoiId) {
        await updatePoiApi(editingPoiId, poiForm)
        toast.success('POI 信息已更新')
      } else {
        await createPoiApi(poiForm)
        toast.success('已新增 POI')
      }
      setPoiFormOpen(false)
      await Promise.all([loadPois(), loadCities()])
    } catch (err: any) {
      toast.error(err?.message || '保存失败')
    } finally {
      setSavingPoi(false)
    }
  }

  const handleConfirmDeletePoi = async () => {
    if (!deletePoiTarget) return
    try {
      await deletePoiApi(deletePoiTarget.id)
      toast.success(`已删除「${deletePoiTarget.name}」`)
      setDeletePoiTarget(null)
      await Promise.all([loadPois(), loadCities()])
    } catch (err: any) {
      toast.error(err?.message || '删除失败')
    }
  }

  const handleOpenSkuManage = async (poiId: number | string) => {
    try {
      const detail = await fetchPoiDetail(poiId)
      setSkuTargetPoi(detail)
      setEditingSkuId(null)
      setSkuForm({
        skuName: detail.category === 'HOTEL' ? '舒适大床房' : '标准成人门票',
        skuType: detail.category === 'HOTEL' ? 'ROOM' : 'TICKET',
        price: Number(detail.refPrice ?? 0),
        totalStock: detail.category === 'HOTEL' ? 20 : 100,
        availableStock: detail.category === 'HOTEL' ? 20 : 100,
        status: 1,
      })
      setSkuFormOpen(true)
    } catch (err: any) {
      toast.error(err?.message || '加载 SKU 失败')
    }
  }

  const handleEditSkuRow = (sku: PoiSku) => {
    setEditingSkuId(sku.id)
    setSkuForm({
      skuName: sku.skuName,
      skuType: sku.skuType,
      price: Number(sku.price),
      totalStock: sku.totalStock,
      availableStock: sku.availableStock,
      status: sku.status,
    })
  }

  const handleSaveSku = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!skuTargetPoi) return
    setSavingSku(true)
    try {
      if (editingSkuId) {
        await updatePoiSkuApi(editingSkuId, skuForm)
        toast.success('票价与库存已更新')
      } else {
        await createPoiSkuApi(skuTargetPoi.id, skuForm)
        toast.success('已新增票种/房型')
      }
      const fresh = await fetchPoiDetail(skuTargetPoi.id)
      setSkuTargetPoi(fresh)
      setEditingSkuId(null)
      await loadPois()
    } catch (err: any) {
      toast.error(err?.message || '保存 SKU 失败')
    } finally {
      setSavingSku(false)
    }
  }

  const handleConfirmDeleteSku = async () => {
    if (!skuTargetPoi || !deleteSkuTarget) return
    try {
      await deletePoiSkuApi(deleteSkuTarget.id)
      toast.success(`已删除「${deleteSkuTarget.skuName}」`)
      setDeleteSkuTarget(null)
      const fresh = await fetchPoiDetail(skuTargetPoi.id)
      setSkuTargetPoi(fresh)
      await loadPois()
    } catch (err: any) {
      toast.error(err?.message || '删除 SKU 失败')
    }
  }

  const handleSyncAmap = async () => {
    const trimmed = syncCity.trim()
    if (!trimmed) {
      toast.error('请输入要同步的城市名')
      return
    }
    setSyncing(true)
    try {
      const res = await syncAmapPoisApi(trimmed, 8)
      toast.success(
        `同步「${res.city}」完成：拉取 ${res.fetchedCount} 条，新入库 ${res.insertedCount} 条，生成 ${res.createdSkuCount} 个票价/房型`
      )
      setCity(res.city)
      setPageNum(1)
      await Promise.all([loadCities(), loadPois()])
    } catch (err: any) {
      toast.error(err?.message || '高德同步失败')
    } finally {
      setSyncing(false)
    }
  }

  const handleExploreAnyCity = () => {
    const target = customCityInput.trim()
    if (!target) {
      toast.error('请输入你想探索的城市名，例如：西安、厦门、青岛')
      return
    }
    setCity(target)
    setCustomCityInput('')
    setPageNum(1)
    toast.info(`正在实时检索「${target}」实景点位…`)
  }

  const handleResetFilters = () => {
    setCity('')
    setCustomCityInput('')
    setCategory('')
    setKeyword('')
    setDebouncedKeyword('')
    setIndoorOnly(false)
    setPageNum(1)
  }

  const totalPages = Math.max(1, Math.ceil(total / pageSize))
  const showModeTabs = isAdmin || requestedAdmin

  return (
    <div className="tj-page-in min-h-screen bg-bg pb-12">
      <NavBar />

      <main className="mx-auto max-w-[1380px] px-4 py-8 sm:px-6">
        <Tabs
          value={activeTab}
          onValueChange={(v) => {
            setActiveTab(v as 'browse' | 'admin')
            setPageNum(1)
          }}
        >
          {/* Apple Large Title 头部 */}
          <div className="mb-6 flex flex-wrap items-end justify-between gap-4">
            <div>
              <h1 className="text-3xl font-bold tracking-tight text-ink">探索目的地</h1>
              <p className="mt-1.5 text-md text-ink-secondary">
                浏览全国热门城市景点、酒店与地道餐饮，收藏进「想去清单」即可一键排入行程。
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2.5">
              {showModeTabs && (
                <TabsList>
                  <TabsTrigger value="browse">
                    <AppIcon name="ri-compass-3-line" size="sm" />
                    游客探索
                  </TabsTrigger>
                  <TabsTrigger value="admin">
                    <AppIcon name="ri-shield-star-line" size="sm" />
                    数据管理
                  </TabsTrigger>
                </TabsList>
              )}
              <Button variant="soft" onClick={() => navigate('/')}>
                <AppIcon name="ri-sparkling-2-fill" size="sm" />
                去规划行程
              </Button>
            </div>
          </div>

          {/* 一体化搜索与筛选卡片 */}
          <search className="apple-card mb-6 space-y-3.5 p-4 sm:p-5">
            {/* 第一行：实时探索任意城市 + 快捷城市胶囊 */}
            <div className="flex flex-wrap items-center gap-2.5">
              <div className="flex w-full items-center gap-2 sm:w-auto">
                <div className="relative flex-1 sm:w-56">
                  <AppIcon
                    name="ri-map-pin-add-line"
                    size="sm"
                    className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-primary"
                  />
                  <Input
                    value={customCityInput}
                    onChange={(e) => setCustomCityInput(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                        e.preventDefault()
                        handleExploreAnyCity()
                      }
                    }}
                    placeholder="输入任意城市实时探索…"
                    className="h-9 pl-9 text-sm"
                  />
                </div>
                <Button type="button" size="sm" variant="soft" onClick={handleExploreAnyCity}>
                  探索
                </Button>
              </div>

              <div className="h-5 w-px bg-line hidden sm:block" aria-hidden="true" />

              <div className="no-scrollbar flex flex-1 items-center gap-1.5 overflow-x-auto py-0.5 pr-2">
                <button
                  type="button"
                  onClick={() => {
                    setCity('')
                    setPageNum(1)
                  }}
                  className={cn(
                    'apple-press shrink-0 rounded-pill px-3 py-1 text-xs font-semibold',
                    city === ''
                      ? 'bg-primary text-white shadow-sm'
                      : 'bg-surface-soft/85 text-ink-secondary hover:bg-surface-soft hover:text-ink'
                  )}
                >
                  全部城市
                </button>
                {cities.map((c) => (
                  <button
                    key={c.city}
                    type="button"
                    onClick={() => {
                      setCity(c.city)
                      setPageNum(1)
                    }}
                    className={cn(
                      'apple-press shrink-0 rounded-pill px-3 py-1 text-xs font-semibold tabular-nums',
                      city === c.city
                        ? 'bg-primary text-white shadow-sm'
                        : 'bg-surface-soft/85 text-ink-secondary hover:bg-surface-soft hover:text-ink'
                    )}
                  >
                    {c.city} <span className="opacity-70">{c.poiCount}</span>
                  </button>
                ))}
                {city && !cities.some((c) => c.city === city) && (
                  <span className="shrink-0 rounded-pill bg-primary px-3 py-1 text-xs font-semibold text-white shadow-sm">
                    {city}（实时）
                  </span>
                )}
              </div>
            </div>

            {/* 第二行：关键词搜索 + 分类分段控件 + 室内开关 + 重置 */}
            <form
              onSubmit={(e) => {
                e.preventDefault()
                setDebouncedKeyword(keyword.trim())
                setPageNum(1)
                void loadPois(keyword)
              }}
              className="flex flex-wrap items-center gap-2.5 border-t border-line pt-3.5"
            >
              <div className="relative min-w-[220px] flex-1">
                <AppIcon
                  name="ri-search-line"
                  size="sm"
                  className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-ink-muted"
                />
                <Input
                  id="poi-search-kw"
                  type="search"
                  value={keyword}
                  onChange={(e) => setKeyword(e.target.value)}
                  placeholder="搜索景点、酒店、餐厅或标签（即时筛选）…"
                  aria-label="关键词搜索"
                  className="pl-9"
                />
              </div>

              <div className="inline-flex rounded-[12px] bg-surface-soft/90 p-1" role="radiogroup" aria-label="地点分类">
                {CATEGORY_TABS.map((opt) => {
                  const active = category === opt.value
                  return (
                    <button
                      key={opt.label}
                      type="button"
                      role="radio"
                      aria-checked={active}
                      onClick={() => {
                        setCategory(opt.value)
                        setPageNum(1)
                      }}
                      className={cn(
                        'apple-press rounded-[9px] px-3 py-1 text-xs font-semibold',
                        active ? 'bg-surface text-primary shadow-sm' : 'text-ink-secondary hover:text-ink'
                      )}
                    >
                      {opt.label}
                    </button>
                  )
                })}
              </div>

              <label
                className={cn(
                  'apple-press flex h-9 cursor-pointer items-center gap-1.5 rounded-[11px] px-3 text-xs font-semibold',
                  indoorOnly ? 'bg-primary-soft text-primary' : 'bg-surface-soft/85 text-ink-secondary hover:text-ink'
                )}
              >
                <input
                  type="checkbox"
                  checked={indoorOnly}
                  onChange={(e) => {
                    setIndoorOnly(e.target.checked)
                    setPageNum(1)
                  }}
                  className="accent-primary"
                />
                <AppIcon name="ri-umbrella-line" size="xs" />
                仅看室内
              </label>

              {(city || category || keyword || indoorOnly) && (
                <Button type="button" size="sm" variant="ghost" onClick={handleResetFilters}>
                  <AppIcon name="ri-refresh-line" size="xs" />
                  重置
                </Button>
              )}
            </form>
          </search>

          <TabsContent value="browse">
            <PoiBrowseGrid
              items={items}
              loading={loading}
              isInWishlist={wishlist.has}
              onToggleWishlist={handleToggleWishlist}
              onOpenDetail={openDetail}
              onResetFilters={handleResetFilters}
            />
          </TabsContent>

          <TabsContent value="admin">
            <PoiAdminTable
              isAdmin={isAdmin}
              items={items}
              syncCity={syncCity}
              syncing={syncing}
              onSyncCityChange={setSyncCity}
              onSyncAmap={handleSyncAmap}
              onOpenCreatePoi={handleOpenCreatePoi}
              onOpenEditPoi={handleOpenEditPoi}
              onOpenSkuManage={handleOpenSkuManage}
              onRequestDeletePoi={setDeletePoiTarget}
              onGoLogin={() => navigate('/login', { state: { from: '/pois?tab=admin' } })}
            />
          </TabsContent>
        </Tabs>

        {total > pageSize && (
          <div className="apple-group mt-6 flex items-center justify-between px-4 py-3 text-sm">
            <span className="text-ink-muted tabular-nums">
              共 {total} 条记录 · 第 {pageNum} / {totalPages} 页
            </span>
            <div className="flex gap-2">
              <Button size="sm" variant="secondary" disabled={pageNum <= 1} onClick={() => setPageNum((p) => p - 1)}>
                上一页
              </Button>
              <Button size="sm" variant="secondary" disabled={pageNum >= totalPages} onClick={() => setPageNum((p) => p + 1)}>
                下一页
              </Button>
            </div>
          </div>
        )}
      </main>

      <PoiDetailDialog
        open={detailOpen}
        onOpenChange={setDetailOpen}
        loading={detailLoading}
        poi={detailPoi}
        isInWishlist={detailPoi ? wishlist.has(detailPoi.id) : false}
        onToggleWishlist={handleToggleWishlist}
      />

      <PoiFormModal
        open={poiFormOpen}
        onOpenChange={setPoiFormOpen}
        editingPoiId={editingPoiId}
        poiForm={poiForm}
        setPoiForm={setPoiForm}
        saving={savingPoi}
        onSubmit={handleSavePoi}
      />

      <SkuManageModal
        open={skuFormOpen}
        onOpenChange={setSkuFormOpen}
        targetPoi={skuTargetPoi}
        editingSkuId={editingSkuId}
        skuForm={skuForm}
        setSkuForm={setSkuForm}
        saving={savingSku}
        onEditSkuRow={handleEditSkuRow}
        onCancelEditSku={() => setEditingSkuId(null)}
        onRequestDeleteSku={setDeleteSkuTarget}
        onSubmitSku={handleSaveSku}
      />

      <ConfirmDialog
        open={deletePoiTarget !== null}
        onOpenChange={(open) => {
          if (!open) setDeletePoiTarget(null)
        }}
        title={`删除「${deletePoiTarget?.name}」？`}
        description="确定永久删除该地点及其全部关联门票/房型数据吗？此操作不可撤销。"
        confirmText="确认删除"
        tone="danger"
        onConfirm={handleConfirmDeletePoi}
      />

      <ConfirmDialog
        open={deleteSkuTarget !== null}
        onOpenChange={(open) => {
          if (!open) setDeleteSkuTarget(null)
        }}
        title={`删除票种「${deleteSkuTarget?.skuName}」？`}
        description="确定删除该可预订项吗？"
        confirmText="确认删除"
        tone="danger"
        onConfirm={handleConfirmDeleteSku}
      />
    </div>
  )
}
