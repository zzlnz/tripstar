import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import { motion } from 'framer-motion'
import {
  Calendar,
  Car,
  Check,
  ChevronDown,
  ChevronUp,
  ClipboardPaste,
  Heart,
  Loader2,
  MapPin,
  Plus,
  RotateCcw,
  Sparkles,
  Star,
  TrainFront,
  Trash2,
  X,
} from 'lucide-react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Input, Label, Textarea } from '@/components/ui/form'
import DayCountInput from './DayCountInput'
import {
  clearAiPlanDraft,
  consumePendingTransfer,
  readAiPlanDraft,
  saveAiPlanDraft,
  TRANSFER_EVENT,
  type PendingPlanTransfer,
} from '@/lib/drafts'
import { importTextGuideApi } from '@/lib/ssmApi'
import { useWishlist, type WishlistItem } from '@/lib/wishlist'
import { cn } from '@/lib/utils'
import type { PlanDraftPreview } from './PlanPreviewCard'
import type { CityStay } from '@/types/trip'
import type { TripForm } from '@/types/planning'

interface PlanFormProps {
  submitting: boolean
  running?: boolean
  onSubmit: (form: TripForm) => void
  onReset?: () => void
  onPreviewChange?: (preview: PlanDraftPreview) => void
}

const INTERESTS = ['历史文化', '自然风光', '美食', '购物', '艺术', '休闲']
const HOT_CITIES = ['北京', '上海', '杭州', '成都', '西安', '厦门']
const BUDGET_PRESETS = [
  { label: '不限', value: '' },
  { label: '¥1500', value: '1500' },
  { label: '¥3000', value: '3000' },
  { label: '¥5000', value: '5000' },
  { label: '¥8000', value: '8000' },
] as const

const FREE_TEXT_QUICK_PRESETS = [
  '带爸妈少走路',
  '带娃亲子友好',
  '想住地铁站附近',
  '不吃辣',
  '深度慢游不赶路',
  '晚上逛夜市/清吧微醺',
  '避开人挤人',
] as const

const TRANSPORT_OPTIONS = [
  { value: '公共交通', label: '公共交通', Icon: TrainFront },
  { value: '打车', label: '打车', Icon: Car },
  { value: '自驾', label: '自驾', Icon: Car },
] as const

const ACCOMMODATION_TIERS = [
  {
    value: '平价/经济型',
    label: '平价 / 经济型（¥150–250）',
    brands: '优先连锁：汉庭、7天、锦江之星、如家、城市便捷、格林豪泰、尚客优、海友',
  },
  {
    value: '中端舒适',
    label: '中端舒适（¥250–450 · 推荐）',
    brands: '优先连锁：全季、维也纳、麗枫、喆啡、亚朵、桔子、如家商旅、希尔顿欢朋',
  },
  {
    value: '中高端/高端',
    label: '中高端 / 高端（¥450–900）',
    brands: '优先连锁：漫心、桔子水晶、和颐、璞隐、锦江都城、亚朵S、花间堂、希尔顿花园',
  },
  {
    value: '奢华五星',
    label: '奢华五星（¥900+）',
    brands: '优先连锁：丽思卡尔顿、瑞吉、柏悦、华尔道夫、洲际、索菲特、施柏阁、宋品',
  },
  {
    value: '特色民宿',
    label: '特色民宿 / 客栈',
    brands: '优先高评分精品民宿与特色客栈',
  },
] as const

const SPRING_PILL = { type: 'spring', stiffness: 460, damping: 34, mass: 0.75 } as const

const tomorrow = () => {
  const date = new Date()
  date.setDate(date.getDate() + 1)
  const yyyy = date.getFullYear()
  const mm = String(date.getMonth() + 1).padStart(2, '0')
  const dd = String(date.getDate()).padStart(2, '0')
  return `${yyyy}-${mm}-${dd}`
}

