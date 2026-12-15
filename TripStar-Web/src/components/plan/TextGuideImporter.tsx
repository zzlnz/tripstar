import { useState } from 'react'
import { toast } from 'sonner'
import QualityReviewCard from '@/components/result/QualityReviewCard'
import { Button } from '@/components/ui/button'
import { Badge, Input, Label, Textarea } from '@/components/ui/form'
import DayCountInput from './DayCountInput'
import { AppIcon } from '@/components/ui/icon'
import { createPlanningJob } from '@/lib/api'
import { importTextGuideApi } from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import { useWishlist } from '@/lib/wishlist'
import type { ExtractedPlace, GuideImportResponse } from '@/types/ssm'

const SAMPLE_GUIDES = [
  {
    label: '西安 2日精华攻略',
    city: '西安',
    text: `西安2天不走回头路攻略！第一次去照着走就行：
Day1：陕西历史博物馆 → 大雁塔 → 长安十二时辰主题街区 → 大唐不夜城（夜景超绝）
Day2：西安城墙（永宁门上） → 钟楼 → 回民街吃羊肉泡馍与肉夹馍 → 大唐芙蓉园`,
  },
  {
    label: '厦门 2日海滨慢游',
    city: '厦门',
    text: `厦门周末2天松弛感路线：
Day1：鼓浪屿（菽庄花园、日光岩）→ 中山路步行街 → 八市海鲜市场
Day2：南普陀寺 → 厦门大学 → 沙坡尾艺术西区 → 曾厝垵看日落`,
  },
]

const ACCOMMODATION_OPTIONS = ['平价/经济型', '中端舒适', '中高端/高端', '奢华五星', '特色民宿']

const tomorrowIso = () => {
  const date = new Date(Date.now() + 86400_000)
  return date.toISOString().slice(0, 10)
}

const categoryLabel = (cat: string) => {
  if (cat === 'HOTEL') return '酒店'
  if (cat === 'RESTAURANT') return '餐饮'
  return '景点'
}

interface TextGuideImporterProps {
  onPlanJobCreated: (jobId: string) => void
}

