// 行程与旧接口类型：字段与后端 TripPlan 契约保持一致。

import type { QualityReview } from './planning'

export interface CityStay {
  city: string
  days: number
}

export interface Location {
  longitude: number
  latitude: number
}

export interface TransitLegInfo {
  from_name: string
  mode: 'walking' | 'transit' | 'drive' | string
  duration_minutes: number
  distance_meters: number
  cost_yuan: number
  summary: string
  source: 'amap' | 'estimate' | string
}

export interface Attraction {
  name: string
  address: string
  location: Location
  visit_duration: number
  description: string
  category?: string
  rating?: number
  image_url?: string
  ticket_price?: number | null
  /** 每站起止时间（HH:mm），旧行程可能没有。 */
  start_time?: string
  end_time?: string
  /** 上一站到本站的真实高德交通衔接段。 */
  transit_from_prev?: TransitLegInfo | null
  open_time?: string
  tips?: string
  price_source?: 'web_live' | 'free_rule' | 'unknown' | string
  reservation_required?: boolean | null
  reservation_tip?: string
  closed_days?: string
  price_type?: 'free' | 'free_reservation' | 'fixed' | 'seasonal' | 'partial_free' | 'unknown' | string
  price_note?: string
  official_channel?: string
  verified_at?: string
  /** 活动业态分类：sightseeing | nightlife | cafe | experience | food_special | shopping */
  activity_kind?: string
  /** 面向展示的业态时段徽章，如「晚间微醺」「午后茶歇」「特色体验」 */
  slot_label?: string
}

export interface Meal {
  type: 'breakfast' | 'lunch' | 'dinner' | 'snack'
  name: string
  address?: string
  location?: Location
  description?: string
  estimated_cost?: number | null
  image_url?: string
  /** 用户可自由调整的用餐时间（HH:mm）；为空时按餐别回退默认时间。 */
  start_time?: string
}

export interface Hotel {
  name: string
  address: string
  location?: Location
  price_range: string
  rating: string
  distance: string
  type: string
  estimated_cost?: number
  image_url?: string
  chain_brand?: string
  hotel_tier?: string
}

export interface Budget {
  total_attractions: number
  total_hotels: number
  total_meals: number
  total_transportation: number
  total_inter_city_transport?: number
  total: number
  unverified_ticket_count?: number
}

export interface DayPlan {
  date: string
  day_index: number
  city?: string
  is_transfer_day?: boolean
  transfer_info?: string
  description: string
  transportation: string
  accommodation: string
  hotel?: Hotel
  attractions: Attraction[]
  meals: Meal[]
  /** 程序生成的备选点：不占配额外，供行中替换。 */
  alternatives?: Attraction[]
  /** 星期与法定节假日/客流提示。 */
  holiday_info?: string
  /** 当天预计回到酒店的时间（HH:mm），由后端结合末站与用户作息动态算出。 */
  hotel_return_time?: string
}

export interface WeatherInfo {
  date: string
  city?: string
  day_weather: string
  night_weather: string
  day_temp: number | null
  night_temp: number | null
  wind_direction: string
  wind_power: string
  source?: 'amap' | 'qweather' | 'open-meteo' | 'historical' | 'uncovered' | string
  precip_prob?: number | null
  advisory?: string
}

export interface IntercityTransport {
  from_city: string
  to_city: string
  mode: string
  duration_minutes: number
  estimated_cost: number
  summary: string
  source?: 'web_live' | 'estimated' | string
  train_tip?: string
  flight_tip?: string
}

export interface TripPlanSource {
  type: string
  label: string
  detail: string
}

export interface RequirementHighlight {
  text: string
  matched: boolean
  day_index?: number | null
  target_type?: string
  target_name?: string
  card_id?: string
}

export interface DirectionOption {
  key: string
  label: string
  description: string
}

export interface AlternativeOption {
  name: string
  address: string
  location?: Location | null
  category: string
  rating: string
  estimated_price?: number | null
  price_delta?: number | null
  distance_km?: number | null
  distance_text: string
  reason: string
  image_url?: string
  open_time?: string
  chain_brand?: string
  hotel_tier?: string
  raw_poi: AmapPoiItem
}

