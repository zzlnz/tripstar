import { useCallback, useEffect, useRef, useState, type RefObject } from 'react'
import { ensureAmapLoaded } from '@/lib/amap'
import {
  approxDistanceMeters,
  buildDayMarkers,
  buildDayRouteStops,
  buildDrivingWithParkingSubPaths,
  extractSubPathsFromAmapResult,
  isPedestrianOrWaterTarget,
  routeSegmentCacheKey,
  type DayMapMarkerSpec,
  type ParkingSnapPoint,
  type RouteStationPoint,
  type RouteSubPath,
  type RouteSubPathKind,
} from '@/lib/dayRouteOrder'
import type { DayPlan, Location } from '@/types/trip'

export type MapRouteMode = 'transit' | 'driving' | 'walking'

export interface RouteSegment {
  from: string
  to: string
  fromCardId: string
  toCardId: string
  durationText: string
  stepsText: string
  cached?: boolean
  fallback?: boolean
}

/** 按当天交通方式推断默认路线模式。 */
export const inferRouteMode = (transportation?: string): MapRouteMode => {
  const text = transportation || ''
  if (text.includes('自驾') || text.includes('打车') || text.includes('网约车') || text.includes('包车')) {
    return 'driving'
  }
  if (text.includes('步行') && !text.includes('地铁') && !text.includes('公交')) return 'walking'
  return 'transit'
}

const escapeHtml = (value: string) =>
  value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')

interface CachedSegmentData {
  durationText: string
  stepsText: string
  subPaths: RouteSubPath[]
  fallback: boolean
}

const ROUTE_CACHE_LIMIT = 200
const routeSegmentCache = new Map<string, CachedSegmentData>()
const parkingCache = new Map<string, ParkingSnapPoint | null>()

const readRouteCache = (key: string): CachedSegmentData | undefined => {
  const hit = routeSegmentCache.get(key)
  if (!hit) return undefined
  // 简易 LRU 刷新
  routeSegmentCache.delete(key)
  routeSegmentCache.set(key, hit)
  return hit
}

const writeRouteCache = (key: string, value: CachedSegmentData) => {
  if (routeSegmentCache.has(key)) {
    routeSegmentCache.delete(key)
  } else if (routeSegmentCache.size >= ROUTE_CACHE_LIMIT) {
    const oldestKey = routeSegmentCache.keys().next().value
    if (oldestKey) routeSegmentCache.delete(oldestKey)
  }
  routeSegmentCache.set(key, value)
}

/** 仅用于测试重置模块级路线缓存。 */
export const clearAmapRouteCache = () => {
  routeSegmentCache.clear()
  parkingCache.clear()
}

const sleep = (ms: number) => new Promise<void>((resolve) => window.setTimeout(resolve, ms))

interface SubPolylineStyle {
  strokeColor: string
  strokeWeight: number
  strokeOpacity: number
  strokeStyle: 'solid' | 'dashed'
  strokeDasharray?: [number, number]
  showDir: boolean
  zIndex: number
}

