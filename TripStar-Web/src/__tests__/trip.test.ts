import { describe, expect, it } from 'vitest'
import {
  formatMoney,
  normalizeTripPlan,
  recalculateLocalBudget,
  tripDayOptions,
  weatherForDay,
  weatherObjectForDay,
} from '@/lib/trip'
import type { TripPlan } from '@/types/trip'

const rawPlan = () => ({
  city: '北京',
  start_date: '2026-10-01',
  end_date: '2026-10-01',
  days: [
    {
      date: '2026-10-01',
      description: '第一天',
      transportation: '公共交通',
      accommodation: '舒适型酒店',
      attractions: [
        {
          name: '故宫',
          address: '景山前街4号',
          location: { longitude: 116.397, latitude: 39.917 },
          visit_duration: 120,
          description: '',
          ticket_price: 60,
        },
      ],
      meals: [{ type: 'lunch', name: '面馆', estimated_cost: 40 }],
      hotel: {
        name: '北京饭店',
        address: '东长安街',
        price_range: '¥500-800',
        rating: '4.8',
        distance: '1km',
        type: '酒店',
        estimated_cost: 500,
      },
    },
  ],
  weather_info: [
    {
      date: '2026-10-01',
      city: '北京',
      day_weather: '晴',
      night_weather: '晴',
      day_temp: 22,
      night_temp: 10,
      wind_direction: '北',
      wind_power: '3级',
    },
  ],
  overall_suggestions: '',
})

describe('normalizeTripPlan', () => {
  it('补齐 day_index、预算与交通模式', () => {
    const plan = normalizeTripPlan(rawPlan()) as TripPlan
    expect(plan).not.toBeNull()
    expect(plan.days[0].day_index).toBe(0)
    expect(plan.days[0].city).toBe('北京')
    expect(plan.transport_mode).toBe('transit')
    expect(plan.budget?.total).toBe(0)
  })

  it('保留 AI 标题与参考来源', () => {
    const plan = normalizeTripPlan({
      ...rawPlan(),
      title: '北京中轴线 2 日',
      sources: [{ type: 'amap', label: '高德地图 POI', detail: '实时检索' }],
    }) as TripPlan

    expect(plan.title).toBe('北京中轴线 2 日')
    expect(plan.sources).toHaveLength(1)
  })

  it('无法识别的数据返回 null', () => {
    expect(normalizeTripPlan(null)).toBeNull()
    expect(normalizeTripPlan('bad')).toBeNull()
  })
})

describe('recalculateLocalBudget', () => {
  it('按天汇总门票、餐饮、酒店与交通兜底，并统计未核实门票数', () => {
    const plan = normalizeTripPlan(rawPlan()) as TripPlan
    plan.days[0].attractions.push({
      name: '待核实园',
      address: '东城区',
      location: { longitude: 116.4, latitude: 39.9 },
      visit_duration: 90,
      description: '',
      ticket_price: null,
      price_type: 'unknown',
    })
    recalculateLocalBudget(plan)
    expect(plan.budget?.total_attractions).toBe(60)
    expect(plan.budget?.unverified_ticket_count).toBe(1)
    expect(plan.budget?.total_meals).toBe(40)
    expect(plan.budget?.total_hotels).toBe(500)
    expect(plan.budget?.total_transportation).toBe(45)
    expect(plan.budget?.total).toBe(645)
  })
})

describe('weatherForDay', () => {
  it('按日期与城市精确匹配天气', () => {
    const plan = normalizeTripPlan(rawPlan()) as TripPlan
    expect(weatherForDay(plan, 0)).toBe('晴 22°C')
    expect(weatherForDay(plan, 1)).toBe('')
    expect(weatherForDay(null, 0)).toBe('')
  })

  it('历史同期气候与跨城大交通字段完整保留', () => {
    const plan = normalizeTripPlan({
      ...rawPlan(),
      weather_info: [
        {
          date: '2026-10-01',
          city: '北京',
          day_weather: '多云',
          night_weather: '多云',
          day_temp: 21,
          night_temp: 11,
          wind_direction: '北风',
          wind_power: '3级',
          source: 'historical',
          precip_prob: 20,
          advisory: '基于去年同期历史气候参考',
        },
      ],
      intercity_transports: [
        {
          from_city: '杭州',
          to_city: '苏州',
          mode: '高铁',
          duration_minutes: 85,
          estimated_cost: 118,
          summary: '杭州 → 苏州：推荐高铁',
          source: 'web_live',
        },
      ],
    }) as TripPlan

    expect(weatherForDay(plan, 0)).toBe('历年参考 多云 21°C')
    expect(weatherObjectForDay(plan, 0)?.precip_prob).toBe(20)
    expect(plan.intercity_transports).toHaveLength(1)
    expect(plan.intercity_transports?.[0].estimated_cost).toBe(118)
  })
})

describe('formatMoney', () => {
  it('整数不带小数，非整数保留一位', () => {
    expect(formatMoney(1500)).toBe('1,500')
    expect(formatMoney(12.34)).toBe('12.3')
    expect(formatMoney(null)).toBe('0')
  })
})

describe('tripDayOptions', () => {
  it('生成第 N 天 · 城市 · 日期选项，缺城市回退行程城市', () => {
    const plan = {
      city: '北京',
      days: [
        { date: '2026-10-01', city: '' },
        { date: '', city: '天津' },
      ],
    } as unknown as TripPlan

    expect(tripDayOptions(plan)).toEqual([
      { index: 0, label: '第 1 天 · 北京 · 10月1日' },
      { index: 1, label: '第 2 天 · 天津' },
    ])
  })
})
