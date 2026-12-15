import { apiClient, apiErrorMessage } from './http'
import type {
  AmapSyncResult,
  ApiResult,
  AuthResponse,
  BookingCreatePayload,
  BookingOrder,
  BookingPreview,
  CityStat,
  GuideImportResponse,
  ManualTripCreatePayload,
  PageResult,
  PoiDetail,
  PoiSavePayload,
  PoiSku,
  PoiSkuSavePayload,
  PoiSummary,
  ReactAdjustResponse,
  SavedTripDetail,
  SavedTripSummary,
  UserProfile,
} from '@/types/ssm'
import type { QualityReview } from '@/types/planning'
import type { TripPlan } from '@/types/trip'

const unwrap = <T>(res: ApiResult<T>, fallback: string): T => {
  if (res && res.code === 0) return res.data
  throw new Error(res?.message || fallback)
}

// ============ Auth ============

export const loginApi = async (username: string, password: string): Promise<AuthResponse> => {
  try {
    const res = await apiClient.post<ApiResult<AuthResponse>>('/api/auth/login', { username, password })
    return unwrap(res.data, '登录失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '登录失败，请检查账号密码'))
  }
}

export const registerApi = async (payload: {
  username: string
  password: string
  nickname?: string
  phone?: string
}): Promise<AuthResponse> => {
  try {
    const res = await apiClient.post<ApiResult<AuthResponse>>('/api/auth/register', payload)
    return unwrap(res.data, '注册失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '注册失败，请检查表单内容'))
  }
}

export const logoutApi = async (): Promise<void> => {
  await apiClient.post('/api/auth/logout')
}

export const fetchCurrentUser = async (): Promise<UserProfile | null> => {
  const res = await apiClient.get<ApiResult<UserProfile | null>>('/api/auth/me')
  return unwrap(res.data, '获取登录态失败')
}

// ============ POI & SKU ============

export const fetchPoiPage = async (params: {
  city?: string
  category?: string
  keyword?: string
  indoorOnly?: boolean
  maxPrice?: number
  includeDisabled?: boolean
  pageNum?: number
  pageSize?: number
}): Promise<PageResult<PoiSummary>> => {
  try {
    const res = await apiClient.get<ApiResult<PageResult<PoiSummary>>>('/api/pois', { params })
    return unwrap(res.data, '加载 POI 列表失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '加载 POI 列表失败'))
  }
}

export const fetchPoiCities = async (): Promise<CityStat[]> => {
  const res = await apiClient.get<ApiResult<CityStat[]>>('/api/pois/cities')
  return unwrap(res.data, '加载城市统计失败')
}

export const fetchPoiDetail = async (id: number | string): Promise<PoiDetail> => {
  const res = await apiClient.get<ApiResult<PoiDetail>>(`/api/pois/${id}`)
  return unwrap(res.data, '加载 POI 详情失败')
}

export const createPoiApi = async (payload: PoiSavePayload): Promise<PoiDetail> => {
  try {
    const res = await apiClient.post<ApiResult<PoiDetail>>('/api/admin/pois', payload)
    return unwrap(res.data, '新增 POI 失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '新增 POI 失败'))
  }
}

export const updatePoiApi = async (id: number | string, payload: PoiSavePayload): Promise<PoiDetail> => {
  try {
    const res = await apiClient.put<ApiResult<PoiDetail>>(`/api/admin/pois/${id}`, payload)
    return unwrap(res.data, '修改 POI 失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '修改 POI 失败'))
  }
}

export const deletePoiApi = async (id: number | string): Promise<void> => {
  try {
    const res = await apiClient.delete<ApiResult<void>>(`/api/admin/pois/${id}`)
    unwrap(res.data, '删除 POI 失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '删除 POI 失败'))
  }
}

export const createPoiSkuApi = async (poiId: number | string, payload: PoiSkuSavePayload): Promise<PoiSku> => {
  try {
    const res = await apiClient.post<ApiResult<PoiSku>>(`/api/admin/pois/${poiId}/skus`, payload)
    return unwrap(res.data, '新增票种/房型失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '新增票种/房型失败'))
  }
}

export const updatePoiSkuApi = async (skuId: number | string, payload: PoiSkuSavePayload): Promise<PoiSku> => {
  try {
    const res = await apiClient.put<ApiResult<PoiSku>>(`/api/admin/pois/skus/${skuId}`, payload)
    return unwrap(res.data, '更新票种/房型失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '更新票种/房型失败'))
  }
}

export const deletePoiSkuApi = async (skuId: number | string): Promise<void> => {
  try {
    const res = await apiClient.delete<ApiResult<void>>(`/api/admin/pois/skus/${skuId}`)
    unwrap(res.data, '删除票种/房型失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '删除票种/房型失败'))
  }
}

export const syncAmapPoisApi = async (city: string, limitPerCategory = 8): Promise<AmapSyncResult> => {
  try {
    const res = await apiClient.post<ApiResult<AmapSyncResult>>('/api/admin/pois/sync/amap', {
      city,
      limitPerCategory,
    })
    return unwrap(res.data, '高德同步失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '高德同步失败'))
  }
}

// ============ Persisted Trips ============

export const fetchMyTrips = async (pageNum = 1, pageSize = 10): Promise<PageResult<SavedTripSummary>> => {
  try {
    const res = await apiClient.get<ApiResult<PageResult<SavedTripSummary>>>('/api/trips', {
      params: { pageNum, pageSize },
    })
    return unwrap(res.data, '加载行程列表失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '加载行程列表失败'))
  }
}

export const fetchSavedTripDetail = async (idOrUid: number | string): Promise<SavedTripDetail> => {
  try {
    const res = await apiClient.get<ApiResult<SavedTripDetail>>(`/api/trips/${encodeURIComponent(String(idOrUid))}`)
    return unwrap(res.data, '加载行程详情失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '加载行程详情失败'))
  }
}

export const createManualTripApi = async (payload: ManualTripCreatePayload): Promise<SavedTripDetail> => {
  try {
    const res = await apiClient.post<ApiResult<SavedTripDetail>>('/api/trips/manual', payload)
    return unwrap(res.data, '创建手动行程失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '创建手动行程失败'))
  }
}

export const saveTripPlanApi = async (payload: {
  planUid?: string
  title?: string
  targetBudget?: number | null
  sourceMode?: string
  strategyUsed?: string
  plan: TripPlan
  review?: QualityReview | null
}): Promise<SavedTripDetail> => {
  try {
    const res = await apiClient.post<ApiResult<SavedTripDetail>>('/api/trips/save', payload)
    return unwrap(res.data, '保存行程到数据库失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '保存行程到数据库失败'))
  }
}

export const deleteSavedTripApi = async (id: number | string): Promise<void> => {
  try {
    const res = await apiClient.delete<ApiResult<void>>(`/api/trips/${id}`)
    unwrap(res.data, '删除行程失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '删除行程失败'))
  }
}

// ============ Orders ============

export const previewBookingFromPlanApi = async (payload: {
  tripPlanId?: number | string | null
  plan?: TripPlan | null
  targetBudget?: number | null
}): Promise<BookingPreview> => {
  try {
    const res = await apiClient.post<ApiResult<BookingPreview>>('/api/orders/preview', payload)
    return unwrap(res.data, '生成预订清单失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '生成预订清单失败'))
  }
}

export const createBookingOrderApi = async (payload: BookingCreatePayload): Promise<BookingOrder> => {
  try {
    const res = await apiClient.post<ApiResult<BookingOrder>>('/api/orders', payload)
    return unwrap(res.data, '提交预订订单失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '提交预订订单失败'))
  }
}

export const fetchMyOrders = async (params?: {
  status?: string
  pageNum?: number
  pageSize?: number
}): Promise<PageResult<BookingOrder>> => {
  try {
    const res = await apiClient.get<ApiResult<PageResult<BookingOrder>>>('/api/orders', { params })
    return unwrap(res.data, '加载订单列表失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '加载订单列表失败'))
  }
}

export const payOrderApi = async (orderId: number | string): Promise<BookingOrder> => {
  try {
    const res = await apiClient.post<ApiResult<BookingOrder>>(`/api/orders/${orderId}/pay`)
    return unwrap(res.data, '支付失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '支付失败'))
  }
}

export const cancelOrderApi = async (orderId: number | string, reason?: string): Promise<BookingOrder> => {
  try {
    const res = await apiClient.post<ApiResult<BookingOrder>>(`/api/orders/${orderId}/cancel`, { reason })
    return unwrap(res.data, '取消/退款失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '取消/退款失败'))
  }
}

// ============ ReAct Dynamic Replanning ============

export const runReactAdjustApi = async (
  payload: {
    planId?: string
    instruction: string
    targetBudget?: number | null
    plan: TripPlan
  },
  options?: { signal?: AbortSignal }
): Promise<ReactAdjustResponse> => {
  try {
    const res = await apiClient.post<ApiResult<ReactAdjustResponse>>('/api/ai/react-adjust', payload, {
      signal: options?.signal,
    })
    return unwrap(res.data, 'ReAct 动态规划失败')
  } catch (err: any) {
    if (err?.name === 'CanceledError' || err?.code === 'ERR_CANCELED') {
      throw new Error('已取消本次 ReAct 动态规划')
    }
    throw new Error(apiErrorMessage(err, 'ReAct 动态规划失败'))
  }
}

// ============ Text Guide Importer ============

export const importTextGuideApi = async (payload: {
  cityHint?: string
  rawText: string
}): Promise<GuideImportResponse> => {
  try {
    const res = await apiClient.post<ApiResult<GuideImportResponse>>('/api/guide/import-text', payload)
    return unwrap(res.data, '攻略文本提取失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '攻略文本提取失败'))
  }
}

// ============ Trip 5D Quality Evaluator ============

export const evaluateTripPlanApi = async (payload: {
  plan: TripPlan
  targetBudget?: number | null
  accommodation?: string
}): Promise<QualityReview> => {
  try {
    const res = await apiClient.post<ApiResult<QualityReview>>('/api/trip/evaluate', payload)
    return unwrap(res.data, '五维行程评估失败')
  } catch (err: any) {
    throw new Error(apiErrorMessage(err, '五维行程评估失败'))
  }
}
