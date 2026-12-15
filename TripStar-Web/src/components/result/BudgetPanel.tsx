import { AppIcon } from '@/components/ui/icon'
import { formatMoney, isUnverifiedTicket } from '@/lib/trip'
import type { TripPlan } from '@/types/trip'

interface BudgetPanelProps {
  plan: TripPlan
  onJump?: (dayIndex: number, cardId: string) => void
}

/** 预算面板：Apple Wallet 风格总额卡片 + 2×2 汇总指标 + Inset Grouped 按天明细列表。 */
export default function BudgetPanel({ plan, onJump }: BudgetPanelProps) {
  const budget = plan.budget
  const days = plan.days ?? []
  const transportTotal = (budget?.total_transportation ?? 0) + (budget?.total_inter_city_transport ?? 0)

  const computedUnverified = days.reduce(
    (sum, day) => sum + (day.attractions ?? []).filter((a) => isUnverifiedTicket(a)).length,
    0
  )
  const unverifiedTicketCount =
    budget?.unverified_ticket_count != null ? budget.unverified_ticket_count : computedUnverified

  const stats = [
    {
      label: '景点门票',
      icon: 'ri-ticket-2-line',
      tone: 'text-primary',
      value: budget?.total_attractions ?? 0,
      note: unverifiedTicketCount > 0 ? `另有 ${unverifiedTicketCount} 处以官方为准，未计入` : '',
    },
    { label: '酒店住宿', icon: 'ri-hotel-bed-line', tone: 'text-apple-indigo', value: budget?.total_hotels ?? 0, note: '' },
    { label: '餐饮美食', icon: 'ri-restaurant-line', tone: 'text-apple-orange', value: budget?.total_meals ?? 0, note: '' },
    { label: '交通出行', icon: 'ri-subway-line', tone: 'text-[var(--apple-success-text)]', value: transportTotal, note: '' },
  ]

  return (
    <div className="flex flex-col gap-3.5">
      {/* Apple Wallet 渐变总额卡 */}
      <div className="rounded-[18px] bg-gradient-to-br from-[#007AFF] via-[#0066E6] to-[#5856D6] p-4 text-white shadow-md">
        <p className="text-xs font-semibold text-white/80">预估总费用</p>
        <p className="mt-1 text-3xl font-bold tracking-tight tabular-nums">
          ¥{formatMoney(budget?.total ?? 0)}
        </p>
        {unverifiedTicketCount > 0 && (
          <p className="mt-1 text-xs text-white/85">
            不含 {unverifiedTicketCount} 处待官方确认票价的景点
          </p>
        )}
      </div>

      {/* 2x2 汇总卡 */}
      <div className="grid grid-cols-2 gap-2.5">
        {stats.map((stat) => (
          <div key={stat.label} className="rounded-[14px] bg-surface-soft/65 px-3 py-2.5">
            <p className="flex items-center gap-1.5 text-xs font-medium text-ink-muted">
              <AppIcon name={stat.icon} size="xs" className={stat.tone} />
              {stat.label}
            </p>
            <p className="mt-1 text-lg font-bold text-ink tabular-nums">¥{formatMoney(stat.value)}</p>
            {stat.note && (
              <p className="mt-0.5 text-[11px] leading-snug text-[var(--apple-warning-text)]">{stat.note}</p>
            )}
          </div>
        ))}
      </div>

      <p className="text-xs leading-relaxed text-ink-muted">
        景点门票按出行月份实时联网核验，未核实景点暂不计入预算；住宿与跨城交通为参考价，以实际出票为准。
      </p>

      {plan.intercity_transports && plan.intercity_transports.length > 0 && (
        <div className="apple-group p-3.5">
          <div className="mb-2 flex items-center gap-1.5 text-sm font-bold text-ink">
            <AppIcon name="ri-train-line" size="sm" className="text-primary" />
            跨城大交通参考
          </div>
          <div className="space-y-2">
            {plan.intercity_transports.map((leg, idx) => (
              <div
                key={`${leg.from_city}-${leg.to_city}-${idx}`}
                className="rounded-[12px] bg-surface-soft/65 px-3 py-2 text-xs"
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="font-bold text-ink">
                    {leg.from_city} → {leg.to_city} · 推荐{leg.mode}
                  </span>
                  <span className="font-bold text-primary tabular-nums">¥{formatMoney(leg.estimated_cost)}</span>
                </div>
                {leg.train_tip && <p className="mt-0.5 text-ink-secondary">{leg.train_tip}</p>}
                {leg.flight_tip && <p className="mt-0.5 text-ink-muted">{leg.flight_tip}</p>}
                <span className="mt-1 inline-block rounded-pill bg-surface px-2 py-0.5 text-[10px] text-ink-muted">
                  {leg.source === 'web_live' ? '实时联网参考' : '按里程物理估算'}
                </span>
              </div>
            ))}
          </div>
        </div>
      )}

      <div className="space-y-3">
        {days.map((day, dayIndex) => {
          const rows: Array<{
            id: string
            label: string
            name: string
            amount: number | null
            displayText: string
            muted?: boolean
            free?: boolean
            cardId: string
          }> = []
          ;(day.attractions ?? []).forEach((attraction, index) => {
            const unverified = isUnverifiedTicket(attraction)
            const price = unverified ? null : Number(attraction.ticket_price) || 0
            rows.push({
              id: `attr-${dayIndex}-${index}`,
              label: '景点',
              name: attraction.name,
              amount: price,
              displayText: unverified ? '以官方为准' : price === 0 ? '免费' : `¥${formatMoney(price)}`,
              muted: unverified,
              free: !unverified && price === 0,
              cardId: `card-day-${dayIndex}-attr-${index}`,
            })
          })
          ;(day.meals ?? []).forEach((meal, index) => {
            const cost = Number(meal.estimated_cost) || 0
            rows.push({
              id: `meal-${dayIndex}-${index}`,
              label: '餐饮',
              name: meal.name,
              amount: cost,
              displayText: `¥${formatMoney(cost)}`,
              cardId: `card-day-${dayIndex}-meal-${meal.type}-${meal.name}`,
            })
          })
          if (day.hotel) {
            const cost = Number(day.hotel.estimated_cost) || 0
            rows.push({
              id: `hotel-${dayIndex}`,
              label: '住宿',
              name: day.hotel.name,
              amount: cost,
              displayText: `¥${formatMoney(cost)}`,
              cardId: `card-day-${dayIndex}-hotel`,
            })
          }
          const subtotal = rows.reduce((sum, row) => sum + (row.amount ?? 0), 0)

          return (
            <div key={`${day.day_index}-${dayIndex}`} className="apple-group overflow-hidden">
              <div className="flex items-center justify-between border-b border-line bg-surface-soft/45 px-3.5 py-2">
                <p className="text-xs font-bold text-ink-secondary">
                  Day {dayIndex + 1}
                  {day.city ? <span className="ml-1 font-normal text-ink-muted">· {day.city}</span> : null}
                </p>
                <p className="text-xs font-bold text-primary tabular-nums">小计 ¥{formatMoney(subtotal)}</p>
              </div>
              {rows.length === 0 ? (
                <p className="px-3.5 py-2.5 text-xs text-ink-muted">暂无费用明细</p>
              ) : (
                <div className="divide-y divide-line">
                  {rows.map((row) => (
                    <button
                      key={row.id}
                      type="button"
                      onClick={() => onJump?.(dayIndex, row.cardId)}
                      className="flex w-full items-center justify-between gap-2 px-3.5 py-2 text-left transition hover:bg-surface-soft/55"
                    >
                      <span className="min-w-0 flex-1 truncate text-sm text-ink">
                        <span className="mr-2 rounded-pill bg-surface-soft px-2 py-0.5 text-[11px] font-medium text-ink-muted">
                          {row.label}
                        </span>
                        {row.name}
                      </span>
                      <span
                        className={
                          row.muted
                            ? 'text-xs font-medium text-ink-muted'
                            : row.free
                              ? 'text-xs font-semibold text-[var(--apple-success-text)]'
                              : 'text-sm font-semibold tabular-nums text-ink-secondary'
                        }
                      >
                        {row.displayText}
                      </span>
                    </button>
                  ))}
                </div>
              )}
            </div>
          )
        })}
      </div>
    </div>
  )
}
