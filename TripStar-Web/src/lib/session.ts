import type { QualityReview } from '@/types/planning'
import type { TripPlan, TripPlanResponse, TripPlanningMode } from '@/types/trip'
import { TRIP_PLANNING_MODE_STORAGE_KEY, TRIP_PLANNING_MODES as MODES } from '@/types/trip'

/**
 * 结果页会话快照。
 *
 * key 与 Vue 版完全一致，旧历史/旧标签页生成的行程可以在 React 结果页直接打开。
 */
const PLAN_KEY = 'tripPlan'
const PLAN_ID_KEY = 'planId'
const PLAN_MESSAGE_KEY = 'planMessage'
const TARGET_BUDGET_KEY = 'targetBudget'
const REVIEW_KEY = 'planReview'
const REPAIR_ROUNDS_KEY = 'planRepairRounds'
const PLAN_STRATEGY_KEY = 'planStrategy'

/** v2 会话与任务的恢复 key（只属于 React 版）。 */
export const CONVERSATION_STORAGE_KEY = 'tripstar.plan.conversation_id'
export const JOB_STORAGE_KEY = 'tripstar.plan.job_id'
const COMPLETED_JOB_KEY = 'tripstar.plan.completed_job_id'

export const persistPlanToSession = (
  response: TripPlanResponse,
  mode: TripPlanningMode,
  targetBudget: number | null,
  review?: QualityReview | null,
  repairRounds = 0,
  strategyUsed = ''
) => {
  if (!response.data) return
  sessionStorage.setItem(PLAN_KEY, JSON.stringify(response.data))
  if (response.plan_id) sessionStorage.setItem(PLAN_ID_KEY, response.plan_id)
  else sessionStorage.removeItem(PLAN_ID_KEY)
  sessionStorage.setItem(PLAN_MESSAGE_KEY, response.message || '')
  if (targetBudget && targetBudget > 0) {
    sessionStorage.setItem(TARGET_BUDGET_KEY, String(targetBudget))
  } else {
    sessionStorage.removeItem(TARGET_BUDGET_KEY)
  }
  sessionStorage.setItem(TRIP_PLANNING_MODE_STORAGE_KEY, mode)
  if (review) sessionStorage.setItem(REVIEW_KEY, JSON.stringify(review))
  else sessionStorage.removeItem(REVIEW_KEY)
  sessionStorage.setItem(REPAIR_ROUNDS_KEY, String(Math.max(0, repairRounds)))
  if (strategyUsed) sessionStorage.setItem(PLAN_STRATEGY_KEY, strategyUsed)
  else sessionStorage.removeItem(PLAN_STRATEGY_KEY)
}

export const readStoredPlan = (): TripPlan | null => {
  if (typeof window === 'undefined') return null
  const raw = sessionStorage.getItem(PLAN_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as TripPlan
  } catch {
    return null
  }
}

export const readStoredPlanReview = (): QualityReview | null => {
  if (typeof window === 'undefined') return null
  const raw = sessionStorage.getItem(REVIEW_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as QualityReview
  } catch {
    return null
  }
}

export const readStoredRepairRounds = (): number => {
  if (typeof window === 'undefined') return 0
  return Math.max(0, Number(sessionStorage.getItem(REPAIR_ROUNDS_KEY)) || 0)
}

/** v2 真实策略 id（hybrid-ai / hybrid-algo / ai-led / rule-based），只存原值不做前端猜测。 */
export const readStoredPlanStrategy = (): string =>
  sessionStorage.getItem(PLAN_STRATEGY_KEY) || ''

export const readStoredPlanMode = (): TripPlanningMode | '' => {
  const saved = sessionStorage.getItem(TRIP_PLANNING_MODE_STORAGE_KEY)
  return saved === MODES.AUTONOMOUS || saved === MODES.XHS_NOTE ? saved : ''
}

export const readStoredPlanId = (): string =>
  sessionStorage.getItem(PLAN_ID_KEY) || 'local'

export const readStoredPlanMessage = (): string => sessionStorage.getItem(PLAN_MESSAGE_KEY) || ''

export const readStoredTargetBudget = (): number | null => {
  const saved = sessionStorage.getItem(TARGET_BUDGET_KEY)
  return saved ? Number(saved) : null
}

export const savePlanSession = (payload: {
  plan: TripPlan
  planId: string
  planMessage: string
  targetBudget: number | null
  mode: TripPlanningMode
  review?: QualityReview | null
  repairRounds?: number
  strategyUsed?: string
}) => {
  sessionStorage.setItem(PLAN_KEY, JSON.stringify(payload.plan))
  sessionStorage.setItem(PLAN_ID_KEY, payload.planId)
  sessionStorage.setItem(PLAN_MESSAGE_KEY, payload.planMessage)
  sessionStorage.setItem(TRIP_PLANNING_MODE_STORAGE_KEY, payload.mode)
  if (payload.targetBudget && payload.targetBudget > 0) {
    sessionStorage.setItem(TARGET_BUDGET_KEY, String(payload.targetBudget))
  } else {
    sessionStorage.removeItem(TARGET_BUDGET_KEY)
  }
  if (payload.review) sessionStorage.setItem(REVIEW_KEY, JSON.stringify(payload.review))
  else sessionStorage.removeItem(REVIEW_KEY)
  sessionStorage.setItem(REPAIR_ROUNDS_KEY, String(Math.max(0, payload.repairRounds ?? 0)))
  if (payload.strategyUsed) sessionStorage.setItem(PLAN_STRATEGY_KEY, payload.strategyUsed)
  else sessionStorage.removeItem(PLAN_STRATEGY_KEY)
}

/** v2 会话 id：刷新后能恢复多轮对话与需求卡。 */
export const readConversationId = (): string =>
  sessionStorage.getItem(CONVERSATION_STORAGE_KEY) || ''

export const saveConversationId = (sessionId: string) => {
  if (!sessionId) sessionStorage.removeItem(CONVERSATION_STORAGE_KEY)
  else sessionStorage.setItem(CONVERSATION_STORAGE_KEY, sessionId)
}

export const readJobId = (): string => sessionStorage.getItem(JOB_STORAGE_KEY) || ''

export const saveJobId = (jobId: string) => {
  if (!jobId) sessionStorage.removeItem(JOB_STORAGE_KEY)
  else sessionStorage.setItem(JOB_STORAGE_KEY, jobId)
}

/** 已处理过的任务 id：避免刷新或返回工作台时重复跟踪并再次跳转结果页。 */
export const readCompletedJobId = (): string => sessionStorage.getItem(COMPLETED_JOB_KEY) || ''

export const saveCompletedJobId = (jobId: string) => {
  if (!jobId) sessionStorage.removeItem(COMPLETED_JOB_KEY)
  else sessionStorage.setItem(COMPLETED_JOB_KEY, jobId)
}
