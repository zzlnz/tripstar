import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Badge, Input, Label } from '@/components/ui/form'
import DayCountInput from './DayCountInput'
import { AppIcon } from '@/components/ui/icon'
import { useAuth } from '@/lib/auth'
import {
  clearManualDraft,
  consumePendingTransfer,
  readManualDraft,
  saveManualDraft,
  TRANSFER_EVENT,
  type ManualDraftDay,
  type PendingPlanTransfer,
} from '@/lib/drafts'
import { persistPlanToSession } from '@/lib/session'
import { createManualTripApi, fetchPoiCities, fetchPoiPage } from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import type { WishlistItem } from '@/lib/wishlist'
import type { CityStat, PoiSummary } from '@/types/ssm'
import { TRIP_PLANNING_MODES } from '@/types/trip'

const tomorrowIso = () => {
  const d = new Date()
  d.setDate(d.getDate() + 1)
  return d.toISOString().slice(0, 10)
}

const emptyDay = (): ManualDraftDay => ({ attractionIds: [], hotelId: null, restaurantIds: [] })

/** 手动排程（零 AI 闭环）：Apple 分组卡片布局、草稿自动恢复、想去清单导入与三列自由编排。 */
export default function ManualTripBuilder() {
  const navigate = useNavigate()
  const { isAuthenticated } = useAuth()
  const initialDraft = useRef(readManualDraft())

  const [cities, setCities] = useState<CityStat[]>([])
  const [city, setCity] = useState(() => initialDraft.current?.city || '北京')
  const [cityInput, setCityInput] = useState(() => initialDraft.current?.city || '北京')
  const [title, setTitle] = useState(() => initialDraft.current?.title || '')
  const [startDate, setStartDate] = useState(() => initialDraft.current?.startDate || tomorrowIso())
  const [daysCount, setDaysCount] = useState(() => initialDraft.current?.daysCount || 2)
  const [targetBudget, setTargetBudget] = useState(() => initialDraft.current?.targetBudget || '2000')
  const [transportation, setTransportation] = useState(() => initialDraft.current?.transportation || '公共交通')
  const [activeDay, setActiveDay] = useState(() => initialDraft.current?.activeDay || 0)
  const [draftDays, setDraftDays] = useState<ManualDraftDay[]>(
    () => initialDraft.current?.draftDays ?? [emptyDay(), emptyDay()]
  )

  const [pois, setPois] = useState<PoiSummary[]>([])
  const [loadingPois, setLoadingPois] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [poiFilter, setPoiFilter] = useState('')
  const [indoorOnly, setIndoorOnly] = useState(false)
  const [pendingCitySwitch, setPendingCitySwitch] = useState<string | null>(null)

  const pendingWishlistRef = useRef<WishlistItem[] | null>(null)

  const scheduleTransfer = useCallback((transfer: PendingPlanTransfer) => {
    if (!transfer.items.length) return
    const cityCounts = new Map<string, number>()
    transfer.items.forEach((item) => {
      const c = item.city?.trim()
      if (c) cityCounts.set(c, (cityCounts.get(c) || 0) + 1)
    })
    const sortedCities = Array.from(cityCounts.entries()).sort((a, b) => b[1] - a[1])
    const primaryCity = sortedCities[0]?.[0] || '北京'
    pendingWishlistRef.current = transfer.items
    setCity(primaryCity)
    setCityInput(primaryCity)
    if (sortedCities.length > 1) {
      toast.info(`手动排程支持单城深度编排，已自动选定地点最多的「${primaryCity}」进行导入`)
    }
  }, [])

  useEffect(() => {
    const initial = consumePendingTransfer('manual')
    if (initial) scheduleTransfer(initial)

    const onTransfer = () => {
      const pending = consumePendingTransfer('manual')
      if (pending) scheduleTransfer(pending)
    }
    window.addEventListener(TRANSFER_EVENT, onTransfer)
    return () => window.removeEventListener(TRANSFER_EVENT, onTransfer)
  }, [scheduleTransfer])

  useEffect(() => {
    fetchPoiCities()
      .then((list) => {
        setCities(list)
        if (!initialDraft.current && !pendingWishlistRef.current && list.length > 0 && !list.some((c) => c.city === city)) {
          setCity(list[0].city)
          setCityInput(list[0].city)
        }
      })
      .catch(() => {})
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  useEffect(() => {
    setLoadingPois(true)
    fetchPoiPage({ city, pageNum: 1, pageSize: 60 })
      .then((res) => {
        setPois(res.records)
        const waitingItems = pendingWishlistRef.current
        if (waitingItems && waitingItems.length > 0) {
          pendingWishlistRef.current = null
          const cityRecords = res.records
          const matchedAttractionIds: Array<number | string> = []
          let matchedHotelId: number | string | null = null
          const matchedRestaurantIds: Array<number | string> = []

          waitingItems
            .filter((item) => !item.city || item.city === city)
            .forEach((item) => {
              const found = cityRecords.find(
                (p) => String(p.id) === String(item.id) || p.name === item.name
              )
              if (!found) return
              if (found.category === 'ATTRACTION' && !matchedAttractionIds.some((id) => String(id) === String(found.id))) {
                matchedAttractionIds.push(found.id)
              } else if (found.category === 'HOTEL' && !matchedHotelId) {
                matchedHotelId = found.id
              } else if (
                found.category === 'RESTAURANT' &&
                !matchedRestaurantIds.some((id) => String(id) === String(found.id))
              ) {
                matchedRestaurantIds.push(found.id)
              }
            })

          const neededDays = Math.min(7, Math.max(1, Math.ceil(matchedAttractionIds.length / 3) || 1))
          const nextDays: ManualDraftDay[] = Array.from({ length: neededDays }, (_, dayIdx) => ({
            attractionIds: matchedAttractionIds.slice(dayIdx * 3, dayIdx * 3 + 3),
            hotelId: matchedHotelId,
            restaurantIds: dayIdx === 0 ? matchedRestaurantIds.slice(0, 2) : [],
          }))

          setDaysCount(neededDays)
          setDraftDays(nextDays)
          setActiveDay(0)
          const totalMatched = matchedAttractionIds.length + (matchedHotelId ? 1 : 0) + matchedRestaurantIds.length
          if (totalMatched > 0) {
            toast.success(`已为「${city}」自动勾选 ${totalMatched} 个想去地点`)
          } else {
            toast.info(`「${city}」本地库暂未找到匹配的收藏地点，可直接在下方自由点选`)
          }
        }
      })
      .catch((err) => toast.error(err?.message || '加载城市 POI 失败'))
      .finally(() => setLoadingPois(false))
  }, [city])

  useEffect(() => {
    saveManualDraft({
      city,
      title,
      startDate,
      daysCount,
      targetBudget,
      transportation,
      activeDay,
      draftDays,
    })
  }, [activeDay, city, daysCount, draftDays, startDate, targetBudget, title, transportation])

  const selectedTotalCount = useMemo(
    () =>
      draftDays.reduce(
        (sum, d) => sum + d.attractionIds.length + (d.hotelId ? 1 : 0) + d.restaurantIds.length,
        0
      ),
    [draftDays]
  )

  const handleDaysChange = (nextCount: number) => {
    const safe = Math.min(Math.max(nextCount, 1), 7)
    setDaysCount(safe)
    setDraftDays((prev) => {
      const copy = [...prev]
      while (copy.length < safe) copy.push(emptyDay())
      return copy.slice(0, safe)
    })
    if (activeDay >= safe) setActiveDay(safe - 1)
  }

  const commitCitySwitch = (trimmed: string) => {
    setCity(trimmed)
    setCityInput(trimmed)
    setPoiFilter('')
    setDraftDays(Array.from({ length: daysCount }, () => emptyDay()))
    setActiveDay(0)
  }

  const requestCityChange = (nextCity: string) => {
    const trimmed = nextCity.trim()
    if (!trimmed || trimmed === city) return
    if (selectedTotalCount > 0) {
      setPendingCitySwitch(trimmed)
      return
    }
    commitCitySwitch(trimmed)
  }

  const filteredPois = useMemo(() => {
    const kw = poiFilter.trim().toLowerCase()
    return pois.filter((p) => {
      if (indoorOnly && p.isIndoor !== 1) return false
      if (!kw) return true
      return (
        p.name.toLowerCase().includes(kw) ||
        (p.address || '').toLowerCase().includes(kw) ||
        (p.tags || '').toLowerCase().includes(kw)
      )
    })
  }, [indoorOnly, poiFilter, pois])

  const attractions = useMemo(() => filteredPois.filter((p) => p.category === 'ATTRACTION'), [filteredPois])
  const hotels = useMemo(() => filteredPois.filter((p) => p.category === 'HOTEL'), [filteredPois])
  const restaurants = useMemo(() => filteredPois.filter((p) => p.category === 'RESTAURANT'), [filteredPois])

  const poiMap = useMemo(() => {
    const map = new Map<string, PoiSummary>()
    pois.forEach((p) => map.set(String(p.id), p))
    return map
  }, [pois])

  const currentDay = draftDays[activeDay] || emptyDay()

  const toggleAttraction = (poiId: number | string) => {
    setDraftDays((prev) =>
      prev.map((d, idx) => {
        if (idx !== activeDay) return d
        const exists = d.attractionIds.some((id) => String(id) === String(poiId))
        return {
          ...d,
          attractionIds: exists
            ? d.attractionIds.filter((id) => String(id) !== String(poiId))
            : [...d.attractionIds, poiId],
        }
      })
    )
  }

  const moveDraftAttraction = (idx: number, delta: number) => {
    setDraftDays((prev) =>
      prev.map((d, dayIdx) => {
        if (dayIdx !== activeDay) return d
        const target = idx + delta
        if (target < 0 || target >= d.attractionIds.length) return d
        const nextList = [...d.attractionIds]
        ;[nextList[idx], nextList[target]] = [nextList[target], nextList[idx]]
        return { ...d, attractionIds: nextList }
      })
    )
  }

  const selectHotel = (poiId: number | string) => {
    setDraftDays((prev) =>
      prev.map((d, idx) => (idx === activeDay ? { ...d, hotelId: String(d.hotelId) === String(poiId) ? null : poiId } : d))
    )
  }

  const toggleRestaurant = (poiId: number | string) => {
    setDraftDays((prev) =>
      prev.map((d, idx) => {
        if (idx !== activeDay) return d
        const exists = d.restaurantIds.some((id) => String(id) === String(poiId))
        if (!exists && d.restaurantIds.length >= 2) {
          toast.info('每天最多可选 2 家推荐餐饮')
          return d
        }
        return {
          ...d,
          restaurantIds: exists
            ? d.restaurantIds.filter((id) => String(id) !== String(poiId))
            : [...d.restaurantIds, poiId],
        }
      })
    )
  }

  const estimatedPreviewCost = useMemo(() => {
    let sum = 0
    draftDays.forEach((d) => {
      if (d.hotelId) {
        const h = poiMap.get(String(d.hotelId))
        sum += Number(h?.minPrice ?? h?.refPrice ?? 0)
      }
      d.restaurantIds.forEach((id) => {
        const r = poiMap.get(String(id))
        sum += Number(r?.refPrice ?? 80)
      })
      sum += transportation === '自驾' ? 160 : 45
    })
    return sum
  }, [draftDays, poiMap, transportation])

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!isAuthenticated) {
      toast.info('保存手动行程需要先登录，当前排程草稿已自动暂存')
      navigate('/login', { state: { from: '/?tab=manual' } })
      return
    }
    const hasAnyAttraction = draftDays.some((d) => d.attractionIds.length > 0)
    if (!hasAnyAttraction) {
      toast.error('请至少为某一天选择 1 个景点')
      return
    }
    setSubmitting(true)
    try {
      const saved = await createManualTripApi({
        title: title.trim() || `${city} ${daysCount} 日手动精选行程`,
        city,
        startDate,
        targetBudget: targetBudget ? Number(targetBudget) : null,
        transportation,
        accommodation: '自选酒店',
        days: draftDays.map((d) => ({
          city,
          attractionIds: d.attractionIds,
          hotelId: d.hotelId,
          restaurantIds: d.restaurantIds,
        })),
      })
      clearManualDraft()
      persistPlanToSession(
        {
          success: true,
          message: '手动行程已保存（零 AI 依赖）',
          plan_id: saved.planUid,
          data: saved.plan,
        },
        TRIP_PLANNING_MODES.AUTONOMOUS,
        saved.targetBudget ?? null,
        saved.review ?? null,
        0,
        'manual-ssm'
      )
      toast.success('手动行程已保存，正在打开结果页（支持路线绘制与一键预订）')
      navigate(`/result?plan_id=${encodeURIComponent(saved.planUid)}`)
    } catch (err: any) {
      toast.error(err?.message || '保存手动行程失败')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <form onSubmit={handleSubmit} className="space-y-5">
      {/* 基础参数分组卡 */}
      <div className="apple-card p-5">
        <div className="mb-4 flex flex-wrap items-center justify-between gap-2">
          <div>
            <div className="flex flex-wrap items-center gap-2">
              <h2 className="text-xl font-bold text-ink">自由排程工作台</h2>
              <Badge tone="success">零 AI 独立闭环</Badge>
            </div>
            <p className="mt-1 text-sm text-ink-secondary">
              自主点选城市景点、酒店与餐饮，提交后自动补全实时天气与高德站间通勤。
            </p>
          </div>
        </div>

        <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2 lg:grid-cols-5">
          <div>
            <Label htmlFor="m-city">目的地城市</Label>
            <Input
              id="m-city"
              list="manual-city-options"
              value={cityInput}
              onChange={(e) => setCityInput(e.target.value)}
              onBlur={() => {
                if (cityInput.trim() && cityInput.trim() !== city) requestCityChange(cityInput)
              }}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                  e.preventDefault()
                  requestCityChange(cityInput)
                }
              }}
              placeholder="如 西安、厦门"
            />
            <datalist id="manual-city-options">
              {cities.map((c) => (
                <option key={c.city} value={c.city} />
              ))}
              <option value="西安" />
              <option value="厦门" />
              <option value="上海" />
              <option value="重庆" />
              <option value="青岛" />
            </datalist>
          </div>
          <div>
            <Label htmlFor="m-days">游玩天数</Label>
            <DayCountInput id="m-days" value={daysCount} min={1} max={7} onChange={handleDaysChange} />
          </div>
          <div>
            <Label htmlFor="m-date">出发日期</Label>
            <Input id="m-date" type="date" value={startDate} onChange={(e) => setStartDate(e.target.value)} required />
          </div>
          <div>
            <Label htmlFor="m-budget">目标预算（元）</Label>
            <Input
              id="m-budget"
              type="number"
              min={100}
              value={targetBudget}
              onChange={(e) => setTargetBudget(e.target.value)}
            />
          </div>
          <div>
            <Label htmlFor="m-trans">市内交通</Label>
            <select
              id="m-trans"
              value={transportation}
              onChange={(e) => setTransportation(e.target.value)}
              className="tj-input"
            >
              <option value="公共交通">公共交通</option>
              <option value="自驾">自驾</option>
            </select>
          </div>
        </div>

        <div className="mt-3.5">
          <Label htmlFor="m-title">行程标题（可选）</Label>
          <Input
            id="m-title"
            value={title}
            onChange={(e) => setTitle(e.target.value)}
            placeholder={`例如：${city} ${daysCount} 日经典人文深度游`}
          />
        </div>
      </div>

      {/* 按天编排区 */}
      <div className="apple-card p-5">
        <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
          <div className="inline-flex flex-wrap items-center gap-1.5 rounded-[12px] bg-surface-soft/85 p-1">
            {draftDays.map((d, idx) => (
              <button
                key={idx}
                type="button"
                onClick={() => setActiveDay(idx)}
                className={cn(
                  'apple-press flex items-center gap-1.5 rounded-[9px] px-3 py-1.5 text-sm font-semibold',
                  activeDay === idx
                    ? 'bg-surface text-primary shadow-sm'
                    : 'text-ink-secondary hover:text-ink'
                )}
              >
                <AppIcon name="ri-calendar-event-line" size="xs" />
                第 {idx + 1} 天
                <span className="rounded-pill bg-primary-soft px-1.5 py-0 text-[11px] font-bold text-primary tabular-nums">
                  {d.attractionIds.length}
                </span>
              </button>
            ))}
          </div>

          <div className="text-sm font-semibold text-ink tabular-nums">
            当前估算：<span className="text-lg font-bold text-primary">¥{estimatedPreviewCost.toFixed(0)}</span>
            {targetBudget && Number(targetBudget) > 0 && (
              <span className="ml-1.5 text-xs text-ink-muted">/ 预算 ¥{targetBudget}</span>
            )}
            <span className="ml-2 text-xs font-normal text-ink-muted">（提交后按出发月份核验门票）</span>
          </div>
        </div>

        {/* 过滤条 */}
        <div className="mb-4 flex flex-wrap items-center gap-2.5">
          <div className="relative min-w-[220px] flex-1">
            <AppIcon
              name="ri-search-line"
              size="sm"
              className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-ink-muted"
            />
            <Input
              type="search"
              value={poiFilter}
              onChange={(e) => setPoiFilter(e.target.value)}
              placeholder={`在 ${city} 已加载的 ${pois.length} 个地点中过滤名称或地址…`}
              className="pl-9"
            />
          </div>
          <label className="apple-press flex h-10 cursor-pointer items-center gap-2 rounded-[12px] bg-surface-soft/85 px-3.5 text-sm font-semibold text-ink-secondary hover:text-ink">
            <input
              type="checkbox"
              checked={indoorOnly}
              onChange={(e) => setIndoorOnly(e.target.checked)}
              className="accent-primary"
            />
            <AppIcon name="ri-umbrella-line" size="sm" className="text-primary" />
            仅看室内
          </label>
          {(poiFilter || indoorOnly) && (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() => {
                setPoiFilter('')
                setIndoorOnly(false)
              }}
            >
              清空筛选
            </Button>
          )}
        </div>

        {loadingPois ? (
          <div className="flex items-center justify-center gap-2 py-12 text-ink-muted">
            <AppIcon name="ri-loader-4-line" size="md" spin />
            正在加载 {city} 景点与酒店库…
          </div>
        ) : (
          <div className="grid grid-cols-1 gap-5 lg:grid-cols-3">
            {/* 景点选择 */}
            <div className="space-y-2.5">
              <h3 className="flex items-center gap-1.5 text-base font-bold text-ink">
                <AppIcon name="ri-ancient-pavilion-line" size="md" className="text-primary" />
                1. 选择第 {activeDay + 1} 天景点（{attractions.length}）
              </h3>
              <div className="max-h-[360px] space-y-2 overflow-y-auto pr-1">
                {attractions.length === 0 ? (
                  <p className="rounded-[14px] border border-dashed border-line p-5 text-center text-xs text-ink-muted">
                    暂无匹配的景点，可调整过滤条件或更换城市
                  </p>
                ) : (
                  attractions.map((poi) => {
                    const selected = currentDay.attractionIds.some((id) => String(id) === String(poi.id))
                    return (
                      <button
                        key={poi.id}
                        type="button"
                        onClick={() => toggleAttraction(poi.id)}
                        className={cn(
                          'apple-press flex w-full items-start justify-between rounded-[14px] border p-3 text-left',
                          selected
                            ? 'border-primary/50 bg-primary-soft'
                            : 'border-line bg-surface hover:border-primary/35'
                        )}
                      >
                        <div className="min-w-0 pr-2">
                          <div className="flex items-center gap-1.5 font-semibold text-ink">
                            <span className="truncate">{poi.name}</span>
                            {poi.isIndoor === 1 && (
                              <AppIcon name="ri-umbrella-line" size="xs" className="text-[var(--apple-success-text)]" />
                            )}
                          </div>
                          <div className="mt-1 flex items-center gap-1 text-xs text-ink-muted">
                            <AppIcon name="ri-star-fill" size="xs" className="text-apple-orange" />
                            <span>{Number(poi.rating ?? 4.5).toFixed(1)} · 门票提交后按月核验</span>
                          </div>
                        </div>
                        <span
                          className={cn(
                            'mt-0.5 flex h-6 w-6 shrink-0 items-center justify-center rounded-full',
                            selected ? 'bg-primary text-white' : 'bg-surface-soft text-ink-muted'
                          )}
                        >
                          <AppIcon name={selected ? 'ri-check-line' : 'ri-add-line'} size="xs" />
                        </span>
                      </button>
                    )
                  })
                )}
              </div>
            </div>

            {/* 酒店选择 */}
            <div className="space-y-2.5">
              <h3 className="flex items-center gap-1.5 text-base font-bold text-ink">
                <AppIcon name="ri-hotel-bed-line" size="md" className="text-apple-indigo" />
                2. 选择当晚入住酒店（单选）
              </h3>
              <div className="max-h-[360px] space-y-2 overflow-y-auto pr-1">
                {hotels.length === 0 ? (
                  <p className="rounded-[14px] border border-dashed border-line p-5 text-center text-xs text-ink-muted">
                    暂无匹配的酒店
                  </p>
                ) : (
                  hotels.map((poi) => {
                    const selected = String(currentDay.hotelId) === String(poi.id)
                    return (
                      <button
                        key={poi.id}
                        type="button"
                        onClick={() => selectHotel(poi.id)}
                        className={cn(
                          'apple-press flex w-full items-start justify-between rounded-[14px] border p-3 text-left',
                          selected
                            ? 'border-primary/50 bg-primary-soft'
                            : 'border-line bg-surface hover:border-primary/35'
                        )}
                      >
                        <div className="min-w-0 pr-2">
                          <div className="truncate font-semibold text-ink">{poi.name}</div>
                          <div className="mt-1 text-xs text-ink-muted tabular-nums">
                            {(poi.minPrice ?? poi.refPrice) != null
                              ? `¥${Number(poi.minPrice ?? poi.refPrice).toFixed(0)}/晚 · `
                              : ''}
                            余房 {poi.totalAvailableStock ?? 0}
                          </div>
                        </div>
                        <span
                          className={cn(
                            'mt-0.5 flex h-6 w-6 shrink-0 items-center justify-center rounded-full',
                            selected ? 'bg-primary text-white' : 'bg-surface-soft text-ink-muted'
                          )}
                        >
                          <AppIcon name={selected ? 'ri-check-line' : 'ri-add-line'} size="xs" />
                        </span>
                      </button>
                    )
                  })
                )}
              </div>
            </div>

            {/* 餐饮选择 + 当日已选清单 */}
            <div className="space-y-3">
              <h3 className="flex items-center gap-1.5 text-base font-bold text-ink">
                <AppIcon name="ri-restaurant-line" size="md" className="text-apple-orange" />
                3. 选择餐饮（最多 2 家）
              </h3>
              <div className="max-h-[168px] space-y-2 overflow-y-auto pr-1">
                {restaurants.length === 0 ? (
                  <p className="rounded-[14px] border border-dashed border-line p-4 text-center text-xs text-ink-muted">
                    暂无匹配的餐厅
                  </p>
                ) : (
                  restaurants.map((poi) => {
                    const selected = currentDay.restaurantIds.some((id) => String(id) === String(poi.id))
                    return (
                      <button
                        key={poi.id}
                        type="button"
                        onClick={() => toggleRestaurant(poi.id)}
                        className={cn(
                          'apple-press flex w-full items-center justify-between rounded-[12px] border p-2.5 text-left text-sm',
                          selected
                            ? 'border-primary/50 bg-primary-soft'
                            : 'border-line bg-surface hover:border-primary/35'
                        )}
                      >
                        <span className="truncate font-medium text-ink">
                          {poi.name}
                          {poi.refPrice != null && Number(poi.refPrice) > 0 && (
                            <span className="ml-1.5 text-xs text-ink-muted tabular-nums">
                              人均 ¥{Number(poi.refPrice).toFixed(0)}
                            </span>
                          )}
                        </span>
                        <AppIcon
                          name={selected ? 'ri-check-line' : 'ri-add-line'}
                          size="sm"
                          className={selected ? 'text-primary' : 'text-ink-muted'}
                        />
                      </button>
                    )
                  })
                )}
              </div>

              <div className="rounded-[14px] bg-surface-soft/65 p-3.5">
                <div className="mb-2 flex items-center justify-between text-xs font-bold text-ink">
                  <span>第 {activeDay + 1} 天已选日程</span>
                  <button
                    type="button"
                    onClick={() =>
                      setDraftDays((prev) =>
                        prev.map((d, idx) => (idx === activeDay ? emptyDay() : d))
                      )
                    }
                    className="inline-flex items-center gap-1 text-[var(--apple-danger-text)] hover:underline"
                  >
                    <AppIcon name="ri-delete-bin-line" size="xs" /> 清空当天
                  </button>
                </div>

                {currentDay.attractionIds.length === 0 &&
                !currentDay.hotelId &&
                currentDay.restaurantIds.length === 0 ? (
                  <p className="text-xs text-ink-muted">请在左侧点选景点、酒店或餐饮。</p>
                ) : (
                  <div className="space-y-2 text-xs">
                    {currentDay.attractionIds.length > 0 && (
                      <ul className="space-y-1.5">
                        {currentDay.attractionIds.map((id, i) => (
                          <li
                            key={String(id)}
                            className="flex items-center justify-between gap-1 rounded-[10px] bg-surface px-2.5 py-1.5 text-ink-secondary shadow-sm"
                          >
                            <span className="truncate">
                              <strong className="text-primary">{i + 1}.</strong> {poiMap.get(String(id))?.name || id}
                            </span>
                            <span className="flex shrink-0 items-center gap-0.5">
                              <button
                                type="button"
                                disabled={i === 0}
                                onClick={() => moveDraftAttraction(i, -1)}
                                title="上移"
                                aria-label="上移景点"
                                className="rounded p-0.5 text-ink-muted hover:text-primary disabled:opacity-30"
                              >
                                <AppIcon name="ri-arrow-up-line" size="xs" />
                              </button>
                              <button
                                type="button"
                                disabled={i >= currentDay.attractionIds.length - 1}
                                onClick={() => moveDraftAttraction(i, 1)}
                                title="下移"
                                aria-label="下移景点"
                                className="rounded p-0.5 text-ink-muted hover:text-primary disabled:opacity-30"
                              >
                                <AppIcon name="ri-arrow-down-line" size="xs" />
                              </button>
                              <button
                                type="button"
                                onClick={() => toggleAttraction(id)}
                                title="移除"
                                aria-label="移除景点"
                                className="rounded p-0.5 text-ink-muted hover:text-[var(--apple-danger-text)]"
                              >
                                <AppIcon name="ri-close-line" size="xs" />
                              </button>
                            </span>
                          </li>
                        ))}
                      </ul>
                    )}

                    {currentDay.hotelId && (
                      <div className="flex items-center justify-between gap-2 rounded-[10px] bg-surface px-2.5 py-1.5 font-semibold text-primary shadow-sm">
                        <span className="truncate">
                          住宿：{poiMap.get(String(currentDay.hotelId))?.name || currentDay.hotelId}
                        </span>
                        <button
                          type="button"
                          onClick={() => selectHotel(currentDay.hotelId!)}
                          aria-label="移除已选酒店"
                          className="rounded p-0.5 text-ink-muted hover:text-[var(--apple-danger-text)]"
                        >
                          <AppIcon name="ri-close-line" size="xs" />
                        </button>
                      </div>
                    )}

                    {currentDay.restaurantIds.length > 0 && (
                      <ul className="space-y-1.5">
                        {currentDay.restaurantIds.map((id) => (
                          <li
                            key={`rest-${String(id)}`}
                            className="flex items-center justify-between gap-2 rounded-[10px] bg-surface px-2.5 py-1.5 text-ink-secondary shadow-sm"
                          >
                            <span className="truncate">
                              餐饮：{poiMap.get(String(id))?.name || id}
                            </span>
                            <button
                              type="button"
                              onClick={() => toggleRestaurant(id)}
                              aria-label="移除已选餐饮"
                              className="rounded p-0.5 text-ink-muted hover:text-[var(--apple-danger-text)]"
                            >
                              <AppIcon name="ri-close-line" size="xs" />
                            </button>
                          </li>
                        ))}
                      </ul>
                    )}
                  </div>
                )}
              </div>
            </div>
          </div>
        )}

        <div className="mt-5 flex flex-wrap items-center justify-between gap-3 border-t border-line pt-4">
          <p className="text-xs text-ink-muted">
            排程草稿自动保存在本机；提交后自动补全天气预报、计算站间交通并保存至「我的行程」。
          </p>
          <Button type="submit" size="lg" disabled={submitting}>
            <AppIcon name={submitting ? 'ri-loader-4-line' : 'ri-save-3-line'} size="md" spin={submitting} />
            {submitting ? '正在保存并补全天气…' : '创建并保存行程（零 AI）'}
          </Button>
        </div>
      </div>

      <ConfirmDialog
        open={pendingCitySwitch !== null}
        onOpenChange={(open) => {
          if (!open) {
            setPendingCitySwitch(null)
            setCityInput(city)
          }
        }}
        title={`切换到「${pendingCitySwitch}」？`}
        description={`切换目的地城市将清空当前已选的 ${selectedTotalCount} 项行程安排，确定继续吗？`}
        confirmText="确认切换"
        tone="warning"
        onConfirm={() => {
          if (pendingCitySwitch) commitCitySwitch(pendingCitySwitch)
          setPendingCitySwitch(null)
        }}
      />
    </form>
  )
}
