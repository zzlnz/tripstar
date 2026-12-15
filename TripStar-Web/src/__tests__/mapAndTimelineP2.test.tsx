import { createRef } from 'react'
import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import MapPanel from '@/components/result/MapPanel'
import TripTimeline, { computeReorderedIndices } from '@/components/result/TripTimeline'
import {
  buildDayMarkers,
  buildDayRouteStops,
  compactPoiLabel,
  extractPathFromAmapResult,
  extractSubPathsFromAmapResult,
  routeSegmentCacheKey,
} from '@/lib/dayRouteOrder'
import type { DayPlan } from '@/types/trip'

const sampleDay: DayPlan = {
  date: '2027-05-01',
  day_index: 0,
  city: '北京',
  description: '经典中轴线一日游',
  transportation: '地铁与步行',
  accommodation: '全季酒店',
  hotel: {
    name: '全季酒店(北京王府井大街店)',
    address: '王府井大街 88 号',
    location: { longitude: 116.4105, latitude: 39.9142 },
    price_range: '¥420-520',
    rating: '4.8',
    distance: '距市中心 0.8km',
    type: '舒适型',
  },
  meals: [
    {
      type: 'breakfast',
      name: '庆丰包子铺(王府井店)',
      location: { longitude: 116.412, latitude: 39.915 },
    },
    {
      type: 'lunch',
      name: '四季民福烤鸭店(故宫店)',
      location: { longitude: 116.4032, latitude: 39.9168 },
    },
    {
      type: 'dinner',
      name: '聚宝源涮肉(什刹海店)',
      location: { longitude: 116.387, latitude: 39.9395 },
    },
  ],
  attractions: [
    {
      name: '天安门广场',
      address: '东长安街',
      location: { longitude: 116.3975, latitude: 39.9087 },
      visit_duration: 60,
      description: '打卡广场',
      category: '地标',
      start_time: '09:00',
      end_time: '10:00',
    },
    {
      name: '故宫博物院(午门入口)',
      address: '景山前街 4 号',
      location: { longitude: 116.397, latitude: 39.9163 },
      visit_duration: 120,
      description: '核心宫殿群',
      category: '博物馆',
      start_time: '10:15',
      end_time: '12:00',
    },
    {
      name: '景山公园',
      address: '景山西街 44 号',
      location: { longitude: 116.3968, latitude: 39.9255 },
      visit_duration: 90,
      description: '俯瞰故宫',
      category: '公园',
      start_time: '14:00',
      end_time: '15:30',
    },
    {
      name: '什刹海夜游',
      address: '地安门西大街',
      location: { longitude: 116.385, latitude: 39.9412 },
      visit_duration: 90,
      description: '湖畔夜景',
      category: '夜景',
      start_time: '19:30',
      end_time: '21:00',
    },
  ],
}