const getSubPathStyle = (
  kind: RouteSubPathKind,
  routeMode: MapRouteMode,
  state: 'normal' | 'selected' | 'dimmed'
): SubPolylineStyle => {
  const isDashed = kind === 'walk' || kind === 'fallback'
  const dashArray: [number, number] | undefined =
    kind === 'walk' ? [6, 5] : kind === 'fallback' ? [4, 6] : undefined

  if (state === 'dimmed') {
    const dimColor =
      kind === 'subway'
        ? '#93c5fd'
        : kind === 'bus'
          ? '#5eead4'
          : kind === 'drive'
            ? '#93c5fd'
            : '#94a3b8'
    return {
      strokeColor: dimColor,
      strokeWeight: isDashed ? 2.5 : 3,
      strokeOpacity: 0.16,
      strokeStyle: isDashed ? 'dashed' : 'solid',
      strokeDasharray: dashArray,
      showDir: false,
      zIndex: 40,
    }
  }

  if (state === 'selected') {
    if (kind === 'walk') {
      return {
        strokeColor: routeMode === 'walking' ? '#15803d' : '#ea580c',
        strokeWeight: 4.5,
        strokeOpacity: 0.96,
        strokeStyle: 'dashed',
        strokeDasharray: [7, 5],
        showDir: false,
        zIndex: 145,
      }
    }
    if (kind === 'subway') {
      return {
        strokeColor: '#1d4ed8',
        strokeWeight: 6.5,
        strokeOpacity: 1,
        strokeStyle: 'solid',
        showDir: true,
        zIndex: 155,
      }
    }
    if (kind === 'bus') {
      return {
        strokeColor: '#0f766e',
        strokeWeight: 6.5,
        strokeOpacity: 1,
        strokeStyle: 'solid',
        showDir: true,
        zIndex: 155,
      }
    }
    if (kind === 'drive') {
      return {
        strokeColor: '#ea580c',
        strokeWeight: 6.5,
        strokeOpacity: 1,
        strokeStyle: 'solid',
        showDir: true,
        zIndex: 155,
      }
    }
    return {
      strokeColor: '#ea580c',
      strokeWeight: 4,
      strokeOpacity: 0.9,
      strokeStyle: 'dashed',
      strokeDasharray: [5, 5],
      showDir: false,
      zIndex: 140,
    }
  }

  // 全览态：清晰区分公交/地铁实线与步行虚线，关闭全屏密集白箭头彻底降噪
  if (kind === 'walk') {
    return {
      strokeColor: routeMode === 'walking' ? '#16a34a' : '#64748b',
      strokeWeight: routeMode === 'walking' ? 3.8 : 3,
      strokeOpacity: routeMode === 'walking' ? 0.86 : 0.72,
      strokeStyle: 'dashed',
      strokeDasharray: [6, 5],
      showDir: false,
      zIndex: 55,
    }
  }
  if (kind === 'subway') {
    return {
      strokeColor: '#2563eb',
      strokeWeight: 4.2,
      strokeOpacity: 0.76,
      strokeStyle: 'solid',
      showDir: false,
      zIndex: 66,
    }
  }
  if (kind === 'bus') {
    return {
      strokeColor: '#0d9488',
      strokeWeight: 4,
      strokeOpacity: 0.74,
      strokeStyle: 'solid',
      showDir: false,
      zIndex: 64,
    }
  }
  if (kind === 'drive') {
    return {
      strokeColor: '#2563eb',
      strokeWeight: 4.2,
      strokeOpacity: 0.8,
      strokeStyle: 'solid',
      showDir: false,
      zIndex: 64,
    }
  }
  return {
    strokeColor: '#94a3b8',
    strokeWeight: 3,
    strokeOpacity: 0.6,
    strokeStyle: 'dashed',
    strokeDasharray: [4, 6],
    showDir: false,
    zIndex: 50,
  }
}

const buildStationMarkerContent = (
  station: RouteStationPoint,
  state: 'normal' | 'selected' | 'dimmed'
): string => {
  if (station.kind === 'parking') {
    const accent = '#1d4ed8'
    if (state === 'selected') {
      const safeName = escapeHtml(station.name)
      return `
        <div style="display:inline-flex;align-items:center;gap:4px;background:#ffffff;color:#0f172a;padding:2px 8px 2px 3px;border-radius:999px;font-size:10px;font-weight:700;white-space:nowrap;border:1.5px solid ${accent};box-shadow:0 3px 10px rgba(29,78,216,0.24);transform:translate(-50%,-50%);pointer-events:none;">
          <span style="display:inline-flex;align-items:center;justify-content:center;width:16px;height:16px;border-radius:4px;background:${accent};color:#fff;font-size:10px;font-weight:900;">P</span>
          <span>${safeName}</span>
        </div>
      `
    }
    const opacity = state === 'dimmed' ? 0.22 : 0.94
    return `
      <div style="display:inline-flex;align-items:center;justify-content:center;width:18px;height:18px;border-radius:5px;background:${accent};color:#ffffff;font-size:10px;font-weight:900;border:1.5px solid #ffffff;box-shadow:0 2px 6px rgba(15,23,42,0.28);opacity:${opacity};transform:translate(-50%,-50%);pointer-events:none;">P</div>
    `
  }
  const accent = station.kind === 'subway' ? '#2563eb' : '#0f766e'
  if (state === 'selected') {
    const badge = station.role === 'on' ? '上' : '下'
    const safeName = escapeHtml(station.name)
    return `
      <div style="display:inline-flex;align-items:center;gap:4px;background:#ffffff;color:#0f172a;padding:2px 7px 2px 3px;border-radius:999px;font-size:10px;font-weight:700;white-space:nowrap;border:1.5px solid ${accent};box-shadow:0 3px 10px rgba(15,23,42,0.22);transform:translate(-50%,-50%);pointer-events:none;">
        <span style="display:inline-flex;align-items:center;justify-content:center;width:15px;height:15px;border-radius:999px;background:${accent};color:#fff;font-size:9px;font-weight:800;">${badge}</span>
        <span>${safeName}</span>
      </div>
    `
  }
  const opacity = state === 'dimmed' ? 0.14 : 0.82
  return `
    <div style="width:9px;height:9px;border-radius:999px;background:#ffffff;border:2.5px solid ${accent};box-shadow:0 1px 4px rgba(15,23,42,0.25);opacity:${opacity};transform:translate(-50%,-50%);pointer-events:none;"></div>
  `
}

