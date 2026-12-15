import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import TripTimeline from '@/components/result/TripTimeline'
import { buildDayMarkers } from '@/lib/dayRouteOrder'
import {
  clockDuration,
  endFromDuration,
  formatClock,
  formatDurationCN,
  parseClock,
  safeClock,
  shiftClock,
  validateTimeRange,
} from '@/lib/timeAdjust'
import type { DayPlan } from '@/types/trip'

const makeDay = (overrides: Partial<DayPlan> = {}): DayPlan => ({
  date: '2026-12-20',
  day_index: 0,
  city: '深圳',
  description: '深圳一日游',
  transportation: '地铁',
  accommodation: '全季酒店',
  hotel: {
    name: '全季酒店(深业上城店)',
    address: '福田区',
    location: { longitude: 114.06, latitude: 22.56 },
    price_range: '¥420-520',
    rating: '4.8',
    distance: '距市中心 0.8km',
    type: '舒适型',
  },
  hotel_return_time: '21:00',
  meals: [
    { type: 'breakfast', name: '酒店旁早点铺', start_time: '07:40' },
    {
      type: 'lunch',
      name: '牛肉胡辣汤',
      start_time: '12:30',
      location: { longitude: 114.05, latitude: 22.55 },
    },
  ],
  attractions: [
    {
      name: '深业上城',
      address: '皇岗路',
      location: { longitude: 114.06, latitude: 22.56 },
      visit_duration: 120,
      description: '商场与展馆',
      start_time: '09:30',
      end_time: '11:30',
    },
    {
      name: '深圳博物馆新馆',
      address: '市民中心',
      location: { longitude: 114.06, latitude: 22.54 },
      visit_duration: 120,
      description: '免费预约',
      start_time: '11:50',
      end_time: '13:50',
    },
  ],
  ...overrides,
})

const baseProps = {
  dayIndex: 0,
  city: '深圳',
  editMode: false,
  adjusting: false,
  highlightedCardId: '',
  onFocus: vi.fn(),
  onMove: vi.fn(),
  onRemove: vi.fn(),
  onReplaceHotel: vi.fn(),
}

describe('时间调控工具', () => {
  it('解析、格式化与平移时间', () => {
    expect(parseClock('09:30')).toBe(570)
    expect(parseClock('9:5')).toBeNull()
    expect(parseClock('24:00')).toBeNull()
    expect(formatClock(570)).toBe('09:30')
    expect(formatClock(24 * 60 + 10)).toBe('23:59')
    expect(shiftClock('09:30', 45)).toBe('10:15')
    expect(shiftClock('09:30', -600)).toBeNull()
    expect(safeClock('9:30')).toBe('09:30')
    expect(safeClock('约 9 点')).toBe('')
    expect(clockDuration('09:30', '11:30')).toBe(120)
    expect(clockDuration('11:30', '11:30')).toBeNull()
    expect(endFromDuration('14:00', 90)).toBe('15:30')
    expect(formatDurationCN(90)).toBe('1 小时 30 分钟')
    expect(formatDurationCN(120)).toBe('2 小时')
  })

  it('校验起止时间并提示异常', () => {
    expect(validateTimeRange('09:30', '11:30').ok).toBe(true)
    expect(validateTimeRange('11:30', '09:30').message).toContain('晚于')
    expect(validateTimeRange('09:30', '09:40').message).toContain('15 分钟')
    expect(validateTimeRange('9:30', '11:30').ok).toBe(true)
    expect(validateTimeRange('9:30', '11:3').ok).toBe(false)
  })
})

describe('TripTimeline 左侧时间自由调控', () => {
  it('点击景点时间可改起止时间，并按开始时间变化顺延后续景点', () => {
    const onUpdateAttractionTime = vi.fn()
    render(
      <TripTimeline
        {...baseProps}
        day={makeDay()}
        onUpdateAttractionTime={onUpdateAttractionTime}
      />
    )

    fireEvent.click(screen.getByRole('button', { name: /调整「深业上城」时间/ }))
    expect(screen.getByRole('dialog', { name: /调整「深业上城」时间/ })).toBeTruthy()

    fireEvent.change(screen.getByLabelText('开始时间'), { target: { value: '10:00' } })
    fireEvent.change(screen.getByLabelText('结束时间'), { target: { value: '12:00' } })
    expect(screen.getByText(/顺延当天后续行程/)).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: /应用/ }))

    expect(onUpdateAttractionTime).toHaveBeenCalledWith(0, 0, '10:00', '12:00', true)
  })

  it('餐饮与回酒店时间按自定义时间展示，并可打开单点时间调控器', () => {
    const onUpdateMealTime = vi.fn()
    const onUpdateHotelReturnTime = vi.fn()
    render(
      <TripTimeline
        {...baseProps}
        day={makeDay()}
        onUpdateMealTime={onUpdateMealTime}
        onUpdateHotelReturnTime={onUpdateHotelReturnTime}
      />
    )

    expect(screen.getByText('07:40')).toBeTruthy()
    expect(screen.getByText('12:30')).toBeTruthy()

    fireEvent.click(screen.getByRole('button', { name: /调整「牛肉胡辣汤」时间，当前 12:30/ }))
    fireEvent.change(screen.getByLabelText('用餐时间'), { target: { value: '13:10' } })
    fireEvent.click(screen.getByRole('button', { name: /应用/ }))
    expect(onUpdateMealTime).toHaveBeenCalledWith(0, 1, '13:10')

    fireEvent.click(screen.getByRole('button', { name: /调整回到酒店时间，当前 21:00/ }))
    fireEvent.change(screen.getByLabelText('回到酒店时间'), { target: { value: '21:40' } })
    fireEvent.click(screen.getByRole('button', { name: /应用/ }))
    expect(onUpdateHotelReturnTime).toHaveBeenCalledWith(0, '21:40')
  })

  it('地图餐饮标记同步使用自定义用餐时间', () => {
    const markers = buildDayMarkers(makeDay(), 0)
    const lunch = markers.find((marker) => marker.cardId === 'card-day-0-meal-lunch-牛肉胡辣汤')
    expect(lunch?.timeHint).toBe('12:30 午餐')
  })
})