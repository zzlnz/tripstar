import { render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import BudgetPanel from '@/components/result/BudgetPanel'
import SpotCard from '@/components/result/SpotCard'
import type { Attraction, TripPlan } from '@/types/trip'

const baseSpot = (overrides: Partial<Attraction> = {}): Attraction => ({
  name: '测试景点',
  address: '测试路1号',
  location: { longitude: 116.4, latitude: 39.9 },
  visit_duration: 120,
  description: '简介',
  category: '景点',
  rating: 4.8,
  ticket_price: null,
  price_type: 'unknown',
  price_source: 'unknown',
  ...overrides,
})

const spotCallbacks = {
  index: 0,
  total: 1,
  dayIndex: 0,
  time: '09:30',
  timeLabel: '上午',
  city: '北京',
  editMode: false,
  highlighted: false,
  onFocus: vi.fn(),
  onXhs: vi.fn(),
  onNav: vi.fn(),
  onMove: vi.fn(),
  onRemove: vi.fn(),
}

describe('SpotCard honest ticket display', () => {
  it('renders unknown ticket as official-based without refresh button', () => {
    render(<SpotCard {...spotCallbacks} attraction={baseSpot()} />)
    expect(screen.getByText('票价以官方为准')).toBeTruthy()
    expect(screen.queryByText(/刷新/)).toBeNull()
  })

  it('renders seasonal price note and free reservation states clearly', () => {
    const { rerender } = render(
      <SpotCard
        {...spotCallbacks}
        attraction={baseSpot({
          name: '故宫博物院',
          ticket_price: 40,
          price_type: 'seasonal',
          price_source: 'web_live',
          price_note: '11-3月淡季¥40，旺季¥60',
          official_channel: '故宫博物院微信小程序',
        })}
      />
    )
    expect(screen.getByText('¥40')).toBeTruthy()
    expect(screen.getByText('当季实查')).toBeTruthy()
    expect(screen.getByText(/11-3月淡季¥40，旺季¥60/)).toBeTruthy()

    rerender(
      <SpotCard
        {...spotCallbacks}
        attraction={baseSpot({
          name: '中国国家博物馆',
          ticket_price: 0,
          price_type: 'free_reservation',
          price_source: 'web_live',
          reservation_required: true,
          official_channel: '国家博物馆公众号',
        })}
      />
    )
    expect(screen.getByText('免费 · 需预约')).toBeTruthy()
  })
})

describe('BudgetPanel unverified ticket disclosure', () => {
  it('shows unverified count caveat and per-row label instead of fake 0 or 60', () => {
    const plan: TripPlan = {
      city: '北京',
      start_date: '2026-12-20',
      end_date: '2026-12-20',
      days: [
        {
          date: '2026-12-20',
          day_index: 0,
          city: '北京',
          description: 'Day 1',
          transportation: '公共交通',
          accommodation: '中端舒适',
          attractions: [
            baseSpot({ name: '故宫博物院', ticket_price: 40, price_type: 'seasonal' }),
            baseSpot({ name: '神秘景点', ticket_price: null, price_type: 'unknown' }),
          ],
          meals: [],
        },
      ],
      weather_info: [],
      overall_suggestions: '',
      budget: {
        total_attractions: 40,
        total_hotels: 0,
        total_meals: 0,
        total_transportation: 45,
        total_inter_city_transport: 0,
        total: 85,
        unverified_ticket_count: 1,
      },
    }

    render(<BudgetPanel plan={plan} />)
    expect(screen.getByText('另有 1 处以官方为准，未计入')).toBeTruthy()
    expect(screen.getByText('以官方为准')).toBeTruthy()
  })
})