const buildMarkerContent = (spec: DayMapMarkerSpec, active: boolean): string => {
  const safeBadge = escapeHtml(spec.badge)
  const safeName = escapeHtml(active ? spec.name : spec.shortName)
  const safeTime = escapeHtml(spec.timeHint)

  if (active) {
    const safeImg = spec.imageUrl ? escapeHtml(spec.imageUrl) : ''
    const thumb = safeImg
      ? `<img src="${safeImg}" style="width:24px;height:24px;border-radius:50%;object-fit:cover;border:1.5px solid rgba(255,255,255,0.9);flex-shrink:0;" onerror="this.style.display='none'" />`
      : ''
    return `
      <div style="position:relative;display:inline-flex;align-items:center;gap:6px;background:${spec.color};color:#fff;padding:4px 11px 4px ${safeImg ? '5px' : '7px'};border-radius:999px;font-size:12px;font-weight:700;white-space:nowrap;box-shadow:0 8px 22px rgba(15,23,42,0.34),0 0 0 3px rgba(255,255,255,0.95);transform:translate(-50%,-100%) scale(1.06);transform-origin:center bottom;cursor:pointer;transition:transform 140ms ease;">
        ${thumb}
        <span style="display:inline-flex;align-items:center;justify-content:center;min-width:18px;height:18px;padding:0 4px;border-radius:999px;background:rgba(255,255,255,0.22);font-size:11px;font-weight:800;">${safeBadge}</span>
        <span>${safeName}</span>
        <span style="font-size:10px;font-weight:600;opacity:0.88;padding-left:2px;">${safeTime}</span>
        <span style="position:absolute;left:50%;bottom:-5px;width:9px;height:9px;background:${spec.color};transform:translateX(-50%) rotate(45deg);border-right:2px solid #fff;border-bottom:2px solid #fff;"></span>
      </div>
    `
  }

  return `
    <div style="display:inline-flex;align-items:center;gap:4px;background:#ffffff;color:#0f172a;padding:2px 8px 2px 3px;border-radius:999px;font-size:11px;font-weight:700;white-space:nowrap;box-shadow:0 3px 10px rgba(15,23,42,0.18);border:1.5px solid ${spec.color};transform:translate(-50%,-100%);cursor:pointer;transition:transform 140ms ease;">
      <span style="display:inline-flex;align-items:center;justify-content:center;min-width:18px;height:18px;padding:0 4px;border-radius:999px;background:${spec.color};color:#fff;font-size:10px;font-weight:800;">${safeBadge}</span>
      <span>${safeName}</span>
    </div>
  `
}

interface MarkerEntry {
  marker: any
  spec: DayMapMarkerSpec
}

interface SegmentSubOverlay {
  kind: RouteSubPathKind
  polyline: any
}

interface SegmentStationOverlay {
  marker: any
  station: RouteStationPoint
}

interface SegmentLineEntry {
  subOverlays: SegmentSubOverlay[]
  stationOverlays: SegmentStationOverlay[]
  fallback: boolean
  fromCardId: string
  toCardId: string
}

interface UseAmapDayRouteOptions {
  containerRef: RefObject<HTMLDivElement | null>
  day: DayPlan | null
  city: string
  dayIndex: number
  onMarkerClick: (dayIndex: number, cardId: string) => void
  onMarkerHover?: (cardId: string | null) => void
}