describe('P2 地图路线顺序对齐与视觉降噪工具', () => {
  it('buildDayRouteStops 严格对齐时间轴：酒店 → 早餐 → 上午多站 → 午餐 → 下午 → 晚餐 → 晚间景点 → 酒店', () => {
    const stops = buildDayRouteStops(sampleDay, 0)
    expect(stops.map((s) => s.name)).toEqual([
      '酒店·全季酒店(北京王府井大街店)',
      '早餐·庆丰包子铺(王府井店)',
      '天安门广场',
      '故宫博物院(午门入口)',
      '午餐·四季民福烤鸭店(故宫店)',
      '景山公园',
      '晚餐·聚宝源涮肉(什刹海店)',
      '什刹海夜游',
      '酒店·全季酒店(北京王府井大街店)',
    ])
  })

  it('compactPoiLabel 自动去除中英文括号分店后缀并适度截断', () => {
    expect(compactPoiLabel('全季酒店(深圳香蜜湖竹子林店)', 7)).toBe('全季酒店')
    expect(compactPoiLabel('大树头下紫金八刀汤（桥东路店）', 7)).toBe('大树头下紫金八…')
    expect(compactPoiLabel('故宫博物院', 7)).toBe('故宫博物院')
  })

  it('buildDayMarkers 生成紧凑短名与稳定 cardId', () => {
    const markers = buildDayMarkers(sampleDay, 0)
    const spot2 = markers.find((m) => m.cardId === 'card-day-0-attr-1')
    expect(spot2).toBeDefined()
    expect(spot2?.badge).toBe('2')
    expect(spot2?.shortName).toBe('故宫博物院')
    expect(spot2?.timeHint).toBe('10:15-12:00')

    const hotel = markers.find((m) => m.cardId === 'card-day-0-hotel')
    expect(hotel?.badge).toBe('住')
    expect(hotel?.shortName).toBe('全季酒店')
  })

  it('routeSegmentCacheKey 与 extractPathFromAmapResult 稳定处理缓存键与道路折线', () => {
    const key = routeSegmentCacheKey('北京', 'transit', [116.39751, 39.90872], [116.39701, 39.91632])
    expect(key).toBe('北京|transit|116.3975,39.9087|116.3970,39.9163')

    const drivingPath = extractPathFromAmapResult(
      'driving',
      {
        routes: [
          {
            steps: [
              { path: [{ lng: 116.39, lat: 39.9 }, { lng: 116.4, lat: 39.91 }] },
              { path: [{ lng: 116.4, lat: 39.91 }, { lng: 116.41, lat: 39.92 }] },
            ],
          },
        ],
      },
      [116.39, 39.9],
      [116.41, 39.92]
    )
    expect(drivingPath).toEqual([
      [116.39, 39.9],
      [116.4, 39.91],
      [116.41, 39.92],
    ])

    const fallbackPath = extractPathFromAmapResult('walking', {}, [116.39, 39.9], [116.41, 39.92])
    expect(fallbackPath).toEqual([
      [116.39, 39.9],
      [116.41, 39.92],
    ])
  })

  it('extractSubPathsFromAmapResult 在公交模式下严格拆分步行段与乘车段（仅到站），并自动补齐首尾步行接驳', () => {
    const subPaths = extractSubPathsFromAmapResult(
      'transit',
      {
        plans: [
          {
            segments: [
              {
                transit_mode: 'WALK',
                distance: 320,
                transit: {
                  steps: [
                    { path: [{ lng: 120.16, lat: 30.25 }, { lng: 120.162, lat: 30.251 }] },
                  ],
                },
              },
              {
                transit_mode: 'BUS',
                distance: 4200,
                transit: {
                  // 同时有 transit.path 与 lines[0].path 时不应重复拼接
                  path: [
                    { lng: 120.162, lat: 30.251 },
                    { lng: 120.14, lat: 30.245 },
                    { lng: 120.11, lat: 30.241 },
                  ],
                  lines: [
                    {
                      name: '7路(城站火车站--灵隐)',
                      path: [
                        { lng: 120.162, lat: 30.251 },
                        { lng: 120.135, lat: 30.246 },
                        { lng: 120.11, lat: 30.241 },
                      ],
                    },
                  ],
                  on_station: { name: '龙翔桥', location: { lng: 120.162, lat: 30.251 } },
                  off_station: { name: '灵隐', location: { lng: 120.11, lat: 30.241 } },
                },
              },
            ],
          },
        ],
      },
      [120.16, 30.25],
      [120.105, 30.24] // 终点距下车站约 500m，高德省略了末段步行，应自动补一段 walk 虚线
    )

    expect(subPaths.map((s) => s.kind)).toEqual(['walk', 'bus', 'walk'])
    expect(subPaths[1].label).toBe('7路')
    expect(subPaths[1].path).toHaveLength(3)
    expect(subPaths[1].stations).toEqual([
      { name: '龙翔桥', lnglat: [120.162, 30.251], role: 'on', kind: 'bus' },
      { name: '灵隐', lnglat: [120.11, 30.241], role: 'off', kind: 'bus' },
    ])
    expect(subPaths[2].path).toEqual([
      [120.11, 30.241],
      [120.105, 30.24],
    ])
  })
})

