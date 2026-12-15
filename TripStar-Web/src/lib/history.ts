import type { TripPlan } from '@/types/trip'
import { TRIP_PLANNING_MODES, type TripPlanningMode } from '@/types/trip'

/**
 * 本地行程历史。
 *
 * 后端历史接口不落库，这里用 localStorage 保存完整快照；
 * storage key 与 Vue 版一致，旧历史在新结果页可直接打开。
 */
const HISTORY_STORAGE_KEY = 'tripstar.plan-history'
const HISTORY_LIMIT = 8

export interface LocalHistoryEntry {
  plan_id: string
  city: string
  cities: string[]
  start_date: string
  end_date: string
  travel_days: number
  updated_at: string
  plan: TripPlan
  graph_data?: unknown
  plan_message: string
  target_budget: number | null
  mode: TripPlanningMode
}

export type LocalHistoryInput = Omit<LocalHistoryEntry, 'plan_id' | 'updated_at'> & {
  plan_id?: string
}

const normalizeId = (entry: Pick<LocalHistoryEntry, 'plan_id' | 'city' | 'start_date'>): string => {
  const id = String(entry.plan_id ?? '').trim()
  if (id && id !== 'local') return id
  return `${entry.city || 'trip'}-${entry.start_date || ''}`
}

export const listPlanHistory = (): LocalHistoryEntry[] => {
  if (typeof window === 'undefined') return []
  try {
    const raw = window.localStorage.getItem(HISTORY_STORAGE_KEY)
    if (!raw) return []
    const parsed = JSON.parse(raw)
    if (!Array.isArray(parsed)) return []
    return parsed.filter((item): item is LocalHistoryEntry => Boolean(item?.plan?.days?.length))
  } catch {
    return []
  }
}

export const findPlanHistory = (planId: string): LocalHistoryEntry | null => {
  const key = String(planId ?? '').trim()
  if (!key) return null
  return listPlanHistory().find((item) => normalizeId(item) === key) ?? null
}

export const savePlanHistory = (input: LocalHistoryInput): LocalHistoryEntry[] => {
  if (typeof window === 'undefined' || !input.plan?.days?.length) return listPlanHistory()

  const entry: LocalHistoryEntry = {
    ...input,
    plan_id: normalizeId({ plan_id: input.plan_id ?? '', city: input.city, start_date: input.start_date }),
    updated_at: new Date().toISOString(),
    cities: input.cities ?? [],
    plan_message: input.plan_message ?? '',
    target_budget: input.target_budget ?? null,
    mode: input.mode ?? TRIP_PLANNING_MODES.AUTONOMOUS,
  }

  const rest = listPlanHistory().filter((item) => normalizeId(item) !== entry.plan_id)
  const next = [entry, ...rest].slice(0, HISTORY_LIMIT)
  try {
    window.localStorage.setItem(HISTORY_STORAGE_KEY, JSON.stringify(next))
  } catch {
    // 配额不足时放弃写入历史，不影响主流程。
  }
  return next
}

export const removePlanHistory = (planId: string): LocalHistoryEntry[] => {
  if (typeof window === 'undefined') return []
  const key = String(planId ?? '').trim()
  const next = listPlanHistory().filter((item) => normalizeId(item) !== key)
  try {
    window.localStorage.setItem(HISTORY_STORAGE_KEY, JSON.stringify(next))
  } catch {
    // 忽略存储异常
  }
  return next
}

export const clearPlanHistory = (): void => {
  if (typeof window === 'undefined') return
  try {
    window.localStorage.removeItem(HISTORY_STORAGE_KEY)
  } catch {
    // 忽略存储异常
  }
}