/** 查询目标周边 900m 内最近的正规停车场（高德分类 150900），带内存缓存与 1.8s 超时降级。 */
const findNearestParking = (
  AMap: any,
  cityName: string,
  target: [number, number],
  radiusMeters = 900
): Promise<ParkingSnapPoint | null> => {
  const key = `${(cityName || '').trim()}|${target[0].toFixed(4)},${target[1].toFixed(4)}`
  if (parkingCache.has(key)) {
    return Promise.resolve(parkingCache.get(key) ?? null)
  }
  if (!AMap?.PlaceSearch) {
    return Promise.resolve(null)
  }
  return new Promise((resolve) => {
    let done = false
    const finish = (pt: ParkingSnapPoint | null) => {
      if (done) return
      done = true
      window.clearTimeout(timer)
      parkingCache.set(key, pt)
      resolve(pt)
    }
    const timer = window.setTimeout(() => finish(null), 1800)
    try {
      const placeSearch = new AMap.PlaceSearch({
        city: cityName,
        type: '150900',
        pageSize: 6,
        pageIndex: 1,
      })
      placeSearch.searchNearBy('停车场', target, radiusMeters, (status: string, result: any) => {
        if (status === 'complete' && result?.poiList?.pois?.length) {
          let best: ParkingSnapPoint | null = null
          let bestDist = Number.POSITIVE_INFINITY
          for (const poi of result.poiList.pois) {
            const loc = poi?.location
            const lng = typeof loc?.getLng === 'function' ? Number(loc.getLng()) : Number(loc?.lng)
            const lat = typeof loc?.getLat === 'function' ? Number(loc.getLat()) : Number(loc?.lat)
            if (!Number.isFinite(lng) || !Number.isFinite(lat)) continue
            const pt: [number, number] = [lng, lat]
            const d = approxDistanceMeters(pt, target)
            if (d < bestDist && d <= radiusMeters + 250) {
              bestDist = d
              best = {
                name: String(poi.name || '周边停车场').replace(/\(.*?\)/g, '').trim() || '周边停车场',
                lnglat: pt,
              }
            }
          }
          finish(best)
        } else {
          finish(null)
        }
      })
    } catch {
      finish(null)
    }
  })
}

/** 轻量查询停车场到景区入口的真实步行路线（防穿水/防跨建筑）。 */
const queryWalkLeg = (
  AMap: any,
  from: [number, number],
  to: [number, number],
  timeoutMs = 2500
): Promise<{ coords: Array<[number, number]>; minutes: number; distance: number } | null> =>
  new Promise((resolve) => {
    if (!AMap?.Walking) {
      resolve(null)
      return
    }
    let done = false
    const finish = (val: { coords: Array<[number, number]>; minutes: number; distance: number } | null) => {
      if (done) return
      done = true
      window.clearTimeout(timer)
      resolve(val)
    }
    const timer = window.setTimeout(() => finish(null), timeoutMs)
    try {
      const walking = new AMap.Walking({})
      walking.search(from, to, (status: string, result: any) => {
        if (status === 'complete' && result?.routes?.length) {
          const route = result.routes[0]
          const sub = extractSubPathsFromAmapResult('walking', result, from, to)
          const coords = sub[0]?.kind === 'walk' ? sub[0].path : []
          finish({
            coords,
            minutes: Math.max(1, Math.round((Number(route.time) || 0) / 60)),
            distance: Math.round(Number(route.distance) || approxDistanceMeters(from, to)),
          })
        } else {
          finish(null)
        }
      })
    } catch {
      finish(null)
    }
  })