describe('P2 时间轴拖拽索引计算与键盘/悬停交互', () => {
  it('computeReorderedIndices 正确跳过原位并计算前移/后移序列', () => {
    expect(computeReorderedIndices(4, 1, 1)).toBeNull()
    expect(computeReorderedIndices(4, 1, 2)).toBeNull()
    expect(computeReorderedIndices(4, 0, 3)).toEqual([1, 2, 0, 3])
    expect(computeReorderedIndices(4, 3, 1)).toEqual([0, 3, 1, 2])
    expect(computeReorderedIndices(4, 1, 4)).toEqual([0, 2, 3, 1])
  })

  it('TripTimeline 支持浏览态与编辑态手柄、键盘无障碍重排及悬停/定位联动', () => {
    const onFocus = vi.fn()
    const onHoverCard = vi.fn()
    const onReorderDay = vi.fn()

    const { rerender } = render(
      <TripTimeline
        day={sampleDay}
        dayIndex={0}
        city="北京"
        editMode={false}
        adjusting={false}
        highlightedCardId=""
        onFocus={onFocus}
        onHoverCard={onHoverCard}
        onMove={vi.fn()}
        onRemove={vi.fn()}
        onReplaceHotel={vi.fn()}
        onReorderDay={onReorderDay}
      />
    )

    // 悬停第一张景点卡片触发地图联动高亮
    const firstCard = document.getElementById('card-day-0-attr-0')!
    fireEvent.mouseEnter(firstCard)
    expect(onHoverCard).toHaveBeenCalledWith('card-day-0-attr-0')
    fireEvent.mouseLeave(firstCard)
    expect(onHoverCard).toHaveBeenCalledWith(null)

    // 点击「地图定位」透传 cardId
    const focusBtns = screen.getAllByRole('button', { name: /地图定位/ })
    fireEvent.click(focusBtns[0])
    expect(onFocus).toHaveBeenCalledWith(
      sampleDay.attractions[0].location,
      '天安门广场',
      'card-day-0-attr-0'
    )

    // 键盘抓起 + 方向下键移动触发重排回调
    const firstHandle = screen.getByRole('button', { name: /调整「天安门广场」顺序/ })
    fireEvent.keyDown(firstHandle, { key: ' ' })
    expect(firstHandle.getAttribute('aria-pressed')).toBe('true')
    fireEvent.keyDown(firstHandle, { key: 'ArrowDown' })
    expect(onReorderDay).toHaveBeenCalledWith(0, [1, 0, 2, 3])

    // 编辑模式下依然保留拖拽手柄、景点「换一个」与餐饮「换一家」，消除浏览/编辑态割裂
    rerender(
      <TripTimeline
        day={sampleDay}
        dayIndex={0}
        city="北京"
        editMode={true}
        adjusting={false}
        highlightedCardId=""
        onFocus={onFocus}
        onHoverCard={onHoverCard}
        onMove={vi.fn()}
        onRemove={vi.fn()}
        onReplaceHotel={vi.fn()}
        onSwapSimilar={vi.fn()}
        onSwapMeal={vi.fn()}
        onReorderDay={onReorderDay}
      />
    )
    expect(screen.getByRole('button', { name: /调整「天安门广场」顺序/ })).toBeTruthy()
    expect(screen.getAllByRole('button', { name: /换一个/ }).length).toBeGreaterThan(0)
    expect(screen.getAllByRole('button', { name: /换一家/ }).length).toBeGreaterThan(0)
  })
})

describe('P2 MapPanel 工具栏、分段聚焦与大屏切换交互', () => {
  it('支持路段点击高亮、一键全览与展开大屏地图', () => {
    const containerRef = createRef<HTMLDivElement | null>()
    const onSelectSegment = vi.fn()
    const onFitAll = vi.fn()
    const onExpandedChange = vi.fn()
    const onHoverSegmentCard = vi.fn()

    render(
      <MapPanel
        containerRef={containerRef}
        mode="transit"
        onModeChange={vi.fn()}
        segments={[
          {
            from: '酒店·全季酒店',
            to: '天安门广场',
            fromCardId: 'card-day-0-hotel',
            toCardId: 'card-day-0-attr-0',
            durationText: '约 18 分钟',
            stepsText: '地铁1号线 2站',
            cached: true,
          },
        ]}
        selectedSegmentIndex={null}
        onSelectSegment={onSelectSegment}
        onFitAll={onFitAll}
        onResize={vi.fn()}
        onHoverSegmentCard={onHoverSegmentCard}
        expanded={false}
        onExpandedChange={onExpandedChange}
        error=""
        city="北京"
        dayLabel="Day 1"
      />
    )

    expect(screen.getAllByText(/已缓存秒开/).length).toBeGreaterThan(0)
    expect(screen.getAllByLabelText('公交路线图例').length).toBeGreaterThan(0)
    expect(screen.getAllByText(/步行接驳/).length).toBeGreaterThan(0)

    const segBtn = screen.getAllByRole('button', { name: /酒店·全季酒店 → 天安门广场/ })[0]
    fireEvent.mouseEnter(segBtn)
    expect(onHoverSegmentCard).toHaveBeenCalledWith('card-day-0-attr-0')
    fireEvent.click(segBtn)
    expect(onSelectSegment).toHaveBeenCalledWith(0)

    fireEvent.click(screen.getByRole('button', { name: '重置地图全览' }))
    expect(onFitAll).toHaveBeenCalledTimes(1)

    fireEvent.click(screen.getByRole('button', { name: '展开大屏地图' }))
    expect(onExpandedChange).toHaveBeenCalledWith(true)
  })
})
