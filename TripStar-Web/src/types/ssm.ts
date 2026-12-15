import type { QualityReview } from './planning'
import type { AiAdjustOp, TripPlan } from './trip'

export interface ApiResult<T> {
  code: number
  message: string
  data: T
  traceId?: string
  timestamp?: number
}

export interface PageResult<T> {
  records: T[]
  total: number
  pageNum: number
  pageSize: number
}

// ============ Auth ============

export interface UserProfile {
  userId: number | string
  username: string
  nickname: string
  role: 'USER' | 'ADMIN' | string
  phone?: string | null
  roles: string[]
}

export interface AuthResponse {
  tokenName: string
  tokenValue: string
  user: UserProfile
}

// ============ POI & SKU ============

export type PoiCategory = 'ATTRACTION' | 'HOTEL' | 'RESTAURANT'
export type SkuType = 'TICKET' | 'ROOM'

export interface PoiSku {
  id: number | string
  poiId: number | string
  skuName: string
  skuType: SkuType
  price: number
  totalStock: number
  availableStock: number
  version: number
  status: number
}

export interface PoiSummary {
  id: number | string
  amapPoiId?: string
  city: string
  name: string
  category: PoiCategory
  address?: string
  longitude?: number | null
  latitude?: number | null
  rating?: number | null
  openTime?: string
  isIndoor?: number
  suggestedDuration?: number
  refPrice?: number | null
  tags?: string
  imageUrl?: string
  description?: string
  status: number
  minPrice?: number | null
  totalAvailableStock?: number
  skuCount?: number
  updateTime?: string
}

export interface PoiDetail {
  id: number | string
  amapPoiId?: string
  city: string
  name: string
  category: PoiCategory
  address?: string
  longitude?: number | null
  latitude?: number | null
  rating?: number | null
  openTime?: string
  isIndoor?: number
  suggestedDuration?: number
  refPrice?: number | null
  tags?: string
  imageUrl?: string
  description?: string
  status: number
  skus: PoiSku[]
}

export interface PoiSavePayload {
  city: string
  name: string
  category: PoiCategory
  address?: string
  longitude?: number | null
  latitude?: number | null
  rating?: number | null
  openTime?: string
  isIndoor?: number
  suggestedDuration?: number
  refPrice?: number
  tags?: string
  imageUrl?: string
  description?: string
  status?: number
  defaultSkuName?: string
  defaultSkuPrice?: number
  defaultSkuStock?: number
}

export interface PoiSkuSavePayload {
  skuName: string
  skuType: SkuType
  price: number
  totalStock: number
  availableStock?: number
  status?: number
}

export interface CityStat {
  city: string
  poiCount: number
  attractionCount: number
  hotelCount: number
  restaurantCount: number
}

export interface AmapSyncResult {
  city: string
  fetchedCount: number
  insertedCount: number
  skippedCount: number
  createdSkuCount: number
}

// ============ Persisted Trip ============

export interface SavedTripSummary {
  id: number | string
  planUid: string
  title: string
  city: string
  startDate: string
  endDate: string
  totalDays: number
  targetBudget?: number | null
  estimatedCost: number
  sourceMode: 'MANUAL' | 'AI_FREE' | 'RULE_FALLBACK' | string
  strategyUsed?: string
  reviewScore?: number | null
  createTime?: string
  updateTime?: string
}

export interface SavedTripDetail extends SavedTripSummary {
  plan: TripPlan
  review?: QualityReview | null
}

export interface ManualTripDayInput {
  city: string
  attractionIds: Array<number | string>
  hotelId?: number | string | null
  restaurantIds?: Array<number | string>
}

export interface ManualTripCreatePayload {
  title?: string
  city: string
  startDate: string
  targetBudget?: number | null
  transportation?: string
  accommodation?: string
  days: ManualTripDayInput[]
}

// ============ Booking Order ============

export interface BookingPreviewItem {
  dayIndex: number
  useDate: string
  poiId: number | string
  poiName: string
  skuId: number | string
  skuName: string
  skuType: SkuType
  unitPrice: number
  availableStock: number
  suggestedQuantity: number
  selected: boolean
}

export interface BookingPreview {
  tripPlanId: number | string | null
  tripTitle: string
  totalAmount: number
  targetBudget?: number | null
  items: BookingPreviewItem[]
  unmatchedItems: string[]
}

export interface BookingCreateItemInput {
  skuId: number | string
  useDate: string
  quantity: number
}

export interface BookingCreatePayload {
  tripPlanId?: number | string | null
  tripTitle?: string
  idempotencyKey: string
  contactName: string
  contactPhone: string
  items: BookingCreateItemInput[]
}

export interface BookingOrderItem {
  id: number | string
  orderId: number | string
  poiId: number | string
  skuId: number | string
  poiNameSnapshot: string
  skuNameSnapshot: string
  skuType: SkuType
  useDate: string
  unitPrice: number
  quantity: number
  subtotalAmount: number
}

export type OrderStatus = 'PENDING_PAY' | 'PAID' | 'CANCELLED' | 'REFUNDED' | 'CLOSED'

export interface BookingOrder {
  id: number | string
  orderNo: string
  userId: number | string
  tripPlanId?: number | string | null
  tripTitleSnapshot?: string
  contactName: string
  contactPhone: string
  totalAmount: number
  status: OrderStatus
  expireTime: string
  payTime?: string | null
  payTradeNo?: string | null
  cancelReason?: string | null
  createTime: string
  items: BookingOrderItem[]
}

// ============ ReAct Dynamic Replanning ============

export interface ReactToolStep {
  step: number
  toolName: string
  toolLabel: string
  inputSummary: string
  outputSummary: string
  elapsedMs: number
  success: boolean
}

export interface ReactAdjustResponse {
  usedReact: boolean
  summary: string
  reasoning: string
  steps: ReactToolStep[]
  ops: AiAdjustOp[]
  estimatedBudgetBefore: number
  estimatedBudgetAfter: number
  elapsedMs: number
  beforeReview?: QualityReview | null
  afterReview?: QualityReview | null
  scoreDelta?: number
}

// ============ Text Guide Importer ============

export interface ExtractedPlace {
  city: string
  rawName: string
  name: string
  category: PoiCategory | string
  address: string
  longitude: number | null
  latitude: number | null
  rating: number
  refPrice: number | null
  openTime: string
  imageUrl: string
  localPoiId: number | string | null
  amapId: string
  tags: string
  verified: boolean
  priceType?: string
  priceNote?: string
  officialChannel?: string
  verifiedAt?: string
}

export interface GuideImportResponse {
  detectedCity: string
  suggestedDays: number
  summary: string
  verifiedCount: number
  persistedCount: number
  places: ExtractedPlace[]
  review?: QualityReview | null
}