const querySingleSegment = (
  AMap: any,
  mode: MapRouteMode,
  cityName: string,
  origin: [number, number],
  dest: [number, number],
  fromName = '',
  toName = '',
  toKind: 'attraction' | 'meal' | 'hotel' = 'attraction',
  timeoutMs = 6500
): Promise<CachedSegmentData> =>
  new Promise((resolve) => {
    let settled = false
    const finish = (data: CachedSegmentData) => {
      if (settled) return
      settled = true
      window.clearTimeout(timer)
      resolve(data)
    }

    const fallbackData: CachedSegmentData = {
      durationText: '建议高德导航',
      stepsText: '点击左侧卡片「导航」查看实时路线',
      subPaths: [{ kind: 'fallback', path: [origin, dest] }],
      fallback: true,
    }

    const timer = window.setTimeout(() => finish(fallbackData), timeoutMs)

    try {
      if (mode === 'transit') {
        const transfer = new AMap.Transfer({
          city: cityName,
          policy: AMap.TransferPolicy?.LEAST_TIME ?? 0,
        })
        transfer.search(origin, dest, (status: string, result: any) => {
          if (status === 'complete' && result?.plans?.length) {
            const plan = result.plans[0]
            const mins = Math.max(1, Math.round((Number(plan.time) || 0) / 60))
            const texts: string[] = []
            for (const s of plan.segments || []) {
              if (s.transit_mode === 'SUBWAY' || s.transit_mode === 'BUS' || s.transit_mode === 'RAILWAY') {
                const line = s.transit?.lines?.[0]?.name?.replace(/\(.*?\)/g, '') || '公交/地铁'
                const on = s.transit?.on_station?.name || ''
                const off = s.transit?.off_station?.name || ''
                const stops = s.transit?.via_num ? `(${s.transit.via_num + 1}站)` : ''
                texts.push(`${line}${on && off ? ` ${on}→${off}${stops}` : ''}`)
              } else if (s.transit_mode === 'WALK' && Number(s.distance) >= 60) {
                texts.push(`步行${Math.round(Number(s.distance))}m`)
              }
            }
            const subPaths = extractSubPathsFromAmapResult('transit', result, origin, dest)
            finish({
              durationText: `约 ${mins} 分钟`,
              stepsText: texts.length > 0 ? texts.join(' → ') : '公交/地铁直达，详见高德导航',
              subPaths,
              fallback: false,
            })
          } else {
            finish(fallbackData)
          }
        })
      } else if (mode === 'walking') {
        const walking = new AMap.Walking({})
        walking.search(origin, dest, (status: string, result: any) => {
          if (status === 'complete' && result?.routes?.length) {
            const route = result.routes[0]
            const mins = Math.max(1, Math.round((Number(route.time) || 0) / 60))
            const km = ((Number(route.distance) || 0) / 1000).toFixed(1)
            const subPaths = extractSubPathsFromAmapResult('walking', result, origin, dest)
            finish({
              durationText: `步行约 ${mins} 分钟（${km} km）`,
              stepsText: '按地图推荐步行路线前往',
              subPaths,
              fallback: false,
            })
          } else {
            finish(fallbackData)
          }
        })
      } else {
        // 需求 13：驾车模式优先将车停到景区/目标周边最近停车场，剩余路程用真实步行路线（虚线）接驳，杜绝路线画进水里或景区内部
        const runDrivingWithParking = async () => {
          const needDestParking = toKind !== 'hotel' || isPedestrianOrWaterTarget(toName)
          const needOriginParking = isPedestrianOrWaterTarget(fromName)
          const [originPark, destPark] = await Promise.all([
            needOriginParking ? findNearestParking(AMap, cityName, origin, 900) : Promise.resolve(null),
            needDestParking ? findNearestParking(AMap, cityName, dest, 900) : Promise.resolve(null),
          ])
          const driveOrigin = originPark?.lnglat ?? origin
          const driveDest = destPark?.lnglat ?? dest

          // 若起点与终点停车场距离过近（<120m），直接走步行路线更合理
          if (approxDistanceMeters(driveOrigin, driveDest) < 120) {
            const directWalk = await queryWalkLeg(AMap, origin, dest, 2800)
            if (directWalk && directWalk.coords.length >= 2) {
              finish({
                durationText: `距离较近，步行约 ${directWalk.minutes} 分钟`,
                stepsText: `两地相距约 ${directWalk.distance}m，建议直接步行前往`,
                subPaths: [{ kind: 'walk', path: directWalk.coords, distance: directWalk.distance }],
                fallback: false,
              })
              return
            }
          }

          const driving = new AMap.Driving({ showTraffic: false })
          driving.search(driveOrigin, driveDest, async (status: string, result: any) => {
            if (status === 'complete' && result?.routes?.length) {
              const route = result.routes[0]
              const driveMins = Math.max(1, Math.round((Number(route.time) || 0) / 60))
              const km = ((Number(route.distance) || 0) / 1000).toFixed(1)
              const rawDriveSub = extractSubPathsFromAmapResult('driving', result, driveOrigin, driveDest)
              const driveCoords = rawDriveSub[0]?.kind === 'drive' ? rawDriveSub[0].path : []
              const actualParkPt = driveCoords.length >= 2 ? driveCoords[driveCoords.length - 1] : driveDest

              let walkLeg: { coords: Array<[number, number]>; minutes: number; distance: number } | null = null
              const remainingMeters = approxDistanceMeters(actualParkPt, dest)
              if (remainingMeters > 45) {
                walkLeg = await queryWalkLeg(AMap, actualParkPt, dest, 2400)
              }

              const effectiveParking: ParkingSnapPoint | null = destPark
                ? { name: destPark.name, lnglat: actualParkPt }
                : remainingMeters > 45 || isPedestrianOrWaterTarget(toName)
                  ? { name: '近景区停车点', lnglat: actualParkPt }
                  : null

              const subPaths = buildDrivingWithParkingSubPaths({
                driveCoords,
                walkCoords: walkLeg?.coords,
                origin,
                dest,
                destName: toName,
                parking: effectiveParking,
                walkDistanceMeters: walkLeg?.distance,
              })

              const totalMins = driveMins + (walkLeg ? walkLeg.minutes : 0)
              const parkLabel = effectiveParking?.name || '周边停车场'
              const stepsText = walkLeg
                ? `驾车 ${km}km 停至「${parkLabel}」→ 步行约 ${walkLeg.minutes} 分钟（${walkLeg.distance}m）`
                : effectiveParking
                  ? `驾车 ${km}km 停至「${parkLabel}」后步行入园`
                  : `驾车 ${km}km 沿道路直达`

              finish({
                durationText: walkLeg
                  ? `驾车 ${driveMins} 分钟 + 步行 ${walkLeg.minutes} 分钟`
                  : `驾车约 ${totalMins} 分钟（${km} km）`,
                stepsText,
                subPaths,
                fallback: false,
              })
            } else {
              finish(fallbackData)
            }
          })
        }
        void runDrivingWithParking()
      }
    } catch {
      finish(fallbackData)
    }
  })