/** AI 行程规划表单（iOS Inset Grouped 三段式精致分组）：草稿暂存、想去清单带入与实时右侧预览同步。 */
export default function PlanForm({
  submitting,
  running = false,
  onSubmit,
  onReset,
  onPreviewChange,
}: PlanFormProps) {
  const initialDraft = useRef(readAiPlanDraft())

  const [cities, setCities] = useState<CityStay[]>(() => initialDraft.current?.cities ?? [{ city: '', days: 2 }])
  const [startDate, setStartDate] = useState(() => initialDraft.current?.startDate || tomorrow())
  const [budget, setBudget] = useState(() => initialDraft.current?.budget ?? '')
  const [transportation, setTransportation] = useState(() => initialDraft.current?.transportation || '公共交通')
  const [accommodation, setAccommodation] = useState(() => initialDraft.current?.accommodation || '中端舒适')
  const [preferences, setPreferences] = useState<string[]>(
    () => initialDraft.current?.preferences ?? ['历史文化', '美食']
  )
  const [freeText, setFreeText] = useState(() => initialDraft.current?.freeText ?? '')
  const [mustSee, setMustSee] = useState<string[]>(() => initialDraft.current?.mustSee ?? [])
  const [wishlistBannerCount, setWishlistBannerCount] = useState<number | null>(null)
  const [wishlistPickerOpen, setWishlistPickerOpen] = useState(false)
  const [pickerSelectedIds, setPickerSelectedIds] = useState<string[]>([])
  const [xhsImportOpen, setXhsImportOpen] = useState(false)
  const [xhsRawText, setXhsRawText] = useState('')
  const [xhsExtracting, setXhsExtracting] = useState(false)
  const wishlist = useWishlist()

  const dateId = useId()
  const budgetId = useId()
  const accId = useId()
  const accHintId = useId()
  const freeTextId = useId()

  useEffect(() => {
    onPreviewChange?.({
      cities,
      startDate,
      budget,
      transportation,
      accommodation,
      preferences,
      mustSee,
      freeText,
    })
  }, [cities, startDate, budget, transportation, accommodation, preferences, mustSee, freeText, onPreviewChange])

  const applyWishlistItems = useCallback((items: WishlistItem[], replaceCities: boolean) => {
    if (!items.length) return
    const cityCounts = new Map<string, number>()
    const nextNames: string[] = []
    items.forEach((item) => {
      if (item.city) cityCounts.set(item.city, (cityCounts.get(item.city) || 0) + 1)
      if (item.name && item.name.trim()) nextNames.push(item.name.trim())
    })
    const derivedCities: CityStay[] = Array.from(cityCounts.entries())
      .slice(0, 5)
      .map(([cityName, count]) => ({
        city: cityName,
        days: Math.min(4, Math.max(1, Math.ceil(count / 2))),
      }))
    if (derivedCities.length > 0) {
      setCities((prev) => {
        if (replaceCities) return derivedCities
        const filled = prev.filter((c) => c.city.trim())
        if (filled.length === 0) return derivedCities
        const merged = [...filled]
        derivedCities.forEach((dc) => {
          if (!merged.some((c) => c.city.trim() === dc.city) && merged.length < 5) {
            merged.push(dc)
          }
        })
        return merged
      })
    }
    setMustSee((prev) => Array.from(new Set([...prev, ...nextNames])).slice(0, 12))
    setWishlistBannerCount(items.length)
  }, [])

  const applyTransfer = useCallback(
    (transfer: PendingPlanTransfer) => {
      if (!transfer.items.length) return
      applyWishlistItems(transfer.items, true)
      const totalDaysEst = Array.from(
        transfer.items.reduce((map, item) => {
          if (item.city) map.set(item.city, (map.get(item.city) || 0) + 1)
          return map
        }, new Map<string, number>()).values()
      ).reduce((sum, cnt) => sum + Math.min(4, Math.max(1, Math.ceil(cnt / 2))), 0)
      if (totalDaysEst > 0) {
        setBudget(String(totalDaysEst * 1200))
      }
    },
    [applyWishlistItems]
  )

  useEffect(() => {
    const initialTransfer = consumePendingTransfer('form')
    if (initialTransfer) applyTransfer(initialTransfer)

    const handleTransferEvent = () => {
      const pending = consumePendingTransfer('form')
      if (pending) applyTransfer(pending)
    }
    window.addEventListener(TRANSFER_EVENT, handleTransferEvent)
    return () => window.removeEventListener(TRANSFER_EVENT, handleTransferEvent)
  }, [applyTransfer])

  useEffect(() => {
    const timer = window.setTimeout(() => {
      saveAiPlanDraft({
        cities,
        startDate,
        budget,
        transportation,
        accommodation,
        preferences,
        freeText,
        mustSee,
      })
    }, 250)
    return () => window.clearTimeout(timer)
  }, [cities, startDate, budget, transportation, accommodation, preferences, freeText, mustSee])

  const wishlistByCity = useMemo(() => {
    const groups = new Map<string, WishlistItem[]>()
    wishlist.items.forEach((item) => {
      const c = item.city || '未指定城市'
      const list = groups.get(c) || []
      list.push(item)
      groups.set(c, list)
    })
    return Array.from(groups.entries())
  }, [wishlist.items])

  const togglePickerItem = (id: string) => {
    setPickerSelectedIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const togglePickerCity = (cityItems: WishlistItem[]) => {
    const ids = cityItems.map((i) => i.id)
    const allChecked = ids.every((id) => pickerSelectedIds.includes(id))
    if (allChecked) {
      setPickerSelectedIds((prev) => prev.filter((id) => !ids.includes(id)))
    } else {
      setPickerSelectedIds((prev) => Array.from(new Set([...prev, ...ids])))
    }
  }

  const togglePickerAll = () => {
    if (pickerSelectedIds.length === wishlist.items.length) {
      setPickerSelectedIds([])
    } else {
      setPickerSelectedIds(wishlist.items.map((i) => i.id))
    }
  }

  const applyPickedWishlist = () => {
    const picked = wishlist.items.filter((i) => pickerSelectedIds.includes(i.id))
    if (picked.length === 0) {
      toast.warning('请先勾选至少一个想去地点')
      return
    }
    applyWishlistItems(picked, false)
    setWishlistPickerOpen(false)
    setPickerSelectedIds([])
    toast.success(`已将 ${picked.length} 个想去地点设为高优先级必去`)
  }

  const selectedTierMeta = useMemo(
    () => ACCOMMODATION_TIERS.find((t) => t.value === accommodation) ?? ACCOMMODATION_TIERS[1],
    [accommodation]
  )

  const filledCities = useMemo(() => cities.filter((item) => item.city.trim()), [cities])
  const totalDays = filledCities.reduce((sum, item) => sum + (Number(item.days) || 1), 0)

  const updateCity = (index: number, patch: Partial<CityStay>) => {
    setCities((prev) => prev.map((item, idx) => (idx === index ? { ...item, ...patch } : item)))
  }

  const addCity = () => {
    if (cities.length >= 5) return
    setCities((prev) => [...prev, { city: '', days: 2 }])
  }

  const removeCity = (index: number) => {
    setCities((prev) => (prev.length <= 1 ? prev : prev.filter((_, idx) => idx !== index)))
  }

  const pickHotCity = (cityName: string) => {
    setCities((prev) => {
      const already = prev.some((c) => c.city.trim() === cityName)
      if (already) return prev
      const emptyIdx = prev.findIndex((c) => !c.city.trim())
      if (emptyIdx >= 0) {
        return prev.map((c, idx) => (idx === emptyIdx ? { ...c, city: cityName } : c))
      }
      if (prev.length >= 5) {
        toast.info('单次最多支持 5 个串联城市')
        return prev
      }
      return [...prev, { city: cityName, days: 2 }]
    })
  }

  const togglePreference = (value: string) => {
    setPreferences((prev) => (prev.includes(value) ? prev.filter((item) => item !== value) : [...prev, value]))
  }

  const resetForm = () => {
    setCities([{ city: '', days: 2 }])
    setStartDate(tomorrow())
    setBudget('')
    setTransportation('公共交通')
    setAccommodation('中端舒适')
    setPreferences(['历史文化', '美食'])
    setFreeText('')
    setMustSee([])
    setWishlistBannerCount(null)
    setPickerSelectedIds([])
    clearAiPlanDraft()
    onReset?.()
    toast.success(running ? '已中止当前生成并重置表单' : '已重置规划表单')
  }

  const handleImportXhsNote = async () => {
    const raw = xhsRawText.trim()
    if (!raw) {
      toast.warning('请先粘贴一段小红书笔记或收藏攻略文本')
      return
    }
    setXhsExtracting(true)
    try {
      const hintCity = filledCities[0]?.city?.trim() || undefined
      const data = await importTextGuideApi({ cityHint: hintCity, rawText: raw })
      if (data.detectedCity) {
        setCities((prev) => {
          const hasAny = prev.some((c) => c.city.trim())
          if (!hasAny) {
            return [{ city: data.detectedCity, days: Math.max(1, Math.min(15, data.suggestedDays || 2)) }]
          }
          const exists = prev.some((c) => c.city.trim() === data.detectedCity)
          if (exists) return prev
          return prev.length < 5
            ? [...prev, { city: data.detectedCity, days: Math.max(1, Math.min(15, data.suggestedDays || 2)) }]
            : prev
        })
      }
      const names = data.places.map((p) => p.name).filter(Boolean).slice(0, 8)
      if (names.length > 0) {
        const snippet = `小红书攻略必去：${names.join('、')}`
        setFreeText((prev) => (prev.trim() ? `${prev.trim()}；${snippet}` : snippet))
      }
      setXhsRawText('')
      setXhsImportOpen(false)
      toast.success(
        `已识别 ${data.detectedCity} 攻略（高德核验 ${data.verifiedCount}/${data.places.length} 个地点并沉淀至活水库），已自动填入补充要求`
      )
    } catch (err: any) {
      toast.error(err?.message || '提取失败，请检查粘贴文本或稍后重试')
    } finally {
      setXhsExtracting(false)
    }
  }

  const submit = () => {
    if (filledCities.length === 0) {
      toast.error('请至少填写一个目的地城市')
      return
    }
    if (!startDate) {
      toast.error('请选择出发日期')
      return
    }
    if (totalDays > 15) {
      toast.warning('单次行程最多支持 15 天')
      return
    }
    const budgetValue = Number(budget)
    onSubmit({
      cities: filledCities.map((item) => ({
        city: item.city.trim(),
        days: Math.max(1, Math.min(15, Number(item.days) || 1)),
      })),
      start_date: startDate,
      budget: budgetValue > 0 ? budgetValue : null,
      transportation,
      accommodation,
      preferences,
      free_text_input: freeText.trim(),
      must_see: mustSee,
    })
  }

  return (
    <div className="space-y-6">
      {wishlistBannerCount !== null && (
        <div className="flex items-center justify-between gap-2 rounded-[18px] border border-apple-pink/20 bg-[var(--apple-pink-soft)] px-4 py-3 text-[13px] text-apple-pink">
          <span className="inline-flex items-center gap-2 font-medium">
            <Heart className="h-4 w-4 shrink-0" fill="currentColor" />
            已从「想去清单」带入 {wishlistBannerCount} 个高优先级必去地点，系统将优先顺路排入。
          </span>
          <button
            type="button"
            onClick={() => setWishlistBannerCount(null)}
            aria-label="关闭想去清单提示"
            className="apple-press flex h-6 w-6 items-center justify-center rounded-full hover:bg-surface/60"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {/* 分组一：目的地与出发日期 */}
      <div className="space-y-2">
        <div className="flex items-center justify-between px-1">
          <span className="apple-section-kicker">01 · 目的地与日程</span>
          <span className="text-[12px] font-medium text-ink-muted tabular-nums">
            共 {totalDays} 天{filledCities.length > 1 ? ` · ${filledCities.length} 个城市` : ''}
          </span>
        </div>

        <section className="apple-group overflow-hidden">
          <div className="divide-y divide-line">
            {/* 热门城市快捷选 */}
            <div className="p-5 sm:px-6">
              <div className="flex flex-wrap items-center gap-2">
                <span className="inline-flex items-center gap-1.5 text-[12px] font-medium text-ink-muted">
                  <MapPin className="h-3.5 w-3.5 text-primary" strokeWidth={2} />
                  热门灵感
                </span>
                {HOT_CITIES.map((cityName) => {
                  const active = cities.some((c) => c.city.trim() === cityName)
                  return (
                    <button
                      key={cityName}
                      type="button"
                      onClick={() => pickHotCity(cityName)}
                      className={cn(
                        'apple-press rounded-pill px-3 py-1 text-[12px] font-medium transition-colors',
                        active
                          ? 'bg-primary text-white shadow-[0_1px_3px_rgba(0,122,255,0.28)]'
                          : 'bg-surface-soft text-ink-secondary hover:bg-ink/[0.08] hover:text-ink dark:hover:bg-white/[0.12]'
                      )}
                    >
                      {cityName}
                    </button>
                  )
                })}
              </div>

              {/* 城市与天数行 */}
              <div className="mt-4 space-y-2.5">
                {cities.map((item, index) => (
                  <div key={index} className="flex items-center gap-2.5">
                    <Input
                      value={item.city}
                      onChange={(event) => updateCity(index, { city: event.target.value })}
                      placeholder="输入城市名，例如 北京、杭州、京都"
                      aria-label={`第 ${index + 1} 个目的地城市`}
                      className="h-11 flex-1 rounded-[14px] px-3.5 text-[14px]"
                    />
                    <div className="flex items-center gap-1.5">
                      <DayCountInput
                        value={item.days}
                        min={1}
                        max={15}
                        onChange={(days) => updateCity(index, { days })}
                        ariaLabel={`第 ${index + 1} 个城市游玩天数`}
                        className="h-11 w-20 rounded-[14px] text-center text-[14px] font-medium tabular-nums"
                      />
                      <span className="text-[13px] font-medium text-ink-secondary">天</span>
                    </div>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      onClick={() => removeCity(index)}
                      disabled={cities.length <= 1}
                      title="删除城市"
                      aria-label="删除城市"
                      className="h-9 w-9 text-ink-muted hover:text-apple-red"
                    >
                      <Trash2 className="h-4 w-4" strokeWidth={1.85} />
                    </Button>
                  </div>
                ))}
              </div>
            </div>

            {/* 底部串联城市 + 出发日期行 */}
            <div className="flex flex-wrap items-center justify-between gap-4 bg-surface-soft/30 px-5 py-4 sm:px-6">
              <button
                type="button"
                onClick={addCity}
                disabled={cities.length >= 5}
                className="apple-press inline-flex items-center gap-1.5 rounded-pill bg-primary-soft px-3.5 py-1.5 text-[13px] font-semibold text-primary transition-colors hover:bg-primary/15 disabled:opacity-40"
              >
                <Plus className="h-3.5 w-3.5" strokeWidth={2.2} />
                加一个串联城市
              </button>

              <div className="flex w-full items-center gap-2.5 sm:w-auto">
                <Label
                  htmlFor={dateId}
                  className="mb-0 inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap text-[13px] font-medium text-ink-secondary"
                >
                  <Calendar className="h-3.5 w-3.5 text-ink-muted" strokeWidth={1.9} />
                  出发日期
                </Label>
                <Input
                  id={dateId}
                  type="date"
                  value={startDate}
                  onChange={(event) => setStartDate(event.target.value)}
                  className="h-10 w-full rounded-[12px] sm:w-44"
                />
              </div>
            </div>
          </div>
        </section>
      </div>

      {/* 分组二：预算、交通与住宿 */}
      <div className="space-y-2">
        <div className="px-1">
          <span className="apple-section-kicker">02 · 预算与出行方式</span>
        </div>

        <section className="apple-group overflow-hidden">
          <div className="divide-y divide-line">
            <div className="grid gap-5 p-5 sm:grid-cols-2 sm:px-6">
              <div>
                <Label htmlFor={budgetId} className="text-[13px] font-medium text-ink-secondary">
                  总预算（元，可留空）
                </Label>
                <Input
                  id={budgetId}
                  type="number"
                  min={300}
                  value={budget}
                  onChange={(event) => setBudget(event.target.value)}
                  placeholder="例如 4000"
                  className="h-11 rounded-[14px] px-3.5 tabular-nums"
                />
                <div className="mt-2.5 flex flex-wrap gap-1.5">
                  {BUDGET_PRESETS.map((preset) => (
                    <button
                      key={preset.label}
                      type="button"
                      onClick={() => setBudget(preset.value)}
                      className={cn(
                        'apple-press rounded-pill px-2.5 py-0.5 text-[11px] font-semibold tabular-nums transition-colors',
                        budget === preset.value
                          ? 'bg-primary text-white shadow-sm'
                          : 'bg-surface-soft text-ink-secondary hover:text-ink'
                      )}
                    >
                      {preset.label}
                    </button>
                  ))}
                </div>
              </div>

              <div>
                <Label className="text-[13px] font-medium text-ink-secondary">交通方式</Label>
                <div
                  className="grid grid-cols-3 gap-1 rounded-[14px] bg-surface-soft p-1"
                  role="radiogroup"
                  aria-label="交通方式"
                >
                  {TRANSPORT_OPTIONS.map(({ value, label, Icon }) => {
                    const active = transportation === value
                    return (
                      <button
                        key={value}
                        type="button"
                        role="radio"
                        aria-checked={active}
                        onClick={() => setTransportation(value)}
                        className={cn(
                          'relative flex h-9 items-center justify-center gap-1 rounded-[10px] text-[12px] font-semibold transition-colors',
                          active ? 'text-ink' : 'text-ink-secondary hover:text-ink'
                        )}
                      >
                        {active && (
                          <motion.span
                            layoutId="transport-segment-pill"
                            transition={SPRING_PILL}
                            className="absolute inset-0 rounded-[10px] bg-surface shadow-[0_1px_3px_rgba(0,0,0,0.08)] dark:bg-surface-elevated"
                          />
                        )}
                        <Icon
                          className={cn('relative z-10 h-3.5 w-3.5', active ? 'text-primary' : 'text-ink-muted')}
                          strokeWidth={2}
                        />
                        <span className="relative z-10">{label}</span>
                      </button>
                    )
                  })}
                </div>
              </div>
            </div>

            <div className="p-5 sm:px-6">
              <Label htmlFor={accId} className="text-[13px] font-medium text-ink-secondary">
                住宿档次（优先知名连锁）
              </Label>
              <select
                id={accId}
                name="accommodation"
                aria-describedby={accHintId}
                value={accommodation}
                onChange={(event) => setAccommodation(event.target.value)}
                className="tj-input h-11 rounded-[14px] px-3.5"
              >
                {ACCOMMODATION_TIERS.map((tier) => (
                  <option key={tier.value} value={tier.value}>
                    {tier.label}
                  </option>
                ))}
              </select>
              <p id={accHintId} className="mt-2 text-[12px] leading-relaxed text-ink-muted">
                {selectedTierMeta.brands}
              </p>
            </div>
          </div>
        </section>
      </div>

      {/* 分组三：兴趣偏好、必去地点与个性化要求 */}
      <div className="space-y-2">
        <div className="px-1">
          <span className="apple-section-kicker">03 · 兴趣与个性化要求</span>
        </div>

        <section className="apple-group overflow-hidden">
          <div className="divide-y divide-line">
            <div className="p-5 sm:px-6">
              <Label className="text-[13px] font-medium text-ink-secondary">兴趣方向（可多选）</Label>
              <div className="flex flex-wrap gap-2">
                {INTERESTS.map((interest) => {
                  const active = preferences.includes(interest)
                  return (
                    <button
                      key={interest}
                      type="button"
                      onClick={() => togglePreference(interest)}
                      className={cn(
                        'apple-press inline-flex items-center gap-1.5 rounded-pill px-3.5 py-1.5 text-[13px] font-medium transition-colors',
                        active
                          ? 'bg-primary text-white shadow-[0_1px_3px_rgba(0,122,255,0.28)]'
                          : 'bg-surface-soft text-ink-secondary hover:bg-ink/[0.08] hover:text-ink dark:hover:bg-white/[0.12]'
                      )}
                    >
                      {active && <Check className="h-3.5 w-3.5" strokeWidth={2.4} />}
                      {interest}
                    </button>
                  )
                })}
              </div>
            </div>

            {(wishlist.items.length > 0 || mustSee.length > 0) && (
              <div className="space-y-3 bg-surface-soft/35 p-5 sm:px-6">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="inline-flex items-center gap-1.5 text-[13px] font-semibold text-ink">
                    <Heart className="h-3.5 w-3.5 text-apple-pink" fill="currentColor" />
                    高优先级必去地点
                    {mustSee.length > 0 && (
                      <span className="rounded-pill bg-primary-soft px-2 py-0.5 text-[11px] font-semibold text-primary">
                        已设 {mustSee.length} 处
                      </span>
                    )}
                  </span>
                  {wishlist.items.length > 0 && (
                    <button
                      type="button"
                      onClick={() => {
                        setWishlistPickerOpen((open) => {
                          const next = !open
                          if (next && pickerSelectedIds.length === 0) {
                            const activeCities = new Set(filledCities.map((c) => c.city.trim()))
                            const matched = wishlist.items.filter((i) => activeCities.has(i.city))
                            if (matched.length > 0) {
                              setPickerSelectedIds(matched.map((i) => i.id))
                            }
                          }
                          return next
                        })
                      }}
                      className="apple-press inline-flex items-center gap-1 rounded-pill border border-line bg-surface px-3 py-1 text-[12px] font-semibold text-primary shadow-sm hover:border-primary/30"
                    >
                      从想去清单挑选（{wishlist.items.length}）
                      {wishlistPickerOpen ? (
                        <ChevronUp className="h-3.5 w-3.5" />
                      ) : (
                        <ChevronDown className="h-3.5 w-3.5" />
                      )}
                    </button>
                  )}
                </div>

                {mustSee.length > 0 && (
                  <div className="flex flex-wrap gap-1.5">
                    {mustSee.map((name) => (
                      <span
                        key={name}
                        className="inline-flex items-center gap-1 rounded-pill bg-[var(--apple-orange-soft)] px-2.5 py-1 text-[12px] font-semibold text-[var(--apple-warning-text)]"
                      >
                        <Star className="h-3 w-3" fill="currentColor" />
                        {name}
                        <button
                          type="button"
                          aria-label={`移除必去地点 ${name}`}
                          onClick={() => setMustSee((prev) => prev.filter((item) => item !== name))}
                          className="rounded-full p-0.5 hover:bg-black/10"
                        >
                          <X className="h-3 w-3" />
                        </button>
                      </span>
                    ))}
                  </div>
                )}

                {wishlistPickerOpen && wishlist.items.length > 0 && (
                  <div className="space-y-3 rounded-[16px] border border-line bg-surface p-4 shadow-sm">
                    <div className="flex items-center justify-between text-[12px]">
                      <span className="text-ink-muted">按城市批量选或单独勾选加入高优先级必去：</span>
                      <button
                        type="button"
                        onClick={togglePickerAll}
                        className="font-semibold text-primary hover:underline"
                      >
                        {pickerSelectedIds.length === wishlist.items.length ? '取消全选' : '全选全部'}
                      </button>
                    </div>
                    <div className="max-h-48 space-y-2.5 overflow-y-auto pr-1">
                      {wishlistByCity.map(([cityName, cityItems]) => {
                        const allCityChecked = cityItems.every((i) => pickerSelectedIds.includes(i.id))
                        return (
                          <div key={cityName} className="space-y-1.5">
                            <div className="flex items-center justify-between">
                              <span className="text-[12px] font-semibold text-ink-secondary">
                                {cityName}（{cityItems.length}）
                              </span>
                              <button
                                type="button"
                                onClick={() => togglePickerCity(cityItems)}
                                className="text-[11px] font-semibold text-primary hover:underline"
                              >
                                {allCityChecked ? '取消该城' : `选 ${cityName} 全部`}
                              </button>
                            </div>
                            <div className="flex flex-wrap gap-1.5">
                              {cityItems.map((item) => {
                                const checked = pickerSelectedIds.includes(item.id)
                                return (
                                  <label
                                    key={item.id}
                                    className={cn(
                                      'inline-flex cursor-pointer items-center gap-1.5 rounded-pill px-2.5 py-1 text-[12px] transition',
                                      checked
                                        ? 'bg-primary-soft font-semibold text-primary'
                                        : 'bg-surface-soft text-ink-secondary hover:text-ink'
                                    )}
                                  >
                                    <input
                                      type="checkbox"
                                      checked={checked}
                                      onChange={() => togglePickerItem(item.id)}
                                      className="h-3.5 w-3.5 accent-primary"
                                    />
                                    <span>{item.name}</span>
                                  </label>
                                )
                              })}
                            </div>
                          </div>
                        )
                      })}
                    </div>
                    <div className="flex items-center justify-end gap-2 border-t border-line pt-3">
                      <Button type="button" size="sm" variant="ghost" onClick={() => setWishlistPickerOpen(false)}>
                        取消
                      </Button>
                      <Button
                        type="button"
                        size="sm"
                        disabled={pickerSelectedIds.length === 0}
                        onClick={applyPickedWishlist}
                      >
                        设为高优先级必去（{pickerSelectedIds.length}）
                      </Button>
                    </div>
                  </div>
                )}
              </div>
            )}

            <div className="p-5 sm:px-6">
              <div className="mb-2 flex items-center justify-between gap-2">
                <Label htmlFor={freeTextId} className="mb-0 text-[13px] font-medium text-ink-secondary">
                  补充要求（可选）
                </Label>
                <button
                  type="button"
                  onClick={() => setXhsImportOpen((open) => !open)}
                  className="apple-press inline-flex items-center gap-1 rounded-pill bg-primary-soft px-2.5 py-1 text-[12px] font-semibold text-primary hover:bg-primary/15"
                >
                  <ClipboardPaste className="h-3.5 w-3.5" strokeWidth={2} />
                  粘贴小红书攻略提取
                  {xhsImportOpen ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
                </button>
              </div>
              <Textarea
                id={freeTextId}
                value={freeText}
                onChange={(event) => setFreeText(event.target.value)}
                placeholder="例如：带爸妈少走路、晚上想去清吧微醺 23:00 再回酒店、不吃辣、想住地铁站附近"
                className="rounded-[14px] px-3.5 py-3"
              />
              <div className="mt-2.5 flex flex-wrap items-center gap-1.5">
                <span className="mr-0.5 text-[11px] font-medium text-ink-muted">快捷填入：</span>
                {FREE_TEXT_QUICK_PRESETS.map((preset) => {
                  const selected = freeText
                    .split(/[、，,\n]+/)
                    .map((part) => part.trim())
                    .includes(preset)
                  return (
                    <button
                      key={preset}
                      type="button"
                      onClick={() => {
                        setFreeText((prev) => {
                          const parts = prev
                            .split(/[、，,\n]+/)
                            .map((part) => part.trim())
                            .filter(Boolean)
                          if (parts.includes(preset)) {
                            return parts.filter((part) => part !== preset).join('、')
                          }
                          return [...parts, preset].join('、')
                        })
                      }}
                      className={cn(
                        'apple-press inline-flex items-center gap-1 rounded-pill px-2.5 py-1 text-[12px] transition',
                        selected
                          ? 'bg-primary-soft font-semibold text-primary'
                          : 'bg-surface-soft text-ink-secondary hover:bg-surface-muted hover:text-ink'
                      )}
                    >
                      {selected ? (
                        <Check className="h-3 w-3" strokeWidth={2.5} />
                      ) : (
                        <Plus className="h-3 w-3" strokeWidth={2} />
                      )}
                      <span>{preset}</span>
                    </button>
                  )
                })}
              </div>
              {xhsImportOpen && (
                <div className="mt-3 rounded-[16px] border border-dashed border-primary/35 bg-surface-soft/55 p-4">
                  <p className="mb-2 text-[12px] text-ink-secondary">
                    快速粘贴小红书 / 知乎攻略片段，系统将自动提取并核验坐标，填为必去补充要求。
                  </p>
                  <Textarea
                    value={xhsRawText}
                    onChange={(event) => setXhsRawText(event.target.value)}
                    placeholder="粘贴小红书攻略原文，例如：杭州2天慢游！Day1 西湖→灵隐寺→茶人村，晚上去西湖边清吧微醺…"
                    className="min-h-[84px] rounded-[12px] text-[12px]"
                  />
                  <div className="mt-3 flex items-center justify-end gap-2">
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() => {
                        setXhsImportOpen(false)
                        setXhsRawText('')
                      }}
                    >
                      收起
                    </Button>
                    <Button type="button" size="sm" onClick={handleImportXhsNote} disabled={xhsExtracting}>
                      {xhsExtracting ? (
                        <Loader2 className="h-3.5 w-3.5 animate-spin" />
                      ) : (
                        <Sparkles className="h-3.5 w-3.5" />
                      )}
                      {xhsExtracting ? '正在提取核验…' : '提取并填入规划'}
                    </Button>
                  </div>
                </div>
              )}
            </div>
          </div>
        </section>
      </div>

      {/* 底部主操作栏 */}
      <div className="flex items-center gap-3 pt-1">
        <button
          type="button"
          onClick={submit}
          disabled={submitting}
          className="apple-press inline-flex h-[52px] flex-1 items-center justify-center gap-2 rounded-[16px] bg-primary px-6 text-[16px] font-semibold tracking-[-0.01em] text-white shadow-[0_6px_20px_rgba(0,122,255,0.28),inset_0_1px_0_rgba(255,255,255,0.24)] transition-all hover:bg-primary-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40 focus-visible:ring-offset-2 disabled:pointer-events-none disabled:opacity-50"
        >
          {submitting ? (
            <Loader2 className="h-5 w-5 animate-spin" strokeWidth={2.2} />
          ) : (
            <Sparkles className="h-5 w-5" strokeWidth={2.1} />
          )}
          <span>{submitting ? '正在创建规划任务…' : '生成智能行程'}</span>
        </button>

        <button
          type="button"
          onClick={resetForm}
          disabled={submitting}
          title="清空表单草稿"
          className="apple-press inline-flex h-[52px] items-center justify-center gap-1.5 rounded-[16px] border border-line bg-surface px-5 text-[14px] font-semibold text-ink-secondary shadow-sm transition-colors hover:border-line-strong hover:text-ink disabled:pointer-events-none disabled:opacity-45"
        >
          <RotateCcw className="h-4 w-4" strokeWidth={2} />
          <span>重置</span>
        </button>
      </div>
    </div>
  )
}
