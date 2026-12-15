import { ArrowLeftRight, BedDouble, Calendar, CloudRain, Droplets, Route, TrainFront } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'
import type { DayPlan, WeatherInfo } from '@/types/trip'

interface DaySummaryCardProps {
  day: DayPlan
  dayIndex: number
  weather?: WeatherInfo | null
  highlighted: boolean
  editMode: boolean
  canSwapNextDay: boolean
  adjusting: boolean
  onSwapNextDay: () => void
  onOptimizeRoute?: (dayIndex: number) => void
}

/** Apple Editorial 当日行程头：极致精简，一条元信息行收拢天气/交通/住宿，把首屏让给时间轴。 */
export default function DaySummaryCard({
  day,
  dayIndex,
  weather,
  highlighted,
  editMode,
  canSwapNextDay,
  adjusting,
  onSwapNextDay,
  onOptimizeRoute,
}: DaySummaryCardProps) {
  const hasWeather = weather && weather.day_weather && weather.day_weather !== '预报未覆盖'
  const isHolidayWarn = Boolean(day.holiday_info && day.holiday_info.includes('法定假期'))
  const tempText =
    weather?.night_temp != null && weather?.day_temp != null
      ? `${weather.night_temp}–${weather.day_temp}°C`
      : weather?.day_temp != null
        ? `${weather.day_temp}°C`
        : ''

  return (
    <div
      id={`card-day-${dayIndex}-summary`}
      className={cn(
        'apple-group px-5 py-4 transition-all',
        highlighted && 'ring-2 ring-primary/45'
      )}
    >
      {/* 主标题行：当日主题 + 顺路优化操作 */}
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-[19px] font-bold tracking-[-0.025em] text-ink">
              {day.description || `Day ${dayIndex + 1} 行程安排`}
            </h2>
            {day.holiday_info && (
              <span
                className={cn(
                  'inline-flex items-center gap-1 rounded-pill px-2 py-0.5 text-[11px] font-semibold',
                  isHolidayWarn
                    ? 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
                    : 'bg-surface-soft text-ink-secondary'
                )}
              >
                <Calendar className="h-3 w-3" />
                {day.holiday_info}
              </span>
            )}
          </div>

          {/* 精简单行元信息：天气 · 交通 · 住宿 */}
          <div className="mt-2 flex flex-wrap items-center gap-x-3.5 gap-y-1.5 text-[12px] text-ink-secondary">
            {hasWeather && (
              <span className="inline-flex items-center gap-1.5 font-medium text-ink tabular-nums">
                <CloudRain className="h-3.5 w-3.5 text-primary" strokeWidth={2} />
                <span>
                  {weather.day_weather} {tempText}
                </span>
                {weather.precip_prob != null && (
                  <span className="inline-flex items-center gap-0.5 text-[11px] text-ink-muted">
                    <Droplets className="h-3 w-3 text-apple-teal" />
                    {weather.precip_prob}%
                  </span>
                )}
              </span>
            )}

            <span className="inline-flex items-center gap-1 text-ink-secondary">
              <TrainFront className="h-3.5 w-3.5 text-ink-muted" strokeWidth={1.9} />
              {day.transportation || '公共交通'}
            </span>

            <span className="inline-flex items-center gap-1 text-ink-secondary">
              <BedDouble className="h-3.5 w-3.5 text-ink-muted" strokeWidth={1.9} />
              {day.accommodation || '舒适型酒店'}
            </span>
          </div>
        </div>

        {/* 右侧单一主动作 */}
        <div className="shrink-0">
          {!editMode && onOptimizeRoute && (day.attractions?.length ?? 0) >= 2 && (
            <Button
              size="sm"
              variant="soft"
              disabled={adjusting}
              onClick={() => onOptimizeRoute(dayIndex)}
              title="基于高德真实坐标运行 2-opt 顺路重排并重算站间交通耗时"
              className="rounded-pill px-3.5"
            >
              <Route className="h-3.5 w-3.5" strokeWidth={2} />
              一键顺路优化
            </Button>
          )}
          {editMode && canSwapNextDay && (
            <Button
              size="sm"
              variant="secondary"
              disabled={adjusting}
              onClick={onSwapNextDay}
              className="rounded-pill px-3.5"
            >
              <ArrowLeftRight className="h-3.5 w-3.5" strokeWidth={2} />
              与下一天互换
            </Button>
          )}
        </div>
      </div>

      {/* 仅当存在城际交通或天气贴士时，以极轻盈一行展示 */}
      {(day.is_transfer_day && day.transfer_info) || (hasWeather && weather?.advisory) ? (
        <div className="mt-3 flex flex-wrap items-center gap-x-4 gap-y-1 border-t border-line pt-2.5 text-[12px] text-ink-muted">
          {day.is_transfer_day && day.transfer_info && (
            <span className="font-medium text-[var(--apple-warning-text)]">
              城际交通：{day.transfer_info}
            </span>
          )}
          {hasWeather && weather?.advisory && <span>{weather.advisory}</span>}
        </div>
      ) : null}
    </div>
  )
}
