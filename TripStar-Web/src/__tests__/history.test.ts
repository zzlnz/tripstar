import { beforeEach, describe, expect, it } from 'vitest'
import { findPlanHistory, listPlanHistory, savePlanHistory } from '@/lib/history'
import type { TripPlan } from '@/types/trip'

const plan = (city: string): TripPlan => ({
  city,
  cities: [city],
  start_date: '2026-10-01',
  end_date: '2026-10-02',
  days: [
    { date: '2026-10-01', day_index: 0, description: '', transportation: '', accommodation: '', attractions: [], meals: [] },
  ],
  weather_info: [],
  overall_suggestions: '',
})

describe('local history', () => {
  beforeEach(() => window.localStorage.clear())

  it('保存后可按 id 打开，并用城市-日期兜底 local', () => {
    savePlanHistory({
      city: '北京',
      cities: ['北京'],
      start_date: '2026-10-01',
      end_date: '2026-10-02',
      travel_days: 1,
      plan: plan('北京'),
      plan_message: '',
      target_budget: 3000,
      mode: 'autonomous',
    })

    const entries = listPlanHistory()
    expect(entries).toHaveLength(1)
    expect(entries[0].plan_id).toBe('北京-2026-10-01')
    expect(findPlanHistory('北京-2026-10-01')?.city).toBe('北京')
  })

  it('相同 plan_id 覆盖且最多保留 8 条', () => {
    for (let index = 0; index < 10; index++) {
      savePlanHistory({
        plan_id: `plan-${index}`,
        city: `城市${index}`,
        cities: [],
        start_date: '2026-10-01',
        end_date: '2026-10-02',
        travel_days: 1,
        plan: plan(`城市${index}`),
        plan_message: '',
        target_budget: null,
        mode: 'autonomous',
      })
    }
    expect(listPlanHistory()).toHaveLength(8)
    expect(listPlanHistory()[0].plan_id).toBe('plan-9')

    savePlanHistory({
      plan_id: 'plan-9',
      city: '更新后的城市',
      cities: [],
      start_date: '2026-10-01',
      end_date: '2026-10-02',
      travel_days: 1,
      plan: plan('更新后的城市'),
      plan_message: '',
      target_budget: null,
      mode: 'autonomous',
    })
    expect(listPlanHistory()).toHaveLength(8)
    expect(findPlanHistory('plan-9')?.city).toBe('更新后的城市')
  })
})
