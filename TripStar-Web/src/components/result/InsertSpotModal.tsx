import { useCallback, useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/overlay'
import { searchTripPois } from '@/lib/api'
import type { AmapPoiItem } from '@/types/trip'

export interface InsertSpotTarget {
  dayIndex: number
  /** 插入位置（扁平景点下标）：0=首站之前，totalSpots=追加到末尾。 */
  insertIndex: number
}

interface InsertSpotModalProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  city: string
  target: InsertSpotTarget | null
  totalSpots: number
  existingNames: string[]
  submitting: boolean
  onConfirm: (poi: AmapPoiItem) => Promise<void>
}

const categoryOf = (poi: AmapPoiItem): string => {
  const raw = (poi.type || '').split(';').filter(Boolean)
  return raw.length > 0 ? raw[raw.length - 1] : '地点'
}

/** 插入位置的人类可读描述。 */
const positionLabel = (target: InsertSpotTarget | null, totalSpots: number): string => {
  if (!target) return ''
  const idx = target.insertIndex
  if (idx <= 0) return '当天第 1 站之前'
  if (idx >= totalSpots) return '当天最后一站之后'
  return `第 ${idx} 站与第 ${idx + 1} 站之间`
}

/**
 * 手动插入景点弹窗：自由搜索高德真实 POI，选中后插入到当天任意位置，
 * 由后端统一重算时间轴、真实路网衔接与预算，右侧地图随行程数据自动刷新。
 */
