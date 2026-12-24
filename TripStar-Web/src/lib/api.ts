import {
  apiClient,
  apiErrorMessage,
  getRuntimeApiBaseUrl,
  normalizeText,
} from './http'
import type {
  AiAdjustOp,
  AmapPoiItem,
  AlternativeRequest,
  AlternativeResponse,
  BackendRuntimeSettings,
  DataSourceStatus,
  RuntimeSettings,
  TripPlan,
  TripPlanAdjustRequest,
  TripPlanResponse,
} from '@/types/trip'
import type { JobSnapshot, TripForm } from '@/types/planning'

// ============ 运行时设置 ============

interface RuntimeSettingsApiResponse {
  success: boolean
  message?: string
  data?: Partial<BackendRuntimeSettings>
  data_sources?: DataSourceStatus[]
}

export const getBackendRuntimeSettings = async (): Promise<BackendRuntimeSettings> => {
  const response = await apiClient.get<RuntimeSettingsApiResponse>('/api/settings')
  return response.data?.data as BackendRuntimeSettings
}

export const getBackendRuntimeSettingsWithSources = async (): Promise<{
  settings: BackendRuntimeSettings
  dataSources: DataSourceStatus[]
}> => {
  const response = await apiClient.get<RuntimeSettingsApiResponse>('/api/settings')
  return {
    settings: (response.data?.data ?? {}) as BackendRuntimeSettings,
    dataSources: response.data?.data_sources ?? [],
  }
}

export const updateBackendRuntimeSettings = async (
  updates: Partial<BackendRuntimeSettings>
): Promise<BackendRuntimeSettings> => {
  const response = await apiClient.put<RuntimeSettingsApiResponse>('/api/settings', updates)
  return response.data?.data as BackendRuntimeSettings
}

export const saveRuntimeSettings = async (settings: RuntimeSettings): Promise<void> => {
  window.localStorage.setItem('tripstar.runtime.api_base_url', normalizeText(settings.api_base_url))
  window.localStorage.setItem(
    'tripstar.runtime.amap_web_js_key',
    normalizeText(settings.vite_amap_web_js_key)
  )
  window.localStorage.setItem(
    'tripstar.runtime.amap_security_js_code',
    normalizeText(settings.vite_amap_security_js_code)
  )
  await updateBackendRuntimeSettings({
    vite_amap_web_key: settings.vite_amap_web_key,
    vite_amap_web_js_key: settings.vite_amap_web_js_key,
    vite_amap_security_js_code: settings.vite_amap_security_js_code,
    google_maps_api_key: settings.google_maps_api_key,
    google_maps_proxy: settings.google_maps_proxy,
    openai_api_key: settings.openai_api_key,
    openai_base_url: settings.openai_base_url,
    openai_model: settings.openai_model,
    qweather_api_key: settings.qweather_api_key ?? '',
    qweather_api_host: settings.qweather_api_host ?? '',
    live_web_enrich_enabled: settings.live_web_enrich_enabled ?? 'true',
  })
  window.dispatchEvent(new CustomEvent('tripstar:runtime-settings-updated'))
}

// ============ 规划任务流水线（表单提交 + SSE 进度） ============

export const createPlanningJob = async (payload: {
  form?: TripForm
  requirements?: unknown
}): Promise<JobSnapshot> => {
  try {
    const response = await apiClient.post<JobSnapshot>('/api/v2/planning/jobs', payload)
    return response.data
  } catch (error: any) {
    throw new Error(apiErrorMessage(error, '创建规划任务失败，请稍后重试'))
  }
}

export const getPlanningJob = async (jobId: string): Promise<JobSnapshot> => {
  try {
    const response = await apiClient.get<JobSnapshot>(
      `/api/v2/planning/jobs/${encodeURIComponent(jobId)}`
    )
    return response.data
  } catch (error: any) {
    throw new Error(apiErrorMessage(error, '查询规划任务失败'))
  }
}

export interface PlanningEventsTicket {
  ticket: string
  expires_in_seconds: number
}

export const issuePlanningEventsTicket = async (jobId: string): Promise<PlanningEventsTicket> => {
  try {
    const response = await apiClient.post<PlanningEventsTicket>(
      `/api/v2/planning/jobs/${encodeURIComponent(jobId)}/events-ticket`
    )
    return response.data
  } catch (error: any) {
    throw new Error(apiErrorMessage(error, '获取 SSE 订阅凭证失败，请重新登录'))
  }
}

export const planningJobEventsUrl = (
  jobId: string,
  ticket?: string,
  lastEventId?: number
): string => {
  const base = `${getRuntimeApiBaseUrl()}/api/v2/planning/jobs/${encodeURIComponent(jobId)}/events`
  const params = new URLSearchParams()
  if (ticket) {
    params.set('ticket', ticket)
  }
  if (typeof lastEventId === 'number' && lastEventId > 0) {
    params.set('lastEventId', String(lastEventId))
  }
  const query = params.toString()
  return query ? `${base}?${query}` : base
}

export const cancelPlanningJob = async (jobId: string): Promise<void> => {
  if (!jobId) return
  try {
    await apiClient.post(`/api/v2/planning/jobs/${encodeURIComponent(jobId)}/cancel`)
  } catch {
    // 忽略取消时的网络或过期异常，确保前端立即重置。
  }
}

// ============ 行程结果页确定性调整 ============

export const adjustTripPlan = async (
  planId: string,
  payload: TripPlanAdjustRequest
): Promise<TripPlanResponse> => {
  const safeId = encodeURIComponent(planId || 'local')
  try {
    const response = await apiClient.post<TripPlanResponse>(`/api/trip/plan/${safeId}/adjust`, payload)
    return response.data
  } catch (error: any) {
    throw new Error(apiErrorMessage(error, '行程调整失败'))
  }
}

export const applyAiOps = async (
  planId: string,
  plan: TripPlan,
  ops: AiAdjustOp[]
): Promise<TripPlanResponse> => adjustTripPlan(planId, { plan, action: 'apply_ops', ops })

export const fetchTripAlternatives = async (
  payload: AlternativeRequest
): Promise<AlternativeResponse> => {
  try {
    const response = await apiClient.post<{ code: number; data: AlternativeResponse; message?: string }>(
      '/api/trip/alternatives',
      payload
    )
    if (response.data?.code === 0 && response.data.data) {
      return response.data.data
    }
    throw new Error(response.data?.message || '获取替换推荐失败')
  } catch (error: any) {
    throw new Error(apiErrorMessage(error, '获取替换推荐失败'))
  }
}

/** 手动插入景点：按城市 + 关键词自由搜索高德真实 POI，选中后走 add_poi 落位。 */
export const searchTripPois = async (city: string, keyword: string): Promise<AmapPoiItem[]> => {
  try {
    const response = await apiClient.post<{ code: number; data: AmapPoiItem[]; message?: string }>(
      '/api/trip/poi-search',
      { city, keyword }
    )
    if (response.data?.code === 0) {
      return response.data.data ?? []
    }
    throw new Error(response.data?.message || '搜索地点失败')
  } catch (error: any) {
    throw new Error(apiErrorMessage(error, '搜索地点失败'))
  }
}
