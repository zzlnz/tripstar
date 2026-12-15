import { render, screen, fireEvent } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import HotelCard from '@/components/result/HotelCard'
import MealCard from '@/components/result/MealCard'
import SpotCard from '@/components/result/SpotCard'
import PlanForm from '@/components/plan/PlanForm'
import PoiBrowseGrid from '@/components/poi/PoiBrowseGrid'
import { buildDayMarkers, buildDrivingWithParkingSubPaths, isWaterBodyTarget } from '@/lib/dayRouteOrder'
import type { Attraction, DayPlan, Hotel } from '@/types/trip'

describe('M1-M4 前端动态作息、多业态卡片与小红书攻略入口', () => {
  const sampleHotel: Hotel = {
    name: '亚朵酒店(杭州西湖湖滨店)',
    address: '延安路88号',
    location: { longitude: 120.163, latitude: 30.256 },
    price_range: '¥420-560',
    rating: '4.8',
    distance: '距西湖 600m',
    type: '中端舒适',
    estimated_cost: 460,
    chain_brand: '亚朵',
    hotel_tier: '中端舒适',
  }

  it('HotelCard 展示后端动态回酒店时间（如 23:00）而非硬编码 21:00', () => {
    render(
      <HotelCard
        hotel={sampleHotel}
        dayIndex={0}
        city="杭州"
        returnTime="23:00"
        editMode={false}
        adjusting={false}
        highlighted={false}
        onFocus={vi.fn()}
        onXhs={vi.fn()}
        onNav={vi.fn()}
        onReplace={vi.fn()}
      />
    )
    expect(screen.getByText('23:00')).toBeTruthy()
    expect(screen.getByText('回酒店休息')).toBeTruthy()
  })

  it('buildDayMarkers 使用 day.hotel_return_time 生成地图酒店时间提示', () => {
    const day: DayPlan = {
      date: '2026-12-20',
      day_index: 0,
      city: '杭州',
      description: '西湖微醺日',
      transportation: '公共交通',
      accommodation: '中端舒适',
      hotel: sampleHotel,
      attractions: [],
      meals: [],
      hotel_return_time: '23:15',
    }
    const markers = buildDayMarkers(day, 0)
    const hotelMarker = markers.find((m) => m.kind === 'hotel')
    expect(hotelMarker?.timeHint).toBe('23:15 回酒店')
  })

  it('SpotCard 展示晚间微醺业态徽章（nightlife）', () => {
    const bar: Attraction = {
      name: '南山路威士忌清吧',
      address: '南山路188号',
      location: { longitude: 120.158, latitude: 30.242 },
      visit_duration: 105,
      description: '西湖边隐藏式清吧',
      category: '酒吧',
      rating: 4.8,
      start_time: '20:30',
      end_time: '22:30',
      activity_kind: 'nightlife',
      slot_label: '晚间微醺',
    }
    render(
      <SpotCard
        attraction={bar}
        index={2}
        total={3}
        dayIndex={0}
        time="20:30-22:30"
        timeLabel="晚间微醺"
        city="杭州"
        editMode={false}
        highlighted={false}
        onFocus={vi.fn()}
        onXhs={vi.fn()}
        onNav={vi.fn()}
        onMove={vi.fn()}
        onRemove={vi.fn()}
      />
    )
    expect(screen.getAllByText('晚间微醺').length).toBeGreaterThanOrEqual(1)
  })

  it('PlanForm 补充要求旁提供可展开的小红书攻略粘贴提取入口', () => {
    render(<PlanForm submitting={false} onSubmit={vi.fn()} />)
    const toggleBtn = screen.getByRole('button', { name: /粘贴小红书攻略提取/ })
    expect(toggleBtn).toBeTruthy()
    fireEvent.click(toggleBtn)
    expect(screen.getByPlaceholderText(/粘贴小红书攻略原文/)).toBeTruthy()
  })

  it('需求 13: 驾车模式拆出停车场 P 标与步行虚线段，且西湖水域严禁穿水直线', () => {
    expect(isWaterBodyTarget('杭州西湖风景名胜区')).toBe(true)
    const driveCoords: Array<[number, number]> = [
      [120.163, 30.256],
      [120.158, 30.252],
      [120.156, 30.249], // 湖滨停车场路边
    ]
    const lakeCenter: [number, number] = [120.145, 30.245] // 湖心水面坐标（距停车场 >1km）
    const subPaths = buildDrivingWithParkingSubPaths({
      driveCoords,
      origin: [120.163, 30.256],
      dest: lakeCenter,
      destName: '杭州西湖风景名胜区',
      parking: { name: '湖滨公园停车场', lnglat: [120.156, 30.249] },
    })
    // 驾车实线止步于停车场且附带 P 标记；未拿到岸边步行轨迹时绝不向湖心补画穿水直线
    expect(subPaths.length).toBe(1)
    expect(subPaths[0].kind).toBe('drive')
    expect(subPaths[0].stations?.[0]?.kind).toBe('parking')
    expect(subPaths[0].stations?.[0]?.name).toBe('湖滨公园停车场')

    // 若有真实步行轨迹，则拆分为 drive(实线) + walk(虚线) 两段
    const withWalk = buildDrivingWithParkingSubPaths({
      driveCoords,
      walkCoords: [
        [120.156, 30.249],
        [120.154, 30.248],
      ],
      origin: [120.163, 30.256],
      dest: lakeCenter,
      destName: '杭州西湖风景名胜区',
      parking: { name: '湖滨公园停车场', lnglat: [120.156, 30.249] },
      walkDistanceMeters: 240,
    })
    expect(withWalk.map((s) => s.kind)).toEqual(['drive', 'walk'])
  })

  it('需求 12: SpotCard 展示商场「逛街购物」徽章与消费参考标签', () => {
    const mall: Attraction = {
      name: 'KK ONE京基百纳时代',
      address: '福田区滨河大道9289号',
      location: { longitude: 114.027, latitude: 22.528 },
      visit_duration: 120,
      description: '深圳热门时尚购物中心',
      category: '购物中心',
      rating: 4.7,
      ticket_price: 0,
      activity_kind: 'shopping',
      slot_label: '逛街购物',
    }
    render(
      <SpotCard
        attraction={mall}
        index={0}
        total={2}
        dayIndex={0}
        time="14:00-16:00"
        timeLabel="下午游玩"
        city="深圳"
        editMode={false}
        highlighted={false}
        onFocus={vi.fn()}
        onXhs={vi.fn()}
        onNav={vi.fn()}
        onMove={vi.fn()}
        onRemove={vi.fn()}
      />
    )
    expect(screen.getByText('逛街购物')).toBeTruthy()
    expect(screen.getByText('消费参考')).toBeTruthy()
  })

  it('PoiBrowseGrid 对未证实无价格的自动拉取 POI 不展示价格，仅对 0 显示免费开放、对实价显示价格', () => {
    render(
      <PoiBrowseGrid
        items={[
          {
            id: 101,
            city: '深圳',
            name: 'KK one时尚潮流购物中心',
            category: 'ATTRACTION',
            address: '福田区滨河大道',
            rating: 4.7,
            openTime: '10:00-22:00',
            isIndoor: 1,
            refPrice: null,
            minPrice: null,
            skuCount: 0,
            status: 1,
          },
          {
            id: 102,
            city: '深圳',
            name: '莲花山公园',
            category: 'ATTRACTION',
            address: '福田区红荔路',
            rating: 4.8,
            openTime: '06:00-23:00',
            isIndoor: 0,
            refPrice: 0,
            minPrice: 0,
            skuCount: 0,
            status: 1,
          },
          {
            id: 103,
            city: '深圳',
            name: '世界之窗',
            category: 'ATTRACTION',
            address: '南山区深南大道',
            rating: 4.7,
            openTime: '09:00-21:30',
            isIndoor: 0,
            refPrice: 220,
            minPrice: 220,
            skuCount: 1,
            totalAvailableStock: 100,
            status: 1,
          },
        ]}
        loading={false}
        isInWishlist={() => false}
        onToggleWishlist={vi.fn()}
        onOpenDetail={vi.fn()}
        onResetFilters={vi.fn()}
      />
    )
    expect(screen.queryByText(/¥50/)).toBeNull()
    expect(screen.getByText('免费开放')).toBeTruthy()
    expect(screen.getByText('¥220 起')).toBeTruthy()
    // 确认无价格卡片不包含 ¥ 符号或免费开放
    const kkCard = screen.getByText('KK one时尚潮流购物中心').closest('article')
    expect(kkCard?.textContent).not.toContain('¥')
    expect(kkCard?.textContent).not.toContain('免费')
  })

  it('MealCard 展示酒店旁早餐徽章且无实价时不显示虚假价格', () => {
    render(
      <MealCard
        meal={{
          type: 'breakfast',
          name: '知味观早点铺',
          address: '延安路100号',
          description: '距酒店约 180m（步行约 2 分钟）',
          estimated_cost: null,
        }}
        time="08:00"
        timeLabel="早餐"
        city="杭州"
        dayIndex={0}
        highlighted={false}
        onFocus={vi.fn()}
        onXhs={vi.fn()}
        onNav={vi.fn()}
      />
    )
    expect(screen.getAllByText('早餐').length).toBeGreaterThanOrEqual(1)
    expect(screen.getByText('酒店旁')).toBeTruthy()
    expect(screen.getByText('知味观早点铺')).toBeTruthy()
    expect(screen.queryByText(/约 ¥/)).toBeNull()
  })
})