export default function InsertSpotModal({
  open,
  onOpenChange,
  city,
  target,
  totalSpots,
  existingNames,
  submitting,
  onConfirm,
}: InsertSpotModalProps) {
  const [keyword, setKeyword] = useState('')
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [results, setResults] = useState<AmapPoiItem[]>([])
  const [searched, setSearched] = useState(false)
  const inputRef = useRef<HTMLInputElement | null>(null)
  const searchSeqRef = useRef(0)

  useEffect(() => {
    if (!open) return
    setKeyword('')
    setResults([])
    setError('')
    setSearched(false)
    const timer = window.setTimeout(() => inputRef.current?.focus(), 60)
    return () => window.clearTimeout(timer)
  }, [open, target?.dayIndex, target?.insertIndex])

  const runSearch = useCallback(async () => {
    const kw = keyword.trim()
    if (!kw) {
      toast.info('请输入要插入的景点名称，如「莲花山公园」')
      inputRef.current?.focus()
      return
    }
    const seq = ++searchSeqRef.current
    setLoading(true)
    setError('')
    try {
      const pois = await searchTripPois(city, kw)
      if (seq !== searchSeqRef.current) return
      setResults(pois)
      setSearched(true)
    } catch (err: any) {
      if (seq !== searchSeqRef.current) return
      const msg = err?.message || '搜索地点失败'
      setError(msg)
      setResults([])
      setSearched(true)
    } finally {
      if (seq === searchSeqRef.current) setLoading(false)
    }
  }, [city, keyword])

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-h-[86vh] max-w-2xl overflow-hidden p-0">
        <div className="border-b border-line bg-surface-soft/55 px-6 py-4">
          <div className="flex flex-wrap items-center gap-2 pr-8">
            <Badge tone="primary">插入景点</Badge>
            <DialogTitle className="pr-0 text-lg font-bold text-ink">
              为第 {(target?.dayIndex ?? 0) + 1} 天手动添加景点
            </DialogTitle>
          </div>
          <DialogDescription className="mt-1 text-xs text-ink-muted">
            插入位置：<strong className="text-ink-secondary">{positionLabel(target, totalSpots)}</strong>
            {' '}· 搜索高德真实地点，选中后自动重算站间交通、时间轴与预算，并同步右侧地图
          </DialogDescription>

          <div className="mt-3 flex gap-2">
            <div className="relative flex-1">
              <span className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-ink-muted">
                <AppIcon name="ri-search-line" size="sm" />
              </span>
              <input
                ref={inputRef}
                type="search"
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') {
                    e.preventDefault()
                    void runSearch()
                  }
                }}
                placeholder={`在${city || '当前城市'}搜索景点、商场、公园…`}
                className="w-full rounded-[12px] border border-line bg-surface py-2.5 pl-9 pr-3 text-sm text-ink shadow-sm outline-none transition focus:border-primary/60 focus:ring-2 focus:ring-primary/25"
              />
            </div>
            <Button disabled={loading || submitting} onClick={() => void runSearch()} className="flex-shrink-0">
              <AppIcon name={loading ? 'ri-loader-4-line' : 'ri-search-line'} size="xs" spin={loading} />
              搜索
            </Button>
          </div>
        </div>

        <div className="max-h-[56vh] space-y-2.5 overflow-y-auto px-6 py-4">
          {loading ? (
            <div className="flex flex-col items-center justify-center gap-2.5 py-12 text-sm text-ink-muted">
              <AppIcon name="ri-loader-4-line" size="xl" spin className="text-primary" />
              正在高德地图检索真实地点…
            </div>
          ) : error ? (
            <div className="flex flex-col items-center gap-2.5 rounded-[14px] bg-[var(--apple-red-soft)] p-5 text-center text-sm text-[var(--apple-danger-text)]">
              <p>{error}</p>
              <Button size="sm" variant="secondary" onClick={() => void runSearch()}>
                <AppIcon name="ri-refresh-line" size="xs" /> 重试搜索
              </Button>
            </div>
          ) : results.length > 0 ? (
            results.map((poi) => {
              const duplicated = existingNames.includes(poi.name)
              const noLocation = !poi.location?.longitude || !poi.location?.latitude
              const disabled = submitting || duplicated || noLocation
              return (
                <div
                  key={`${poi.amapId || poi.name}-${poi.address}`}
                  className="apple-group flex flex-col gap-3 p-3.5 transition hover:border-primary/40 sm:flex-row sm:items-center"
                >
                  {poi.photoUrl ? (
                    <img
                      src={poi.photoUrl}
                      alt={poi.name}
                      className="h-16 w-22 flex-shrink-0 rounded-[10px] object-cover"
                      loading="lazy"
                    />
                  ) : null}
                  <div className="min-w-0 flex-1 space-y-1">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <h4 className="text-md font-bold text-ink">{poi.name}</h4>
                      <Badge tone="neutral" className="text-[11px]">{categoryOf(poi)}</Badge>
                      {poi.rating && (
                        <span className="inline-flex items-center gap-0.5 text-xs font-bold text-[var(--apple-warning-text)]">
                          <AppIcon name="ri-star-fill" size="xs" />
                          {poi.rating}
                        </span>
                      )}
                      {poi.cost != null && poi.cost > 0 && (
                        <Badge tone="neutral" className="tabular-nums">约 ¥{poi.cost}</Badge>
                      )}
                      {duplicated && <Badge tone="warning">已在当天行程</Badge>}
                      {noLocation && !duplicated && <Badge tone="warning">缺少坐标</Badge>}
                    </div>
                    <div className="flex flex-wrap items-center gap-2 text-xs text-ink-muted">
                      {poi.openTimeToday && (
                        <span className="inline-flex items-center gap-0.5">
                          <AppIcon name="ri-time-line" size="xs" />
                          {poi.openTimeToday}
                        </span>
                      )}
                      {poi.address && <span className="truncate">· {poi.address}</span>}
                    </div>
                  </div>
                  <Button
                    size="sm"
                    disabled={disabled}
                    onClick={() => void onConfirm(poi)}
                    title={
                      duplicated
                        ? '该地点已在当天行程中'
                        : noLocation
                          ? '该地点缺少经纬度，无法加入行程'
                          : `插入到${positionLabel(target, totalSpots)}`
                    }
                    className="flex-shrink-0"
                  >
                    <AppIcon name={submitting ? 'ri-loader-4-line' : 'ri-add-line'} size="xs" spin={submitting} />
                    插入此处
                  </Button>
                </div>
              )
            })
          ) : searched ? (
            <div className="rounded-[14px] border border-dashed border-line bg-surface-soft/50 py-10 text-center text-sm text-ink-muted">
              未找到与「{keyword.trim()}」匹配的地点，换个关键词或加上区域名试试。
            </div>
          ) : (
            <div className="rounded-[14px] border border-dashed border-line bg-surface-soft/50 py-10 text-center text-sm text-ink-muted">
              输入景点名称开始搜索，例如「深圳博物馆」「cocopark」「莲花山公园」。
            </div>
          )}
        </div>
      </DialogContent>
    </Dialog>
  )
}