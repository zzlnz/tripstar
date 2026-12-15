import type { Attraction, DayPlan, Location, Meal } from '@/types/trip'

export interface SlottedAttraction {
  attraction: Attraction
  index: number
}

export interface MealSlotSplit {
  morning: SlottedAttraction[]
  afternoon: SlottedAttraction[]
  evening: SlottedAttraction[]
}

export type DayMarkerKind = 'attraction' | 'meal' | 'hotel'

export interface DayMapMarkerSpec {
  cardId: string
  kind: DayMarkerKind
  badge: string
  name: string
  shortName: string
  color: string
  lnglat: [number, number]
  timeHint: string
  imageUrl?: string
}

export interface DayRouteStop {
  cardId: string
  kind: DayMarkerKind
  name: string
  shortName: string
  lnglat: [number, number]
}

const parseStartMinutes = (raw?: string): number | null => {
  if (!raw) return null
  const match = raw.trim().match(/^(\d{1,2}):(\d{2})/)
  if (!match) return null
  const hours = Number(match[1])
  const minutes = Number(match[2])
  if (!Number.isFinite(hours) || !Number.isFinite(minutes) || hours > 23 || minutes > 59) return null
  return hours * 60 + minutes
}

/** 根据真实 start_time 智能分配景点到早/午/晚三餐区间；无时间字段时按数量稳健分段。 */
export const splitAttractionsByMealSlots = (attractions: Attraction[]): MealSlotSplit => {
  const morning: SlottedAttraction[] = []
  const afternoon: SlottedAttraction[] = []
  const evening: SlottedAttraction[] = []

  const parsed = attractions.map((attraction, index) => ({
    attraction,
    index,
    minutes: parseStartMinutes(attraction.start_time),
  }))

  const hasAnyValidTime = parsed.some((item) => item.minutes !== null)

  if (hasAnyValidTime) {
    let lastMinutes = 9 * 60 + 30
    parsed.forEach((item) => {
      const m = item.minutes ?? lastMinutes
      lastMinutes = m
      if (m < 12 * 60) {
        morning.push({ attraction: item.attraction, index: item.index })
      } else if (m < 18 * 60) {
        afternoon.push({ attraction: item.attraction, index: item.index })
      } else {
        evening.push({ attraction: item.attraction, index: item.index })
      }
    })
    return { morning, afternoon, evening }
  }

  // 旧数据或手动排程无 start_time 时：3 个及以上景点上午排 2 个，否则上午排 1 个
  const morningCutoff = attractions.length >= 3 ? 2 : 1
  parsed.forEach((item) => {
    if (item.index < morningCutoff) {
      morning.push({ attraction: item.attraction, index: item.index })
    } else {
      afternoon.push({ attraction: item.attraction, index: item.index })
    }
  })
  return { morning, afternoon, evening }
}

/** 清理括号分店/区域后缀并压缩为地图紧凑标签，避免地图胶囊互相遮挡。 */
export const compactPoiLabel = (rawName: string, maxLen = 7): string => {
  const cleaned = (rawName || '')
    .replace(/[（(][^()（）]{1,24}[）)]/g, '')
    .replace(/\s+/g, ' ')
    .trim()
  const base = cleaned || (rawName || '').trim()
  if (base.length <= maxLen) return base
  return `${base.slice(0, maxLen)}…`
}

export const toLngLat = (location?: Location | null): [number, number] | null => {
  if (!location) return null
  const lng = Number(location.longitude)
  const lat = Number(location.latitude)
  if (!Number.isFinite(lng) || !Number.isFinite(lat) || (lng === 0 && lat === 0)) return null
  return [lng, lat]
}

const mealTypeShort = (type?: string) => {
  switch (type) {
    case 'breakfast':
      return '早'
    case 'lunch':
      return '午'
    case 'dinner':
      return '晚'
    case 'snack':
      return '小'
    default:
      return '餐'
  }
}

