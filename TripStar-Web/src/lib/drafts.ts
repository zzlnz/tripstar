import type { WishlistItem } from '@/lib/wishlist'
import type { CityStay } from '@/types/trip'

export const MANUAL_DRAFT_KEY = 'tripstar.draft.manual.v1'
export const AI_PLAN_DRAFT_KEY = 'tripstar.draft.ai.v1'
export const PENDING_TRANSFER_KEY = 'tripstar.transfer.pending.v1'
export const TRANSFER_EVENT = 'tripstar:transfer-ready'

export interface ManualDraftDay {
  attractionIds: Array<number | string>
  hotelId: number | string | null
  restaurantIds: Array<number | string>
}

export interface ManualTripDraft {
  city: string
  title: string
  startDate: string
  daysCount: number
  targetBudget: string
  transportation: string
  activeDay: number
  draftDays: ManualDraftDay[]
}

export interface AiPlanDraft {
  cities: CityStay[]
  startDate: string
  budget: string
  transportation: string
  accommodation: string
  preferences: string[]
  freeText: string
  mustSee?: string[]
}

export interface PendingPlanTransfer {
  target: 'form' | 'manual'
  source: 'wishlist'
  items: WishlistItem[]
  createdAt: number
}

const canUseStorage = () => typeof window !== 'undefined'

export const readManualDraft = (): ManualTripDraft | null => {
  if (!canUseStorage()) return null
  try {
    const raw = window.localStorage.getItem(MANUAL_DRAFT_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<ManualTripDraft>
    if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.draftDays)) return null
    return {
      city: typeof parsed.city === 'string' && parsed.city.trim() ? parsed.city : '北京',
      title: typeof parsed.title === 'string' ? parsed.title : '',
      startDate: typeof parsed.startDate === 'string' ? parsed.startDate : '',
      daysCount:
        typeof parsed.daysCount === 'number' && parsed.daysCount >= 1 && parsed.daysCount <= 7
          ? parsed.daysCount
          : parsed.draftDays.length || 2,
      targetBudget: typeof parsed.targetBudget === 'string' ? parsed.targetBudget : '2000',
      transportation: typeof parsed.transportation === 'string' ? parsed.transportation : '公共交通',
      activeDay: typeof parsed.activeDay === 'number' && parsed.activeDay >= 0 ? parsed.activeDay : 0,
      draftDays: parsed.draftDays.map((d) => ({
        attractionIds: Array.isArray(d?.attractionIds) ? d.attractionIds : [],
        hotelId: d?.hotelId ?? null,
        restaurantIds: Array.isArray(d?.restaurantIds) ? d.restaurantIds : [],
      })),
    }
  } catch {
    return null
  }
}

export const saveManualDraft = (draft: ManualTripDraft): void => {
  if (!canUseStorage()) return
  try {
    window.localStorage.setItem(MANUAL_DRAFT_KEY, JSON.stringify(draft))
  } catch {
    // 存储配额不足时忽略
  }
}

export const clearManualDraft = (): void => {
  if (!canUseStorage()) return
  window.localStorage.removeItem(MANUAL_DRAFT_KEY)
}

export const readAiPlanDraft = (): AiPlanDraft | null => {
  if (!canUseStorage()) return null
  try {
    const raw = window.localStorage.getItem(AI_PLAN_DRAFT_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<AiPlanDraft>
    if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.cities) || parsed.cities.length === 0) {
      return null
    }
    return {
      cities: parsed.cities.map((c) => ({
        city: typeof c?.city === 'string' ? c.city : '',
        days: typeof c?.days === 'number' && c.days >= 1 ? c.days : 2,
      })),
      startDate: typeof parsed.startDate === 'string' ? parsed.startDate : '',
      budget: typeof parsed.budget === 'string' ? parsed.budget : '',
      transportation: typeof parsed.transportation === 'string' ? parsed.transportation : '公共交通',
      accommodation: typeof parsed.accommodation === 'string' ? parsed.accommodation : '中端舒适',
      preferences: Array.isArray(parsed.preferences) ? parsed.preferences : [],
      freeText: typeof parsed.freeText === 'string' ? parsed.freeText : '',
      mustSee: Array.isArray(parsed.mustSee)
        ? parsed.mustSee.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
        : [],
    }
  } catch {
    return null
  }
}

export const saveAiPlanDraft = (draft: AiPlanDraft): void => {
  if (!canUseStorage()) return
  try {
    window.localStorage.setItem(AI_PLAN_DRAFT_KEY, JSON.stringify(draft))
  } catch {
    // 忽略存储异常
  }
}

export const clearAiPlanDraft = (): void => {
  if (!canUseStorage()) return
  window.localStorage.removeItem(AI_PLAN_DRAFT_KEY)
}

export const setPendingTransfer = (payload: PendingPlanTransfer): void => {
  if (!canUseStorage()) return
  try {
    window.sessionStorage.setItem(PENDING_TRANSFER_KEY, JSON.stringify(payload))
    window.dispatchEvent(new CustomEvent(TRANSFER_EVENT, { detail: payload }))
  } catch {
    // ignore
  }
}

export const peekPendingTransfer = (target?: 'form' | 'manual'): PendingPlanTransfer | null => {
  if (!canUseStorage()) return null
  try {
    const raw = window.sessionStorage.getItem(PENDING_TRANSFER_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<PendingPlanTransfer>
    if (!parsed || (parsed.target !== 'form' && parsed.target !== 'manual') || !Array.isArray(parsed.items)) {
      return null
    }
    if (target && parsed.target !== target) return null
    return parsed as PendingPlanTransfer
  } catch {
    return null
  }
}

export const consumePendingTransfer = (target: 'form' | 'manual'): PendingPlanTransfer | null => {
  const payload = peekPendingTransfer(target)
  if (!payload || !canUseStorage()) return null
  window.sessionStorage.removeItem(PENDING_TRANSFER_KEY)
  return payload
}
