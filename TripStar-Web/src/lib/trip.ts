import type { DayPlan, TripPlan, WeatherInfo } from '@/types/trip'

/** 旧行程只有自由文本交通方式，统一映射为 drive / transit。 */
const normalizeTransportMode = (mode: unknown, days: DayPlan[]): 'drive' | 'transit' => {
  const value = String(mode ?? '').trim().toLowerCase()
  if (value === 'drive' || value === 'transit') return value
  const text = days.map((day) => day.transportation ?? '').join(' ')
  if (['自驾', '打车', '网约车', '包车'].some((key) => text.includes(key))) return 'drive'
  return 'transit'
}

/** 旧快照可能缺 day_index、预算等字段，读入时统一补齐。 */
export const normalizeTripPlan = (raw: unknown): TripPlan | null => {
  if (!raw || typeof raw !== 'object') return null
  const source = raw as Partial<TripPlan>
  const days = Array.isArray(source.days) ? source.days : []

  const normalizedDays: DayPlan[] = days.map((day, index) => {
    const item = (day ?? {}) as DayPlan
    return {
      ...item,
      day_index: typeof item.day_index === 'number' ? item.day_index : index,
      date: item.date || '',
      city: item.city || source.city || '',
      description: item.description || '',
      transportation: item.transportation || '',
      accommodation: item.accommodation || '',
      attractions: Array.isArray(item.attractions) ? item.attractions.filter(Boolean) : [],
      meals: Array.isArray(item.meals) ? item.meals.filter(Boolean) : [],
    }
  })

  return {
    city: source.city || '',
    cities: Array.isArray(source.cities) ? source.cities : [],
    start_date: source.start_date || '',
    end_date: source.end_date || '',
    days: normalizedDays,
    weather_info: Array.isArray(source.weather_info) ? source.weather_info : [],
    overall_suggestions: source.overall_suggestions || '',
    title: typeof source.title === 'string' ? source.title : '',
    sources: Array.isArray(source.sources) ? source.sources.filter(Boolean) : [],
    intercity_transports: Array.isArray(source.intercity_transports)
      ? source.intercity_transports.filter(Boolean)
      : [],
    transport_mode: normalizeTransportMode(source.transport_mode, normalizedDays),
    budget:
      source.budget && typeof source.budget === 'object'
        ? source.budget
        : {
            total_attractions: 0,
            total_hotels: 0,
            total_meals: 0,
            total_transportation: 0,
            total_inter_city_transport: 0,
            total: 0,
            unverified_ticket_count: 0,
          },
  }
}

/** 判断景点门票是否属于未核实状态（price 为 null/undefined 或 price_type 为 unknown）。 */
export const isUnverifiedTicket = (
  a?: Pick<import('@/types/trip').Attraction, 'ticket_price' | 'price_type'> | null
): boolean => {
  if (!a) return true
  return a.ticket_price == null || a.price_type === 'unknown'
}

/** 按当天明细重算预算：门票/酒店/餐饮以行程数据为准，未核验门票不计入但统计数量。 */
export const recalculateLocalBudget = (plan: TripPlan) => {
  let attrTotal = 0
  let unverifiedTickets = 0
  let hotelTotal = 0
  let mealTotal = 0
  for (const day of plan.days) {
    for (const a of day.attractions || []) {
      if (isUnverifiedTicket(a)) {
        unverifiedTickets += 1
      } else {
        const price = Number(a.ticket_price) || 0
        if (price > 0) attrTotal += price
      }
    }
    if (day.hotel) hotelTotal += Number(day.hotel.estimated_cost) || 0
    for (const m of day.meals || []) mealTotal += Number(m.estimated_cost) || 0
  }
  const transport = Number(plan.budget?.total_transportation) || plan.days.length * 45
  const interCity = Number(plan.budget?.total_inter_city_transport) || 0
  plan.budget = {
    total_attractions: attrTotal,
    total_hotels: hotelTotal,
    total_meals: mealTotal,
    total_transportation: transport,
    total_inter_city_transport: interCity,
    total: attrTotal + hotelTotal + mealTotal + transport + interCity,
    unverified_ticket_count: unverifiedTickets,
  }
}

/** 某天的完整天气对象：只认日期（可选城市）精确匹配。 */
export const weatherObjectForDay = (plan: TripPlan | null, dayIdx: number): WeatherInfo | null => {
  const day = plan?.days?.[dayIdx]
  if (!day || !plan?.weather_info?.length) return null
  return (
    plan.weather_info.find(
      (item) => item.date === day.date && (!item.city || !day.city || item.city === day.city)
    ) ?? null
  )
}

/** 某天的天气文案：只认日期（可选城市）精确匹配，避免错配其他城市/日期。 */
export const weatherForDay = (plan: TripPlan | null, dayIdx: number): string => {
  const w = weatherObjectForDay(plan, dayIdx)
  if (!w || w.day_weather === '预报未覆盖') return w ? '预报未覆盖' : ''
  const temp = w.day_temp != null ? ` ${w.day_temp}°C` : ''
  const prefix = w.source === 'historical' ? '历年参考 ' : ''
  return `${prefix}${w.day_weather}${temp}`
}

/** 金额：整数不显示小数，非整数保留 1 位。 */
export const formatMoney = (value: number | null | undefined): string => {
  const n = Number(value) || 0
  return Number.isInteger(n) ? n.toLocaleString() : n.toFixed(1)
}

/** 历史记录时间：解析失败时原样返回，避免出现 Invalid Date。 */
export const formatHistoryTime = (value: string): string => {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleDateString()
}

export const formatDateCN = (value: string): string => {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return `${date.getMonth() + 1}月${date.getDate()}日`
}

export interface TripDayOption {
  index: number
  label: string
}

/** 行程天选项：第 N 天 · 城市 · 日期，供「加入行程」选择。 */
export const tripDayOptions = (plan: Pick<TripPlan, 'days' | 'city'>): TripDayOption[] =>
  (plan.days ?? []).map((day, index) => ({
    index,
    label: [`第 ${index + 1} 天`, day.city || plan.city, formatDateCN(day.date)]
      .filter(Boolean)
      .join(' · '),
  }))