const mealTypeLabel = (type?: string) => {
  switch (type) {
    case 'breakfast':
      return '早餐'
    case 'lunch':
      return '午餐'
    case 'dinner':
      return '晚餐'
    case 'snack':
      return '小吃'
    default:
      return '餐食'
  }
}

const mealTimeHint = (meal: Meal) => {
  const explicit = meal.start_time?.trim()
  if (explicit) return `${explicit} ${mealTypeLabel(meal.type)}`
  switch (meal.type) {
    case 'breakfast':
      return '08:00 早餐'
    case 'lunch':
      return '12:00 午餐'
    case 'dinner':
      return '18:00 晚餐'
    case 'snack':
      return '19:30 小吃'
    default:
      return '餐饮'
  }
}

/** 生成当日所有有效坐标的地图标记列表（景点 + 餐饮 + 酒店）。 */
export const buildDayMarkers = (day: DayPlan, dayIndex: number): DayMapMarkerSpec[] => {
  const markers: DayMapMarkerSpec[] = []

  ;(day.attractions ?? []).forEach((attraction, idx) => {
    const lnglat = toLngLat(attraction.location)
    if (!lnglat) return
    const timeRange = attraction.start_time && attraction.end_time
      ? `${attraction.start_time}-${attraction.end_time}`
      : attraction.start_time || `第 ${idx + 1} 站`
    markers.push({
      cardId: `card-day-${dayIndex}-attr-${idx}`,
      kind: 'attraction',
      badge: String(idx + 1),
      name: attraction.name,
      shortName: compactPoiLabel(attraction.name, 7),
      color: '#0f766e',
      lnglat,
      timeHint: timeRange,
      imageUrl: attraction.image_url,
    })
  })

  ;(day.meals ?? []).forEach((meal) => {
    const lnglat = toLngLat(meal.location)
    if (!lnglat) return
    markers.push({
      cardId: `card-day-${dayIndex}-meal-${meal.type}-${meal.name}`,
      kind: 'meal',
      badge: mealTypeShort(meal.type),
      name: meal.name,
      shortName: compactPoiLabel(meal.name, 6),
      color: '#ea580c',
      lnglat,
      timeHint: mealTimeHint(meal),
      imageUrl: meal.image_url,
    })
  })

  const hotelLngLat = toLngLat(day.hotel?.location)
  if (day.hotel && hotelLngLat) {
    const returnTime = day.hotel_return_time?.trim() || '21:00'
    markers.push({
      cardId: `card-day-${dayIndex}-hotel`,
      kind: 'hotel',
      badge: '住',
      name: day.hotel.name,
      shortName: compactPoiLabel(day.hotel.name, 6),
      color: '#4f46e5',
      lnglat: hotelLngLat,
      timeHint: `${returnTime} 回酒店`,
      imageUrl: day.hotel.image_url,
    })
  }

  return markers
}

/**
 * 按与 TripTimeline 100% 一致的顺序构建当日路线节点：
 * 酒店出发 → 早餐 → 上午景点 → 午餐 → 下午景点 → 晚餐/小吃 → 晚间景点 → 返回酒店。
 */