/**
 * 高德当日路线引擎：
 * 1. 站点连线顺序与 TripTimeline 100% 同步；
 * 2. 串行节流 + 模块级 LRU 路由缓存，消除高德前端并发 QPS 限流与 8s 卡死；
 * 3. Marker 紧凑降噪 + 双向联动高亮（命令式更新不重绘地图）+ 单段路线聚焦 + 一键全览。
 */
export const useAmapDayRoute = ({
  containerRef,
  day,
  city,
  dayIndex,
  onMarkerClick,
  onMarkerHover,
}: UseAmapDayRouteOptions) => {
  const [mode, setMode] = useState<MapRouteMode>('transit')
  const [segments, setSegments] = useState<RouteSegment[]>([])
  const [selectedSegmentIndex, setSelectedSegmentIndex] = useState<number | null>(null)
  const [error, setError] = useState('')

  const mapRef = useRef<any>(null)
  const overlaysRef = useRef<any[]>([])
  const markersByCardRef = useRef<Map<string, MarkerEntry>>(new Map())
  const segmentLinesRef = useRef<Array<SegmentLineEntry | null>>([])
  const activeMarkerCardIdRef = useRef<string | null>(null)
  const renderTokenRef = useRef(0)
  const modeRef = useRef<MapRouteMode>(mode)
  modeRef.current = mode

  const onMarkerClickRef = useRef(onMarkerClick)
  onMarkerClickRef.current = onMarkerClick
  const onMarkerHoverRef = useRef(onMarkerHover)
  onMarkerHoverRef.current = onMarkerHover

  const applyMarkerHighlight = useCallback((nextCardId: string | null) => {
    const prevId = activeMarkerCardIdRef.current
    if (prevId === nextCardId) return

    if (prevId) {
      const prevEntry = markersByCardRef.current.get(prevId)
      if (prevEntry) {
        prevEntry.marker.setContent?.(buildMarkerContent(prevEntry.spec, false))
        prevEntry.marker.setzIndex?.(100)
      }
    }
    if (nextCardId) {
      const nextEntry = markersByCardRef.current.get(nextCardId)
      if (nextEntry) {
        nextEntry.marker.setContent?.(buildMarkerContent(nextEntry.spec, true))
        nextEntry.marker.setzIndex?.(240)
      }
    }
    activeMarkerCardIdRef.current = nextCardId
  }, [])

  const applySegmentStyles = useCallback((selectedIdx: number | null) => {
    const routeMode = modeRef.current
    segmentLinesRef.current.forEach((entry, idx) => {
      if (!entry) return
      const state: 'normal' | 'selected' | 'dimmed' =
        selectedIdx === null ? 'normal' : selectedIdx === idx ? 'selected' : 'dimmed'
      entry.subOverlays.forEach(({ kind, polyline }) => {
        const style = getSubPathStyle(kind, routeMode, state)
        polyline.setOptions?.({
          strokeColor: style.strokeColor,
          strokeWeight: style.strokeWeight,
          strokeOpacity: style.strokeOpacity,
          strokeStyle: style.strokeStyle,
          strokeDasharray: style.strokeDasharray,
          showDir: style.showDir,
          zIndex: style.zIndex,
        })
      })
      entry.stationOverlays.forEach(({ marker, station }) => {
        marker.setContent?.(buildStationMarkerContent(station, state))
        marker.setzIndex?.(state === 'selected' ? 190 : state === 'dimmed' ? 35 : 82)
      })
    })
  }, [])

  const destroy = useCallback(() => {
    overlaysRef.current = []
    markersByCardRef.current.clear()
    segmentLinesRef.current = []
    activeMarkerCardIdRef.current = null
    try {
      mapRef.current?.destroy?.()
    } catch {
      // 忽略销毁异常。
    }
    mapRef.current = null
  }, [])

  useEffect(() => {
    const container = containerRef.current
    const currentDay = day
    if (!container || !currentDay) return
    const renderToken = ++renderTokenRef.current
    let cancelled = false
    setSelectedSegmentIndex(null)

    const draw = async () => {
      const { amap: AMap, error: loadError } = await ensureAmapLoaded()
      if (cancelled || renderToken !== renderTokenRef.current) return
      if (!AMap) {
        setError(loadError)
        return
      }
      setError('')

      const existingContainer = mapRef.current?.getContainer?.()
      if (!mapRef.current || (existingContainer && existingContainer !== container)) {
        try {
          mapRef.current?.destroy?.()
        } catch {
          // 忽略旧实例销毁异常
        }
        mapRef.current = new AMap.Map(container, {
          zoom: 12,
          mapStyle: 'amap://styles/normal',
        })
      } else {
        mapRef.current.clearMap()
      }
      const map = mapRef.current
      const overlays: any[] = []
      markersByCardRef.current.clear()
      segmentLinesRef.current = []
      activeMarkerCardIdRef.current = null

      const markerSpecs = buildDayMarkers(currentDay, dayIndex)
      markerSpecs.forEach((spec) => {
        const marker = new AMap.Marker({
          position: spec.lnglat,
          title: spec.name,
          zIndex: 100,
          content: buildMarkerContent(spec, false),
          offset: new AMap.Pixel(0, 0),
        })
        marker.on('click', () => {
          applyMarkerHighlight(spec.cardId)
          onMarkerClickRef.current(dayIndex, spec.cardId)
        })
        marker.on('mouseover', () => {
          applyMarkerHighlight(spec.cardId)
          onMarkerHoverRef.current?.(spec.cardId)
        })
        marker.on('mouseout', () => {
          applyMarkerHighlight(null)
          onMarkerHoverRef.current?.(null)
        })
        marker.setMap(map)
        overlays.push(marker)
        markersByCardRef.current.set(spec.cardId, { marker, spec })
      })

      const routeStops = buildDayRouteStops(currentDay, dayIndex)
      if (routeStops.length < 2) {
        overlaysRef.current = overlays
        if (!cancelled) setSegments([])
        if (overlays.length > 0) map.setFitView(overlays, false, [52, 52, 52, 52])
        return
      }

      const currentMode = mode
      const cityName = currentDay.city || city

      const buffer: RouteSegment[] = routeStops.slice(0, -1).map((stop, i) => ({
        from: stop.name,
        to: routeStops[i + 1].name,
        fromCardId: stop.cardId,
        toCardId: routeStops[i + 1].cardId,
        durationText: '规划中...',
        stepsText: '',
      }))
      segmentLinesRef.current = new Array(buffer.length).fill(null)
      if (!cancelled) setSegments([...buffer])

      // 优先适应所有标记点，确保首帧就视野清晰不跳动
      overlaysRef.current = overlays
      if (overlays.length > 0) map.setFitView(overlays, false, [52, 52, 52, 52])

      const drawSegmentLine = (segIdx: number, data: CachedSegmentData, fromCardId: string, toCardId: string) => {
        if (cancelled || renderToken !== renderTokenRef.current) return
        const subOverlays: SegmentSubOverlay[] = []
        const stationOverlays: SegmentStationOverlay[] = []
        const segmentPolylines: any[] = []

        const handleSegmentClick = () => {
          setSelectedSegmentIndex((prev) => {
            const next = prev === segIdx ? null : segIdx
            applySegmentStyles(next)
            if (next !== null && segmentPolylines.length > 0) {
              map.setFitView(segmentPolylines, false, [76, 76, 76, 76])
              applyMarkerHighlight(toCardId)
            } else {
              applyMarkerHighlight(null)
              if (overlaysRef.current.length > 0) {
                map.setFitView(overlaysRef.current, false, [52, 52, 52, 52])
              }
            }
            return next
          })
        }

        for (const sub of data.subPaths) {
          if (!sub.path || sub.path.length < 2) continue
          const style = getSubPathStyle(sub.kind, currentMode, 'normal')
          const polyline = new AMap.Polyline({
            path: sub.path,
            strokeColor: style.strokeColor,
            strokeWeight: style.strokeWeight,
            strokeOpacity: style.strokeOpacity,
            strokeStyle: style.strokeStyle,
            strokeDasharray: style.strokeDasharray,
            lineJoin: 'round',
            lineCap: 'round',
            showDir: style.showDir,
            zIndex: style.zIndex,
            cursor: 'pointer',
          })
          polyline.on('click', handleSegmentClick)
          polyline.setMap(map)
          overlays.push(polyline)
          segmentPolylines.push(polyline)
          subOverlays.push({ kind: sub.kind, polyline })

          if (sub.stations && sub.stations.length > 0) {
            for (const station of sub.stations) {
              const stationMarker = new AMap.Marker({
                position: station.lnglat,
                title:
                  station.role === 'park'
                    ? `停车场：${station.name}`
                    : `${station.role === 'on' ? '上车站' : '下车站'}：${station.name}`,
                zIndex: station.kind === 'parking' ? 90 : 82,
                content: buildStationMarkerContent(station, 'normal'),
                offset: new AMap.Pixel(0, 0),
                clickable: false,
              })
              stationMarker.setMap(map)
              overlays.push(stationMarker)
              stationOverlays.push({ marker: stationMarker, station })
            }
          }
        }

        segmentLinesRef.current[segIdx] = {
          subOverlays,
          stationOverlays,
          fallback: data.fallback,
          fromCardId,
          toCardId,
        }
      }

      // 串行节流队列：命中缓存直接 0ms 绘制，未命中则串行查询并节流 160ms 防高德 QPS 限流
      for (let i = 0; i < routeStops.length - 1; i++) {
        if (cancelled || renderToken !== renderTokenRef.current) return
        const origin = routeStops[i].lnglat
        const dest = routeStops[i + 1].lnglat
        const fromCardId = routeStops[i].cardId
        const toCardId = routeStops[i + 1].cardId
        const cacheKey = routeSegmentCacheKey(cityName, currentMode, origin, dest)
        const cached = readRouteCache(cacheKey)

        if (cached) {
          drawSegmentLine(i, cached, fromCardId, toCardId)
          buffer[i] = {
            ...buffer[i],
            durationText: cached.durationText,
            stepsText: cached.stepsText,
            cached: true,
            fallback: cached.fallback,
          }
          if (!cancelled) setSegments([...buffer])
          continue
        }

        const result = await querySingleSegment(
          AMap,
          currentMode,
          cityName,
          origin,
          dest,
          routeStops[i].name,
          routeStops[i + 1].name,
          routeStops[i + 1].kind
        )
        if (cancelled || renderToken !== renderTokenRef.current) return

        // 真实成功路线才写入缓存；偶发降级不长期污染缓存
        if (!result.fallback) {
          writeRouteCache(cacheKey, result)
        }
        drawSegmentLine(i, result, fromCardId, toCardId)
        buffer[i] = {
          ...buffer[i],
          durationText: result.durationText,
          stepsText: result.stepsText,
          cached: false,
          fallback: result.fallback,
        }
        if (!cancelled) setSegments([...buffer])

        if (i < routeStops.length - 2) {
          await sleep(160)
        }
      }

      overlaysRef.current = overlays
    }

    void draw()
    return () => {
      cancelled = true
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [day, city, dayIndex, mode, containerRef])

  useEffect(() => destroy, [destroy])

  const resize = useCallback(() => {
    mapRef.current?.resize?.()
  }, [])

  const fitAll = useCallback(() => {
    setSelectedSegmentIndex(null)
    applySegmentStyles(null)
    applyMarkerHighlight(null)
    if (overlaysRef.current.length > 0) {
      mapRef.current?.setFitView?.(overlaysRef.current, false, [52, 52, 52, 52])
    }
  }, [applyMarkerHighlight, applySegmentStyles])

  const focus = useCallback(
    (location: Location, cardId?: string) => {
      const map = mapRef.current
      if (!map) return
      const currentZoom = Number(map.getZoom?.() ?? 12)
      const targetZoom = Math.max(currentZoom, 15)
      map.setZoomAndCenter?.(targetZoom, [location.longitude, location.latitude], false, 320)
      if (cardId) {
        applyMarkerHighlight(cardId)
      }
    },
    [applyMarkerHighlight]
  )

  const selectSegment = useCallback(
    (index: number | null) => {
      setSelectedSegmentIndex((prev) => {
        const next = index !== null && prev === index ? null : index
        applySegmentStyles(next)
        if (next === null) {
          applyMarkerHighlight(null)
          if (overlaysRef.current.length > 0) {
            mapRef.current?.setFitView?.(overlaysRef.current, false, [52, 52, 52, 52])
          }
          return null
        }
        const entry = segmentLinesRef.current[next]
        const targetPolylines = entry?.subOverlays.map((o) => o.polyline) ?? []
        if (targetPolylines.length > 0) {
          mapRef.current?.setFitView?.(targetPolylines, false, [76, 76, 76, 76])
          applyMarkerHighlight(entry!.toCardId)
        }
        return next
      })
    },
    [applyMarkerHighlight, applySegmentStyles]
  )

  return {
    mode,
    setMode,
    segments,
    selectedSegmentIndex,
    selectSegment,
    error,
    resize,
    focus,
    fitAll,
    highlightMarker: applyMarkerHighlight,
    destroy,
  }
}