/** 攻略提取器：粘贴任意游记文本 -> 识别地点并校验实景与坐标 -> 调整参数后加入清单或一键顺路排程。 */
export default function TextGuideImporter({ onPlanJobCreated }: TextGuideImporterProps) {
  const [cityHint, setCityHint] = useState('')
  const [rawText, setRawText] = useState('')
  const [extracting, setExtracting] = useState(false)
  const [planning, setPlanning] = useState(false)
  const [result, setResult] = useState<GuideImportResponse | null>(null)
  const [selectedNames, setSelectedNames] = useState<string[]>([])
  const [reviewExpanded, setReviewExpanded] = useState(true)

  const [startDate, setStartDate] = useState(tomorrowIso)
  const [daysCount, setDaysCount] = useState(2)
  const [budget, setBudget] = useState('')
  const [accommodation, setAccommodation] = useState('中端舒适')

  const { addMany } = useWishlist()

  const handleExtract = async (e?: React.FormEvent) => {
    e?.preventDefault()
    if (!rawText.trim()) {
      toast.warning('请先粘贴攻略文本，或点击上方示例快速体验')
      return
    }
    setExtracting(true)
    try {
      const data = await importTextGuideApi({
        cityHint: cityHint.trim() || undefined,
        rawText: rawText.trim(),
      })
      setResult(data)
      setSelectedNames(data.places.map((p) => p.name))
      setDaysCount(Math.max(1, Math.min(7, data.suggestedDays || Math.ceil(data.places.length / 3) || 2)))
      toast.success(
        `识别到 ${data.detectedCity} ${data.suggestedDays} 日攻略，已校准 ${data.verifiedCount}/${data.places.length} 个地点`
      )
    } catch (err: any) {
      toast.error(err?.message || '提取失败，请检查网络或重试')
    } finally {
      setExtracting(false)
    }
  }

  const toggleSelect = (name: string) => {
    setSelectedNames((prev) => (prev.includes(name) ? prev.filter((item) => item !== name) : [...prev, name]))
  }

  const allSelected = Boolean(result && result.places.length > 0 && selectedNames.length === result.places.length)

  const handleToggleAll = () => {
    if (!result) return
    if (allSelected) setSelectedNames([])
    else setSelectedNames(result.places.map((p) => p.name))
  }

  const handleAddAllToWishlist = () => {
    if (!result) return
    const targets = result.places.filter((p) => selectedNames.includes(p.name))
    if (targets.length === 0) {
      toast.warning('请至少勾选一个地点')
      return
    }
    addMany(
      targets.map((p: ExtractedPlace) => ({
        id: String(p.localPoiId ?? p.amapId ?? `${p.city}-${p.name}`),
        city: p.city,
        name: p.name,
        category: p.category === 'HOTEL' || p.category === 'RESTAURANT' ? p.category : 'ATTRACTION',
        address: p.address,
        minPrice: p.refPrice ?? undefined,
        imageUrl: p.imageUrl,
      }))
    )
    toast.success(`已将 ${targets.length} 个地点加入「想去清单」`, {
      action: {
        label: '查看清单',
        onClick: () => window.dispatchEvent(new CustomEvent('tripstar:open-wishlist')),
      },
    })
  }

  const handleGeneratePlan = async () => {
    if (!result) return
    const picked = result.places.filter((p) => selectedNames.includes(p.name))
    if (picked.length === 0) {
      toast.warning('请至少勾选一个地点再生成行程')
      return
    }
    const safeDays = Math.max(1, Math.min(7, Number(daysCount) || result.suggestedDays || 2))
    const budgetVal = Number(budget)

    setPlanning(true)
    try {
      const snapshot = await createPlanningJob({
        form: {
          cities: [{ city: result.detectedCity, days: safeDays }],
          start_date: startDate || tomorrowIso(),
          budget: budgetVal > 0 ? budgetVal : null,
          transportation: '公共交通',
          accommodation,
          preferences: ['美食', '文化古迹'],
          free_text_input: `请将以下从攻略提取的地点按地理位置顺路排入每日行程，尽量不绕路并补充就近餐食：${picked.map((p) => p.name).join('、')}`,
        },
      })
      toast.success(`已为 ${result.detectedCity} 创建顺路排程任务`)
      onPlanJobCreated(snapshot.job_id)
    } catch (err: any) {
      toast.error(err?.message || '创建排程任务失败')
    } finally {
      setPlanning(false)
    }
  }

  return (
    <div className="grid gap-6 lg:grid-cols-[minmax(0,440px)_minmax(0,1fr)]">
      <form onSubmit={(e) => void handleExtract(e)} className="apple-card space-y-4 p-5">
        <div>
          <Badge tone="primary">
            <AppIcon name="ri-clipboard-line" size="xs" />
            攻略一键变行程
          </Badge>
          <h2 className="mt-2.5 text-xl font-bold text-ink">粘贴小红书 / 知乎 / 微信攻略</h2>
          <p className="mt-1 text-sm leading-relaxed text-ink-secondary">
            复制任意游记或打卡清单，自动抽离景点与餐厅并校准坐标、开放时间与当月门票。
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <span className="text-xs font-semibold text-ink-muted">一键体验示例：</span>
          {SAMPLE_GUIDES.map((sample) => (
            <button
              key={sample.label}
              type="button"
              onClick={() => {
                setCityHint(sample.city)
                setRawText(sample.text)
              }}
              className="apple-press rounded-pill bg-primary-soft px-3 py-1 text-xs font-semibold text-primary hover:bg-primary/15"
            >
              {sample.label}
            </button>
          ))}
        </div>

        <div>
          <Label htmlFor="guide-city-hint">目的地城市（选填，留空自动识别）</Label>
          <Input
            id="guide-city-hint"
            value={cityHint}
            onChange={(e) => setCityHint(e.target.value)}
            placeholder="例如：西安、厦门、大理、青岛…"
          />
        </div>

        <div>
          <Label htmlFor="guide-raw-text">攻略正文或路线清单</Label>
          <Textarea
            id="guide-raw-text"
            rows={8}
            value={rawText}
            onChange={(e) => setRawText(e.target.value)}
            placeholder="例如：Day1：陕西历史博物馆 → 大雁塔 → 大唐不夜城&#10;Day2：西安城墙 → 钟楼 → 回民街"
          />
        </div>

        <div className="flex items-center gap-2.5">
          <Button type="submit" disabled={extracting} size="lg" className="flex-1">
            <AppIcon
              name={extracting ? 'ri-loader-4-line' : 'ri-sparkling-2-fill'}
              size="md"
              spin={extracting}
            />
            {extracting ? '提取并校准中…' : '提取地点并校准'}
          </Button>
          {rawText && (
            <Button
              type="button"
              variant="secondary"
              size="lg"
              onClick={() => {
                setRawText('')
                setCityHint('')
                setResult(null)
              }}
            >
              清空
            </Button>
          )}
        </div>
      </form>

      <section className="apple-card p-5">
        {!result ? (
          <div className="flex h-full min-h-[380px] flex-col items-center justify-center text-center text-ink-muted">
            <div className="mb-3 flex h-14 w-14 items-center justify-center rounded-full bg-primary-soft text-primary">
              <AppIcon name="ri-map-pin-add-line" size="xl" />
            </div>
            <p className="text-lg font-bold text-ink">等待提取攻略地点</p>
            <p className="mt-1.5 max-w-sm text-sm leading-relaxed text-ink-secondary">
              在左侧粘贴攻略文本或点击示例，系统会自动标出每个地点的坐标、实景图和参考票价。
            </p>
          </div>
        ) : (
          <div className="space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3 border-b border-line pb-3.5">
              <div>
                <div className="flex flex-wrap items-center gap-2">
                  <h3 className="text-xl font-bold text-ink">
                    {result.detectedCity} · 建议 {result.suggestedDays} 天
                  </h3>
                  <Badge tone="success">
                    已校准 {result.verifiedCount}/{result.places.length}
                  </Badge>
                  {result.persistedCount > 0 && (
                    <Badge tone="primary">可预订地点 {result.persistedCount} 处</Badge>
                  )}
                </div>
                <p className="mt-1 text-xs text-ink-secondary">{result.summary}</p>
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <Button size="sm" variant="ghost" onClick={handleToggleAll}>
                  {allSelected ? '取消全选' : '全选'}
                </Button>
                <Button size="sm" variant="secondary" onClick={handleAddAllToWishlist}>
                  <AppIcon name="ri-heart-line" size="xs" />
                  加入想去清单 ({selectedNames.length})
                </Button>
                <Button size="sm" onClick={() => void handleGeneratePlan()} disabled={planning}>
                  <AppIcon
                    name={planning ? 'ri-loader-4-line' : 'ri-sparkling-2-fill'}
                    size="xs"
                    spin={planning}
                  />
                  {planning ? '正在排程…' : '一键生成顺路行程'}
                </Button>
              </div>
            </div>

            {/* 生成参数微调条 */}
            <div className="grid grid-cols-2 gap-3 rounded-[14px] bg-surface-soft/65 p-3.5 sm:grid-cols-4">
              <div>
                <Label htmlFor="import-start-date" className="mb-1 text-xs">出发日期</Label>
                <Input
                  id="import-start-date"
                  type="date"
                  value={startDate}
                  onChange={(e) => setStartDate(e.target.value)}
                  className="h-9 bg-surface text-xs"
                />
              </div>
              <div>
                <Label htmlFor="import-days" className="mb-1 text-xs">游玩天数</Label>
                <DayCountInput
                  id="import-days"
                  value={daysCount}
                  min={1}
                  max={7}
                  onChange={setDaysCount}
                  className="h-9 bg-surface text-xs"
                />
              </div>
              <div>
                <Label htmlFor="import-budget" className="mb-1 text-xs">预算（元，可选）</Label>
                <Input
                  id="import-budget"
                  type="number"
                  min={300}
                  value={budget}
                  onChange={(e) => setBudget(e.target.value)}
                  placeholder="不限"
                  className="h-9 bg-surface text-xs"
                />
              </div>
              <div>
                <Label htmlFor="import-acc" className="mb-1 text-xs">住宿档次</Label>
                <select
                  id="import-acc"
                  value={accommodation}
                  onChange={(e) => setAccommodation(e.target.value)}
                  className="tj-input h-9 bg-surface py-1 text-xs"
                >
                  {ACCOMMODATION_OPTIONS.map((opt) => (
                    <option key={opt} value={opt}>
                      {opt}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            {result.review && (
              <QualityReviewCard
                review={result.review}
                expanded={reviewExpanded}
                onToggleExpanded={() => setReviewExpanded((open) => !open)}
                embedded
                title="原攻略五维体检报告"
              />
            )}

            <div className="grid gap-3 sm:grid-cols-2">
              {result.places.map((place) => {
                const checked = selectedNames.includes(place.name)
                return (
                  <label
                    key={`${place.city}-${place.name}-${place.rawName}`}
                    className={cn(
                      'apple-press block cursor-pointer rounded-[14px] border p-3',
                      checked
                        ? 'border-primary/50 bg-primary-soft'
                        : 'border-line bg-surface hover:border-line-strong'
                    )}
                  >
                    <div className="flex gap-3">
                      {place.imageUrl ? (
                        <img
                          src={place.imageUrl}
                          alt={place.name}
                          loading="lazy"
                          className="h-16 w-20 shrink-0 rounded-[10px] bg-surface-soft object-cover"
                        />
                      ) : (
                        <div className="flex h-16 w-20 shrink-0 items-center justify-center rounded-[10px] bg-surface-soft text-ink-muted">
                          <AppIcon name="ri-map-pin-line" size="lg" />
                        </div>
                      )}
                      <div className="min-w-0 flex-1">
                        <div className="flex items-start justify-between gap-1.5">
                          <p className="truncate text-base font-bold text-ink">{place.name}</p>
                          <input
                            type="checkbox"
                            checked={checked}
                            onChange={() => toggleSelect(place.name)}
                            aria-label={`选择 ${place.name}`}
                            className="mt-0.5 h-4 w-4 accent-primary"
                          />
                        </div>
                        <div className="mt-1 flex flex-wrap items-center gap-1.5 text-xs text-ink-muted">
                          <span className="rounded-pill bg-surface-soft px-2 py-0.5 font-semibold text-ink-secondary">
                            {categoryLabel(place.category)}
                          </span>
                          <span className="inline-flex items-center gap-0.5 text-[var(--apple-warning-text)]">
                            <AppIcon name="ri-star-fill" size="xs" />
                            {place.rating.toFixed(1)}
                          </span>
                          <span
                            className={
                              place.category === 'ATTRACTION' && (place.refPrice == null || place.priceType === 'unknown')
                                ? 'font-medium text-ink-muted'
                                : place.priceType === 'free' ||
                                    place.priceType === 'free_reservation' ||
                                    place.priceType === 'partial_free'
                                  ? 'font-semibold text-[var(--apple-success-text)]'
                                  : 'font-semibold text-primary'
                            }
                            title={place.priceNote || place.officialChannel || undefined}
                          >
                            {place.category === 'ATTRACTION'
                              ? place.priceType === 'free'
                                ? '免费开放'
                                : place.priceType === 'free_reservation'
                                  ? '免费·需预约'
                                  : place.priceType === 'partial_free'
                                    ? '大门票免费'
                                    : place.refPrice != null && place.refPrice > 0
                                      ? `¥${place.refPrice}`
                                      : place.refPrice === 0 && place.priceType !== 'unknown'
                                        ? '免费开放'
                                        : '票价以官方为准'
                              : place.refPrice != null && place.refPrice > 0
                                ? `¥${place.refPrice}`
                                : '费用待定'}
                          </span>
                          {place.verified && (
                            <span className="inline-flex items-center gap-0.5 text-[var(--apple-success-text)]">
                              <AppIcon name="ri-checkbox-circle-fill" size="xs" />
                              已校准
                            </span>
                          )}
                        </div>
                        {place.priceNote && (
                          <p className="mt-0.5 truncate text-[11px] text-[var(--apple-teal-text)]" title={place.priceNote}>
                            {place.priceNote}
                          </p>
                        )}
                        <p className="mt-1 truncate text-xs text-ink-muted" title={place.address}>
                          {place.address || '已按城市坐标定位'}
                        </p>
                      </div>
                    </div>
                  </label>
                )
              })}
            </div>
          </div>
        )}
      </section>
    </div>
  )
}