export const buildDayRouteStops = (day: DayPlan, dayIndex: number): DayRouteStop[] => {
  const stops: DayRouteStop[] = []
  const pushStop = (stop: DayRouteStop | null) => {
    if (!stop) return
    const last = stops[stops.length - 1]
    if (
      last &&
      Math.abs(last.lnglat[0] - stop.lnglat[0]) < 0.0002 &&
      Math.abs(last.lnglat[1] - stop.lnglat[1]) < 0.0002
    ) {
      return
    }
    stops.push(stop)
  }

  const meals = day.meals ?? []
  const attractions = day.attractions ?? []
  const slots = splitAttractionsByMealSlots(attractions)

  const hotelLngLat = toLngLat(day.hotel?.location)
  const hotelStop: DayRouteStop | null =
    day.hotel && hotelLngLat
      ? {
          cardId: `card-day-${dayIndex}-hotel`,
          kind: 'hotel',
          name: `酒店·${day.hotel.name || '入住酒店'}`,
          shortName: compactPoiLabel(day.hotel.name || '酒店', 6),
          lnglat: hotelLngLat,
        }
      : null

  const mealToStop = (meal: Meal): DayRouteStop | null => {
    const lnglat = toLngLat(meal.location)
    if (!lnglat) return null
    return {
      cardId: `card-day-${dayIndex}-meal-${meal.type}-${meal.name}`,
      kind: 'meal',
      name: `${mealTypeLabel(meal.type)}·${meal.name}`,
      shortName: compactPoiLabel(meal.name, 6),
      lnglat,
    }
  }

  const attrToStop = (item: SlottedAttraction): DayRouteStop | null => {
    const lnglat = toLngLat(item.attraction.location)
    if (!lnglat) return null
    return {
      cardId: `card-day-${dayIndex}-attr-${item.index}`,
      kind: 'attraction',
      name: item.attraction.name,
      shortName: compactPoiLabel(item.attraction.name, 7),
      lnglat,
    }
  }

  pushStop(hotelStop)
  meals.filter((m) => m.type === 'breakfast').forEach((m) => pushStop(mealToStop(m)))
  slots.morning.forEach((item) => pushStop(attrToStop(item)))
  meals.filter((m) => m.type === 'lunch').forEach((m) => pushStop(mealToStop(m)))
  slots.afternoon.forEach((item) => pushStop(attrToStop(item)))
  meals
    .filter((m) => m.type !== 'breakfast' && m.type !== 'lunch')
    .forEach((m) => pushStop(mealToStop(m)))
  slots.evening.forEach((item) => pushStop(attrToStop(item)))
  pushStop(hotelStop)

  return stops
}

/** 路线分段缓存键（四舍五入至 ~11m 精度，跨天或切模式命中率高）。 */
export const routeSegmentCacheKey = (
  city: string,
  mode: string,
  origin: [number, number],
  dest: [number, number]
): string =>
  `${(city || '').trim()}|${mode}|${origin[0].toFixed(4)},${origin[1].toFixed(4)}|${dest[0].toFixed(4)},${dest[1].toFixed(4)}`

export type RouteSubPathKind = 'walk' | 'subway' | 'bus' | 'drive' | 'fallback'

export interface RouteStationPoint {
  name: string
  lnglat: [number, number]
  role: 'on' | 'off' | 'park'
  kind: 'subway' | 'bus' | 'parking'
}

export interface RouteSubPath {
  kind: RouteSubPathKind
  path: Array<[number, number]>
  label?: string
  distance?: number
  stations?: RouteStationPoint[]
}

const normalizeLngLatPair = (pt: any): [number, number] | null => {
  if (!pt) return null
  if (Array.isArray(pt) && pt.length >= 2) {
    const lng = Number(pt[0])
    const lat = Number(pt[1])
    return Number.isFinite(lng) && Number.isFinite(lat) ? [lng, lat] : null
  }
  const lng = typeof pt.getLng === 'function' ? Number(pt.getLng()) : Number(pt.lng ?? pt.longitude)
  const lat = typeof pt.getLat === 'function' ? Number(pt.getLat()) : Number(pt.lat ?? pt.latitude)
  return Number.isFinite(lng) && Number.isFinite(lat) ? [lng, lat] : null
}

export const approxDistanceMeters = (a: [number, number], b: [number, number]): number => {
  const radLat1 = (a[1] * Math.PI) / 180
  const radLat2 = (b[1] * Math.PI) / 180
  const dLat = radLat2 - radLat1
  const dLng = ((b[0] - a[0]) * Math.PI) / 180
  const h =
    Math.sin(dLat / 2) ** 2 +
    Math.cos(radLat1) * Math.cos(radLat2) * Math.sin(dLng / 2) ** 2
  return 6371000 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h))
}

