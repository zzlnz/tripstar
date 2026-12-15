import { beforeEach, describe, expect, it } from 'vitest'
import type { QualityReview } from '@/types/planning'
import type { TripPlan, TripPlanResponse } from '@/types/trip'
import {
  persistPlanToSession,
  readCompletedJobId,
  readConversationId,
  readStoredPlan,
  readStoredPlanId,
  readStoredPlanMessage,
  readStoredPlanMode,
  readStoredPlanReview,
  readStoredPlanStrategy,
  readStoredRepairRounds,
  readStoredTargetBudget,
  saveCompletedJobId,
  saveConversationId,
} from '@/lib/session'

const plan = (): TripPlan => ({
  city: '北京',
  cities: ['北京'],
  start_date: '2026-10-01',
  end_date: '2026-10-03',
  days: [{ date: '2026-10-01', day_index: 0, description: '', transportation: '', accommodation: '', attractions: [], meals: [] }],
  weather_info: [],
  overall_suggestions: '',
})

const review: QualityReview = {
  score: 72,
  dimensions: { feasibility: 80 },
  issues: [],
  verdict: 'needs_repair',
  summary: '有风险',
  riskNotes: ['第一天偏赶'],
  status: 'ai',
}

const response = (withPlan = true): TripPlanResponse => ({
  success: true,
  message: 'AI 智能规划 · 审核 72 分',
  plan_id: 'job-1',
  data: withPlan ? plan() : undefined,
})

describe('plan session', () => {
  beforeEach(() => window.sessionStorage.clear())

  it('与 Vue 版同 key 持久化行程、审核与修复轮次', () => {
    persistPlanToSession(response(), 'autonomous', 4000, review, 2, 'hybrid-ai')

    expect(readStoredPlan()?.city).toBe('北京')
    expect(readStoredPlanId()).toBe('job-1')
    expect(readStoredPlanMessage()).toContain('审核 72 分')
    expect(readStoredTargetBudget()).toBe(4000)
    expect(readStoredPlanMode()).toBe('autonomous')
    expect(readStoredPlanReview()?.score).toBe(72)
    expect(readStoredRepairRounds()).toBe(2)
    expect(readStoredPlanStrategy()).toBe('hybrid-ai')
  })

  it('没有行程数据时不写入任何 key', () => {
    persistPlanToSession(response(false), 'xhs_note', null)
    expect(readStoredPlan()).toBeNull()
    expect(readStoredPlanId()).toBe('local')
    expect(readStoredRepairRounds()).toBe(0)
    expect(readStoredPlanStrategy()).toBe('')
  })

  it('会话与已处理任务 id 可恢复', () => {
    saveConversationId('session-9')
    saveCompletedJobId('job-9')
    expect(readConversationId()).toBe('session-9')
    expect(readCompletedJobId()).toBe('job-9')

    saveConversationId('')
    saveCompletedJobId('')
    expect(readConversationId()).toBe('')
    expect(readCompletedJobId()).toBe('')
  })
})
