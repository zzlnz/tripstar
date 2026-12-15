import { describe, expect, it } from 'vitest'
import { splitAttractionsByMealSlots } from '@/components/result/TripTimeline'
import type { Attraction } from '@/types/trip'

const makeSpot = (name: string, startTime?: string): Attraction => ({
  name,
  address: '测试路',
  location: { longitude: 116.4, latitude: 39.9 },
  visit_duration: 90,
  description: '',
  category: '景点',
  rating: 4.7,
  start_time: startTime,
})

describe('splitAttractionsByMealSlots 智能三餐分段', () => {
  it('上午多个景点均归入 morning 而不被错分到午餐后', () => {
    const spots = [
      makeSpot('天安门广场', '09:00'),
      makeSpot('故宫博物院', '10:30'),
      makeSpot('景山公园', '14:00'),
      makeSpot('北海公园', '16:00'),
      makeSpot('什刹海夜游', '19:30'),
    ]

    const result = splitAttractionsByMealSlots(spots)
    expect(result.morning.map((x) => x.attraction.name)).toEqual(['天安门广场', '故宫博物院'])
    expect(result.afternoon.map((x) => x.attraction.name)).toEqual(['景山公园', '北海公园'])
    expect(result.evening.map((x) => x.attraction.name)).toEqual(['什刹海夜游'])
  })

  it('无 start_time 时按数量回退分段（2 个拆成 1+1，3 个及以上上午排 2 个）', () => {
    const twoSpots = [makeSpot('景点A'), makeSpot('景点B')]
    const splitTwo = splitAttractionsByMealSlots(twoSpots)
    expect(splitTwo.morning.map((x) => x.index)).toEqual([0])
    expect(splitTwo.afternoon.map((x) => x.index)).toEqual([1])
    expect(splitTwo.evening).toEqual([])

    const fourSpots = [makeSpot('A'), makeSpot('B'), makeSpot('C'), makeSpot('D')]
    const splitFour = splitAttractionsByMealSlots(fourSpots)
    expect(splitFour.morning.map((x) => x.index)).toEqual([0, 1])
    expect(splitFour.afternoon.map((x) => x.index)).toEqual([2, 3])
    expect(splitFour.evening).toEqual([])
  })
})
