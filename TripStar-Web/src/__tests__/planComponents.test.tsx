import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import TripStickyBar from '@/components/result/TripStickyBar'
import TripTimeline from '@/components/result/TripTimeline'
import type { Attraction, DayPlan, TripPlan } from '@/types/trip'

const stickyPlan: TripPlan = {
  city: '北京',
  cities: ['北京'],
  start_date: '2027-01-01',
  end_date: '2027-01-02',
  days: [
    { date: '2027-01-01', day_index: 0, description: '', transportation: '', accommodation: '', attractions: [], meals: [] },
    { date: '2027-01-02', day_index: 1, description: '', transportation: '', accommodation: '', attractions: [], meals: [] },
  ],
  weather_info: [],
  overall_suggestions: '',
}

const renderStickyBar = (strategyUsed: string) =>
  render(
    <TripStickyBar
      plan={stickyPlan}
      targetBudget={null}
      planModeLabel="AI 智能规划"
      strategyUsed={strategyUsed}
      editMode={false}
      adjusting={false}
      onBack={() => undefined}
      onStartEdit={() => undefined}
      onSave={() => undefined}
      onCancel={() => undefined}
      onExport={() => undefined}
      onShowBudget={() => undefined}
    />
  )

describe('TripStickyBar 策略徽标', () => {
  it('AI 自由编排展示 AI 编排徽标', () => {
    renderStickyBar('ai-free')
    expect(screen.getByText('AI 编排')).toBeTruthy()
  })

  it('骨架兜底展示 AI 编排 · 算法兜底徽标', () => {
    renderStickyBar('skeleton-fallback')
    expect(screen.getByText('AI 编排 · 算法兜底')).toBeTruthy()
  })

  it('骨架兜底带修复后缀时仍展示兜底徽标', () => {
    renderStickyBar('skeleton-fallback+repair+repair')
    expect(screen.getByText('AI 编排 · 算法兜底')).toBeTruthy()
  })

  it('AI 选点路线展示算法骨架徽标', () => {
    renderStickyBar('hybrid-ai')
    expect(screen.getByText('算法骨架 · AI 选点')).toBeTruthy()
  })

  it('自动选点路线展示自动选点徽标（含修复后缀）', () => {
    renderStickyBar('hybrid-algo+repair')
    expect(screen.getByText('算法骨架 · 自动选点')).toBeTruthy()
  })

  it('旧策略不展示骨架徽标', () => {
    renderStickyBar('ai-led')
    expect(screen.queryByText('算法骨架 · AI 选点')).toBeNull()
    expect(screen.queryByText('算法骨架 · 自动选点')).toBeNull()
  })
})

const alternative: Attraction = {
  name: '景山公园',
  address: '景山前街',
  location: { longitude: 116.397, latitude: 39.925 },
  visit_duration: 90,
  description: '',
  category: '景点',
  rating: 4.6,
}

const dayWithAlternatives: DayPlan = {
  date: '2027-01-01',
  day_index: 0,
  city: '北京',
  description: '先看中轴，再去胡同',
  transportation: '公共交通',
  accommodation: '舒适型酒店',
  attractions: [],
  meals: [],
  alternatives: [alternative],
}

describe('TripTimeline 备选点', () => {
  it('展示当天备选点', () => {
    render(
      <TripTimeline
        day={dayWithAlternatives}
        dayIndex={0}
        city="北京"
        editMode={false}
        adjusting={false}
        highlightedCardId=""
        onFocus={() => undefined}
        onMove={() => undefined}
        onRemove={() => undefined}
        onReplaceHotel={() => undefined}
      />
    )

    expect(screen.getByText('备选')).toBeTruthy()
    expect(screen.getByText('景山公园')).toBeTruthy()
  })
})