const PEDESTRIAN_OR_WATER_KEYWORDS = [
  '西湖', '东湖', '玄武湖', '大明湖', '滇池', '洱海', '千岛湖', '太湖', '湖',
  '风景区', '风景名胜', '景区', '公园', '步行街', '古镇', '古城', '老街', '古街', '历史街区',
  '故宫', '颐和园', '圆明园', '拙政园', '园林', '植物园', '动物园', '湿地', '栈道', '海滩',
  '鼓浪屿', '岛', '寺', '山', '灵隐', '广场', '夜市', '外滩', '洪崖洞', '夫子庙', '锦里', '宽窄巷子',
]

const WATER_BODY_KEYWORDS = ['西湖', '东湖', '玄武湖', '大明湖', '滇池', '洱海', '千岛湖', '太湖', '湖', '江', '河', '海', '池', '湾']

/** 判断地点是否属于车辆禁行区/水域/大型步行景区（需要停车后步行进入）。 */
export const isPedestrianOrWaterTarget = (name?: string): boolean => {
  const text = (name || '').trim()
  if (!text) return false
  return PEDESTRIAN_OR_WATER_KEYWORDS.some((kw) => text.includes(kw))
}

/** 判断地点名称是否指向湖泊/水域，严禁在岸边可达点与湖心坐标间画穿水直线。 */
export const isWaterBodyTarget = (name?: string): boolean => {
  const text = (name || '').trim()
  if (!text) return false
  return WATER_BODY_KEYWORDS.some((kw) => text.includes(kw))
}

export interface ParkingSnapPoint {
  name: string
  lnglat: [number, number]
}

/**
 * 驾车模式分段组装（需求 13）：
 * 1. 驾车实线严格止步于真实道路/停车场终点（绝不向景区内部或水面强行拉直线）；
 * 2. 在停靠点添加 P 停车标记；
 * 3. 停车场到目的地余下路程使用高德真实步行路径（虚线）；若目的地在水域中则步行止步岸边可达点，绝不穿水。
 */
export const buildDrivingWithParkingSubPaths = (options: {
  driveCoords: Array<[number, number]>
  walkCoords?: Array<[number, number]>
  origin: [number, number]
  dest: [number, number]
  destName?: string
  parking?: ParkingSnapPoint | null
  walkDistanceMeters?: number
}): RouteSubPath[] => {
  const { driveCoords, walkCoords, origin, dest, destName, parking, walkDistanceMeters } = options
  if (!driveCoords || driveCoords.length < 2) {
    // 驾车路网无解时：水域/禁行区严禁直穿湖面，若有真实步行轨迹则仅展示步行
    if (walkCoords && walkCoords.length >= 2) {
      return [{ kind: 'walk', path: walkCoords, distance: walkDistanceMeters }]
    }
    return [{ kind: 'fallback', path: [origin, dest] }]
  }

  const driveEnd = driveCoords[driveCoords.length - 1]
  const distToDest = approxDistanceMeters(driveEnd, dest)
  const needsParkingSplit =
    Boolean(parking) || distToDest > 45 || isPedestrianOrWaterTarget(destName)

  const stations: RouteStationPoint[] | undefined = needsParkingSplit
    ? [
        {
          name: parking?.name || '近景点停车点',
          lnglat: parking?.lnglat || driveEnd,
          role: 'park',
          kind: 'parking',
        },
      ]
    : undefined

  const subPaths: RouteSubPath[] = [
    {
      kind: 'drive',
      path: driveCoords,
      label: parking?.name ? `驾车至${parking.name}` : '驾车路线',
      stations,
    },
  ]

  if (walkCoords && walkCoords.length >= 2) {
    // 若目的地是湖泊水域，过滤掉步行路径末端可能被强行吸附进湖心的大跨度跳跃点
    const safeWalk = isWaterBodyTarget(destName) ? trimWaterJumpTail(walkCoords) : walkCoords
    if (safeWalk.length >= 2) {
      subPaths.push({
        kind: 'walk',
        path: safeWalk,
        label: '停车后步行',
        distance: walkDistanceMeters,
      })
    }
  } else if (distToDest > 45 && distToDest <= 180 && !isWaterBodyTarget(destName)) {
    // 非水域且仅短距几十米未拿到步行回调时，用虚线连到入口（水域绝不画穿水直线）
    subPaths.push({
      kind: 'walk',
      path: [driveEnd, dest],
      label: '停车后步行',
      distance: Math.round(distToDest),
    })
  }

  return subPaths
}