export interface AlternativeResponse {
  target_type: 'attraction' | 'meal' | 'hotel' | string
  direction: string
  current_name: string
  directions: DirectionOption[]
  options: AlternativeOption[]
}

export interface AlternativeRequest {
  plan: TripPlan
  day_index: number
  target_type: 'attraction' | 'meal' | 'hotel'
  item_index?: number
  meal_type?: string
  direction?: string
  exclude_names?: string[]
}

export interface TripPlan {
  city: string
  cities?: string[]
  start_date: string
  end_date: string
  days: DayPlan[]
  weather_info: WeatherInfo[]
  overall_suggestions: string
  budget?: Budget
  transport_mode?: 'drive' | 'transit' | string
  /** AI 命名的行程标题；旧行程为空。 */
  title?: string
  /** 参考来源，结果页折叠展示。 */
  sources?: TripPlanSource[]
  /** 跨城大交通（高铁/航班）参考列表。 */
  intercity_transports?: IntercityTransport[]
  /** 规划前用户的原始补充要求。 */
  user_notes?: string
  /** 补充要求命中状态与锚点列表。 */
  requirement_highlights?: RequirementHighlight[]
}

export interface TripTimelineWarning {
  code: string
  day_index: number
  message: string
}

export interface TripPlanResponse {
  success: boolean
  message: string
  plan_id?: string
  data?: TripPlan
  /** 手动调整后确定性时间轴重排的提示，不阻塞修改。 */
  timeline_warnings?: TripTimelineWarning[]
  /** 调整或评估后的最新五维质量报告。 */
  review?: QualityReview | null
}

/** AI 调整行程的最小操作单元，由后端白名单执行。 */
export interface AiAdjustOp {
  type: string
  day_index?: number
  item_index?: number
  target_day_index?: number
  keyword?: string
}

export interface TripPlanAdjustRequest {
  plan: TripPlan
  action:
    | 'remove_attraction'
    | 'move_attraction'
    | 'swap_days'
    | 'add_attraction'
    | 'add_poi'
    | 'replace_hotel'
    | 'replace_city_hotel'
    | 'replace_attraction_poi'
    | 'replace_meal_poi'
    | 'replace_hotel_poi'
    | 'optimize_day_route'
    | 'reorder_day_attractions'
    | 'swap_similar_poi'
    | 'update_plan'
    | 'recalculate'
    | 'apply_ops'
  day_index?: number
  item_index?: number
  target_day_index?: number
  keyword?: string
  budget?: number
  poi?: AmapPoiItem
  ops?: AiAdjustOp[]
  order_indices?: number[]
}

export interface AmapPoiItem {
  name: string
  address: string
  location?: Location
  type?: string
  rating?: string
  distance?: string
  photoUrl?: string
  openTimeToday?: string
  openTimeWeek?: string
  openTimeAvailable?: boolean
  amapId?: string
  cost?: number | null
  tel?: string
  tag?: string
}

export interface BackendRuntimeSettings {
  vite_amap_web_key: string
  vite_amap_web_js_key: string
  vite_amap_security_js_code: string
  google_maps_api_key: string
  google_maps_proxy: string
  openai_api_key: string
  openai_base_url: string
  openai_model: string
  qweather_api_key?: string
  qweather_api_host?: string
  live_web_enrich_enabled?: string
}

export interface DataSourceStatus {
  id: string
  name: string
  active: boolean
  mode: string
}

export interface RuntimeSettings extends BackendRuntimeSettings {
  api_base_url: string
}

export const TRIP_PLANNING_MODES = {
  AUTONOMOUS: 'autonomous',
  XHS_NOTE: 'xhs_note',
} as const

export type TripPlanningMode = (typeof TRIP_PLANNING_MODES)[keyof typeof TRIP_PLANNING_MODES]

export const TRIP_PLANNING_MODE_STORAGE_KEY = 'tripPlanningMode'
