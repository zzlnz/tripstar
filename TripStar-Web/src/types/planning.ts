// 规划任务流水线类型：字段名与 Java record 的 Jackson 输出保持一致。

import type { CityStay, TripPlan } from './trip'

export type { CityStay }

export interface TripForm {
  cities: CityStay[]
  start_date: string
  budget: number | null
  transportation: string
  accommodation: string
  preferences: string[]
  free_text_input: string
  /** 高优先级必去清单（来源于想去清单勾选或手动添加），后端将强制优先排入 */
  must_see?: string[]
}

export interface PlanDefect {
  code: string
  severity: 'high' | 'medium' | 'low' | string
  dayIndex: number
  target: string
  detail: string
  cause?: string
  impact?: string
  advice?: string
}

export interface QualityReview {
  score: number
  dimensions: Record<string, number>
  issues: PlanDefect[]
  verdict: string
  summary: string
  riskNotes: string[]
  status: string
}

export type PlanningStage =
  | 'QUEUED'
  | 'RESEARCHING'
  | 'PLANNING'
  | 'VALIDATING'
  | 'REVIEWING'
  | 'REPAIRING'
  | 'ASSEMBLING'
  | 'COMPLETED'
  | 'FAILED'

export interface PlanningTraceEntry {
  stage: PlanningStage
  status: string
  message: string
  elapsed_ms: number
}

export interface PlanningEvent {
  jobId: string
  seq: number
  stage: PlanningStage
  status: 'running' | 'done' | 'completed' | 'failed' | string
  message: string
  progress: number
  elapsed_ms: number
  detail?: Record<string, unknown>
  trace_id?: string
}

export interface JobSnapshot {
  job_id: string
  session_id: string
  stage: PlanningStage
  status: string
  progress: number
  message: string
  plan: TripPlan | null
  plan_id: string | null
  review: QualityReview | null
  strategy_used: string
  risk_notes: string[]
  trace: PlanningTraceEntry[]
  error: string | null
}

/** 9 阶段展示顺序与文案：与 PlanningStage 枚举一一对应。 */
export const PLANNING_STAGE_META: Array<{
  stage: PlanningStage
  label: string
  description: string
}> = [
  { stage: 'QUEUED', label: '等待开始', description: '任务已入队' },
  { stage: 'RESEARCHING', label: '资料采集', description: '采集高德真实景点、酒店与餐饮' },
  { stage: 'PLANNING', label: '路线选点', description: '结合偏好与预算编排每日行程' },
  { stage: 'VALIDATING', label: '一致性校验', description: '检查闭馆、时间轴与折返风险' },
  { stage: 'REVIEWING', label: '质量审核', description: '多维度审核行程可行性' },
  { stage: 'REPAIRING', label: '自动修复', description: '针对高危问题自动优化调整' },
  { stage: 'ASSEMBLING', label: '组装结果', description: '补齐真实站间通勤与费用明细' },
  { stage: 'COMPLETED', label: '生成完成', description: '行程已就绪' },
]