/** 裁掉路径末端跨越 >260m 无中间路网节点的异常穿水直连尾点。 */
const trimWaterJumpTail = (coords: Array<[number, number]>): Array<[number, number]> => {
  if (coords.length <= 2) return coords
  const out = [...coords]
  while (out.length > 2) {
    const last = out[out.length - 1]
    const prev = out[out.length - 2]
    if (approxDistanceMeters(prev, last) > 260) {
      out.pop()
    } else {
      break
    }
  }
  return out
}

const appendDistinctPoint = (coords: Array<[number, number]>, pt: any) => {
  const pair = normalizeLngLatPair(pt)
  if (!pair) return
  const prev = coords[coords.length - 1]
  if (prev && Math.abs(prev[0] - pair[0]) < 1e-6 && Math.abs(prev[1] - pair[1]) < 1e-6) return
  coords.push(pair)
}

const collectPathFromSteps = (steps: any): Array<[number, number]> => {
  const coords: Array<[number, number]> = []
  if (!Array.isArray(steps)) return coords
  for (const step of steps) {
    if (Array.isArray(step?.path)) {
      step.path.forEach((pt: any) => appendDistinctPoint(coords, pt))
    }
  }
  return coords
}

const collectPathFromList = (list: any): Array<[number, number]> => {
  const coords: Array<[number, number]> = []
  if (!Array.isArray(list)) return coords
  list.forEach((pt: any) => appendDistinctPoint(coords, pt))
  return coords
}

const extractStation = (
  raw: any,
  role: 'on' | 'off',
  kind: 'subway' | 'bus'
): RouteStationPoint | null => {
  if (!raw) return null
  const lnglat = normalizeLngLatPair(raw.location ?? raw.lnglat ?? raw)
  const name = typeof raw.name === 'string' ? raw.name.trim() : ''
  if (!lnglat || !name) return null
  return { name, lnglat, role, kind }
}

/**
 * 从高德 Transfer / Driving / Walking 回调结果提取结构化子段：
 * 公交模式严格拆分「步行接驳段」与「公交/地铁乘车段（仅上车站到下车站）」，
 * 避免不同交通方式混成同一条粗线且杜绝重复拼接 path。
 */
export const extractSubPathsFromAmapResult = (
  mode: 'transit' | 'driving' | 'walking',
  result: any,
  fallbackOrigin: [number, number],
  fallbackDest: [number, number]
): RouteSubPath[] => {
  if (mode === 'transit') {
    const plan = result?.plans?.[0]
    const rawSubPaths: RouteSubPath[] = []

    for (const seg of plan?.segments || []) {
      const rawMode = String(seg?.transit_mode || '').toUpperCase()
      const isPublicTransit =
        rawMode === 'SUBWAY' || rawMode === 'BUS' || rawMode === 'RAILWAY'
      const isWalk = rawMode === 'WALK' || (!isPublicTransit && Boolean(seg?.walking || seg?.transit?.steps))

      if (isPublicTransit) {
        const kind: 'subway' | 'bus' = rawMode === 'BUS' ? 'bus' : 'subway'
        const line = seg?.transit?.lines?.[0]
        // 仅取单条主线路径，不再把 transit.path 和 lines[0].path 重复拼接
        let path = collectPathFromList(line?.path)
        if (path.length < 2) {
          path = collectPathFromList(seg?.transit?.path)
        }
        const onStation = extractStation(seg?.transit?.on_station, 'on', kind)
        const offStation = extractStation(seg?.transit?.off_station, 'off', kind)
        const stations: RouteStationPoint[] = []
        if (onStation) stations.push(onStation)
        if (offStation) stations.push(offStation)

        if (path.length < 2 && onStation && offStation) {
          path = [onStation.lnglat, offStation.lnglat]
        }
        if (path.length >= 2) {
          const cleanLabel =
            typeof line?.name === 'string' ? line.name.replace(/\(.*?\)/g, '').trim() : ''
          rawSubPaths.push({
            kind,
            path,
            label: cleanLabel || (kind === 'subway' ? '地铁' : '公交'),
            distance: Number(seg?.distance) || undefined,
            stations: stations.length > 0 ? stations : undefined,
          })
        }
      } else if (isWalk) {
        let path = collectPathFromSteps(seg?.transit?.steps || seg?.walking?.steps)
        if (path.length < 2) {
          path = collectPathFromList(seg?.transit?.path || seg?.walking?.path)
        }
        if (path.length < 2) {
          const wOrigin = normalizeLngLatPair(seg?.transit?.origin ?? seg?.walking?.origin)
          const wDest = normalizeLngLatPair(seg?.transit?.destination ?? seg?.walking?.destination)
          if (wOrigin && wDest && approxDistanceMeters(wOrigin, wDest) >= 5) {
            path = [wOrigin, wDest]
          }
        }
        if (path.length >= 2) {
          rawSubPaths.push({
            kind: 'walk',
            path,
            distance: Number(seg?.distance) || undefined,
          })
        }
      }
    }

    if (rawSubPaths.length === 0) {
      return [{ kind: 'fallback', path: [fallbackOrigin, fallbackDest] }]
    }

    // 衔接补齐：确保起点→上车站、换乘站间、下车站→终点均用步行虚线衔接，乘车实线严格止步于车站
    const stitched: RouteSubPath[] = []
    const first = rawSubPaths[0]
    const firstStart = first.path[0]
    if (first.kind !== 'walk' && approxDistanceMeters(fallbackOrigin, firstStart) > 35) {
      stitched.push({ kind: 'walk', path: [fallbackOrigin, firstStart] })
    }

    for (let i = 0; i < rawSubPaths.length; i++) {
      const curr = rawSubPaths[i]
      const prev = stitched[stitched.length - 1]
      if (prev && prev.kind !== 'walk' && curr.kind !== 'walk') {
        const prevEnd = prev.path[prev.path.length - 1]
        const currStart = curr.path[0]
        if (approxDistanceMeters(prevEnd, currStart) > 35) {
          stitched.push({ kind: 'walk', path: [prevEnd, currStart] })
        }
      }
      stitched.push(curr)
    }

    const last = stitched[stitched.length - 1]
    const lastEnd = last.path[last.path.length - 1]
    if (last.kind !== 'walk' && approxDistanceMeters(lastEnd, fallbackDest) > 35) {
      stitched.push({ kind: 'walk', path: [lastEnd, fallbackDest] })
    }

    return stitched
  }

  const route = result?.routes?.[0]
  const coords = collectPathFromSteps(route?.steps)
  if (coords.length >= 2) {
    return [{ kind: mode === 'walking' ? 'walk' : 'drive', path: coords }]
  }
  return [{ kind: 'fallback', path: [fallbackOrigin, fallbackDest] }]
}

/** 从高德 Transfer / Driving / Walking 回调结果提取真实道路折线坐标序列（扁平兼容版）。 */
export const extractPathFromAmapResult = (
  mode: 'transit' | 'driving' | 'walking',
  result: any,
  fallbackOrigin: [number, number],
  fallbackDest: [number, number]
): Array<[number, number]> => {
  const subPaths = extractSubPathsFromAmapResult(mode, result, fallbackOrigin, fallbackDest)
  const coords: Array<[number, number]> = []
  for (const sub of subPaths) {
    sub.path.forEach((pt) => appendDistinctPoint(coords, pt))
  }
  return coords.length >= 2 ? coords : [fallbackOrigin, fallbackDest]
}
