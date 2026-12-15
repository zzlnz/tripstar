import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { adjustTripPlan } from '@/lib/api'
import { findPlanHistory, savePlanHistory } from '@/lib/history'
import {
  readStoredPlan,
  readStoredPlanId,
  readStoredPlanMessage,
  readStoredPlanMode,
  readStoredPlanReview,
  readStoredPlanStrategy,
  readStoredRepairRounds,
  readStoredTargetBudget,
  savePlanSession,
} from '@/lib/session'
import { isUnverifiedTicket, normalizeTripPlan, recalculateLocalBudget } from '@/lib/trip'
import { formatClock, parseClock, shiftClock } from '@/lib/timeAdjust'
import type { QualityReview } from '@/types/planning'
import type { AiAdjustOp, TripPlan, TripPlanResponse, TripPlanningMode } from '@/types/trip'
import { TRIP_PLANNING_MODES } from '@/types/trip'

/**
 * 结果页行程状态机：加载、编辑、调整、本地持久化、未保存检测与历史同步。
 *
 * 编辑模式只改本地，保存时调用后端 update_plan 重算预算，并返回最新 TripPlan 供云端同步。
 */
export const useTripPlan = (planIdOverride?: string) => {
  const [storedPlanId, setStoredPlanId] = useState(readStoredPlanId)
  const [plan, setPlan] = useState<TripPlan | null>(null)
  const [loaded, setLoaded] = useState(false)
  const [planMessage, setPlanMessage] = useState(readStoredPlanMessage)
  const [targetBudget, setTargetBudget] = useState<number | null>(readStoredTargetBudget)
  const [mode, setMode] = useState<TripPlanningMode | ''>(readStoredPlanMode)
  const [review, setReview] = useState<QualityReview | null>(readStoredPlanReview)
  const [previousReview, setPreviousReview] = useState<QualityReview | null>(null)
  const [strategyUsed, setStrategyUsed] = useState(readStoredPlanStrategy)
  const [repairRounds] = useState(readStoredRepairRounds)
  const [editMode, setEditMode] = useState(false)
  const [adjusting, setAdjusting] = useState(false)
  const baselineRef = useRef<TripPlan | null>(null)
  const baselineSnapshotRef = useRef<string>('')

  const planId = planIdOverride || storedPlanId || 'local'

  // 根据路由 planIdOverride 同步或重置本地状态，避免切换行程时残留上一份行程内容
  useEffect(() => {
    setEditMode(false)
    baselineRef.current = null
    baselineSnapshotRef.current = ''
    setPreviousReview(null)

    const currentSessionId = readStoredPlanId()
    const stored = readStoredPlan()
    if (!planIdOverride || planIdOverride === currentSessionId) {
      setStoredPlanId(currentSessionId)
      setPlan(stored ? normalizeTripPlan(stored) : null)
      setPlanMessage(readStoredPlanMessage())
      setTargetBudget(readStoredTargetBudget())
      setMode(readStoredPlanMode())
      setReview(readStoredPlanReview())
      setStrategyUsed(readStoredPlanStrategy())
      setLoaded(true)
      return
    }

    const historyEntry = findPlanHistory(planIdOverride)
    if (historyEntry) {
      const normalized = normalizeTripPlan(historyEntry.plan)
      if (normalized) {
        savePlanSession({
          plan: normalized,
          planId: historyEntry.plan_id,
          planMessage: historyEntry.plan_message || '',
          targetBudget: historyEntry.target_budget ?? null,
          mode: historyEntry.mode || TRIP_PLANNING_MODES.AUTONOMOUS,
        })
        setStoredPlanId(historyEntry.plan_id)
        setPlan(normalized)
        setPlanMessage(historyEntry.plan_message || '')
        setTargetBudget(historyEntry.target_budget ?? null)
        setMode(historyEntry.mode || TRIP_PLANNING_MODES.AUTONOMOUS)
        setReview(null)
        setStrategyUsed('')
        setLoaded(true)
        return
      }
    }

    // 云端直达（无本地快照）：先置空，交由 Result.tsx 的 fetchSavedTripDetail 补齐
    setPlan(null)
    setReview(null)
    setTargetBudget(null)
    setStrategyUsed('')
    setLoaded(true)
  }, [planIdOverride])

  const isDirty = useMemo(() => {
    if (!editMode || !plan || !baselineSnapshotRef.current) return false
    return JSON.stringify(plan) !== baselineSnapshotRef.current
  }, [editMode, plan])

  const persist = useCallback(
    (next: TripPlan, message?: string, nextReview?: QualityReview | null, nextPlanId?: string) => {
      const effectiveReview = nextReview !== undefined ? nextReview : review
      const effectiveId = nextPlanId || planId
      savePlanSession({
        plan: next,
        planId: effectiveId,
        planMessage: message ?? planMessage,
        targetBudget,
        mode: mode || TRIP_PLANNING_MODES.AUTONOMOUS,
        review: effectiveReview,
        repairRounds,
        strategyUsed,
      })
      savePlanHistory({
        plan_id: effectiveId,
        city: next.city,
        cities: next.cities ?? [],
        start_date: next.start_date,
        end_date: next.end_date,
        travel_days: next.days.length,
        plan: next,
        plan_message: message ?? planMessage,
        target_budget: targetBudget,
        mode: mode || TRIP_PLANNING_MODES.AUTONOMOUS,
      })
    },
    [mode, planId, planMessage, repairRounds, review, strategyUsed, targetBudget]
  )

  const updateReview = useCallback(
    (nextReview: QualityReview | null, recordPrevious = true) => {
      if (recordPrevious && review && nextReview && review.score !== nextReview.score) {
        setPreviousReview(review)
      }
      setReview(nextReview)
      if (plan) {
        persist(plan, undefined, nextReview)
      }
    },
    [persist, plan, review]
  )

  const applyResponse = useCallback(
    (response: TripPlanResponse): TripPlan | null => {
      const next = response.data ? normalizeTripPlan(response.data) : null
      if (!next) return null
      const nextReview = response.review ?? undefined
      if (nextReview !== undefined) {
        if (review && nextReview) {
          setPreviousReview(review)
        }
        setReview(nextReview)
      }
      setPlan(next)
      if (response.message) setPlanMessage(response.message)
      if (response.plan_id) setStoredPlanId(response.plan_id)
      persist(next, response.message, nextReview, response.plan_id)
      if (editMode) {
        const snapshot = JSON.stringify(next)
        baselineRef.current = JSON.parse(snapshot)
        baselineSnapshotRef.current = snapshot
      } else {
        baselineRef.current = null
        baselineSnapshotRef.current = ''
      }
      return next
    },
    [editMode, persist, review]
  )

  const enterEditMode = useCallback(() => {
    if (!plan) return
    const snapshot = JSON.stringify(plan)
    baselineRef.current = JSON.parse(snapshot)
    baselineSnapshotRef.current = snapshot
    setEditMode(true)
  }, [plan])

  const cancelEditMode = useCallback(() => {
    if (baselineRef.current) {
      setPlan(baselineRef.current)
      persist(baselineRef.current)
    }
    baselineRef.current = null
    baselineSnapshotRef.current = ''
    setEditMode(false)
  }, [persist])

  const saveEditMode = useCallback(async (): Promise<TripPlan | null> => {
    if (!plan) return null
    setAdjusting(true)
    try {
      const response = await adjustTripPlan(planId, {
        plan,
        action: 'update_plan',
        budget: targetBudget ?? undefined,
      })
      const updated = applyResponse(response)
      baselineRef.current = null
      baselineSnapshotRef.current = ''
      setEditMode(false)
      return updated ?? plan
    } catch {
      return null
    } finally {
      setAdjusting(false)
    }
  }, [applyResponse, plan, planId, targetBudget])

  const commitLocalPlan = useCallback(
    (mutator: (draft: TripPlan) => void, recalcBudget = false) => {
      setPlan((prev) => {
        if (!prev) return prev
        const draft = JSON.parse(JSON.stringify(prev)) as TripPlan
        mutator(draft)
        if (recalcBudget) recalculateLocalBudget(draft)
        persist(draft)
        return draft
      })
    },
    [persist]
  )

  const moveAttraction = useCallback(
    (dayIndex: number, itemIndex: number, delta: number) => {
      commitLocalPlan((draft) => {
        const list = draft.days?.[dayIndex]?.attractions
        if (!list) return
        const target = itemIndex + delta
        if (target < 0 || target >= list.length) return
        ;[list[itemIndex], list[target]] = [list[target], list[itemIndex]]
      })
    },
    [commitLocalPlan]
  )

  const reorderAttractionsLocal = useCallback(
    (dayIndex: number, orderIndices: number[]) => {
      commitLocalPlan((draft) => {
        const list = draft.days?.[dayIndex]?.attractions
        if (!list || orderIndices.length !== list.length) return
        const reordered = orderIndices
          .map((idx) => list[idx])
          .filter((item): item is NonNullable<typeof item> => Boolean(item))
        if (reordered.length !== list.length) return
        draft.days[dayIndex].attractions = reordered
      })
    },
    [commitLocalPlan]
  )

  const removeAttraction = useCallback(
    (dayIndex: number, itemIndex: number) => {
      commitLocalPlan((draft) => {
        const list = draft.days?.[dayIndex]?.attractions
        if (!list || list.length <= 1) return
        list.splice(itemIndex, 1)
      }, true)
    },
    [commitLocalPlan]
  )

  /** 自由调整景点起止时间；可选择把开始时间的变化量同步平移到当天后续景点。 */
  const updateAttractionTime = useCallback(
    (dayIndex: number, itemIndex: number, start: string, end: string, shiftFollowing = false) => {
      const nextStart = parseClock(start)
      const nextEnd = parseClock(end)
      if (nextStart === null || nextEnd === null || nextEnd <= nextStart) return
      commitLocalPlan((draft) => {
        const list = draft.days?.[dayIndex]?.attractions
        if (!list || itemIndex < 0 || itemIndex >= list.length) return
        const target = list[itemIndex]
        const oldStart = parseClock(target.start_time)
        target.start_time = formatClock(nextStart)
        target.end_time = formatClock(nextEnd)
        target.visit_duration = Math.max(15, nextEnd - nextStart)
        if (!shiftFollowing || oldStart === null) return
        const delta = nextStart - oldStart
        if (delta === 0) return
        for (let i = itemIndex + 1; i < list.length; i += 1) {
          const item = list[i]
          const itemStart = item.start_time ? shiftClock(item.start_time, delta) : null
          const itemEnd = item.end_time ? shiftClock(item.end_time, delta) : null
          if (!itemStart || !itemEnd) continue
          item.start_time = itemStart
          item.end_time = itemEnd
        }
      })
    },
    [commitLocalPlan]
  )

  /** 调整用餐时间（HH:mm）。 */
  const updateMealTime = useCallback(
    (dayIndex: number, mealIndex: number, time: string) => {
      const minutes = parseClock(time)
      if (minutes === null) return
      commitLocalPlan((draft) => {
        const meal = draft.days?.[dayIndex]?.meals?.[mealIndex]
        if (!meal) return
        meal.start_time = formatClock(minutes)
      })
    },
    [commitLocalPlan]
  )

  /** 调整当天回酒店时间（HH:mm）。 */
  const updateHotelReturnTime = useCallback(
    (dayIndex: number, time: string) => {
      const minutes = parseClock(time)
      if (minutes === null) return
      commitLocalPlan((draft) => {
        const day = draft.days?.[dayIndex]
        if (!day) return
        day.hotel_return_time = formatClock(minutes)
      })
    },
    [commitLocalPlan]
  )

  const runAdjust = useCallback(
    async (payload: Omit<Parameters<typeof adjustTripPlan>[1], 'plan'>): Promise<TripPlan | null> => {
      if (!plan) return null
      setAdjusting(true)
      try {
        const response = await adjustTripPlan(planId, {
          plan,
          budget: targetBudget ?? undefined,
          ...payload,
        })
        return applyResponse(response) ?? plan
      } catch {
        return null
      } finally {
        setAdjusting(false)
      }
    },
    [applyResponse, plan, planId, targetBudget]
  )

  const replaceHotel = useCallback(
    (dayIndex: number) => runAdjust({ action: 'replace_hotel', day_index: dayIndex }),
    [runAdjust]
  )

  const swapWithNextDay = useCallback(
    (dayIndex: number) => runAdjust({ action: 'swap_days', day_index: dayIndex, target_day_index: dayIndex + 1 }),
    [runAdjust]
  )

  const applyOps = useCallback(
    (ops: AiAdjustOp[]) => runAdjust({ action: 'apply_ops', ops }),
    [runAdjust]
  )

  const restorePlan = useCallback(
    (snapshot: TripPlan) => {
      setPlan(snapshot)
      persist(snapshot)
    },
    [persist]
  )

  const buildMarkdown = useCallback(() => {
    if (!plan) return ''
    const title = plan.title || `${plan.cities?.length ? plan.cities.join(' · ') : plan.city} ${plan.days.length} 日行程`
    const lines: string[] = [
      `# ${title}`,
      '',
      `- **日期**：${plan.start_date} ~ ${plan.end_date}（共 ${plan.days.length} 天）`,
      `- **目的地**：${plan.cities?.length ? plan.cities.join('、') : plan.city}`,
      `- **预估总费用**：¥${plan.budget?.total ?? 0}${targetBudget ? `（目标预算 ¥${targetBudget}）` : ''}`,
      '',
    ]

    if (plan.overall_suggestions) {
      lines.push(`> ${plan.overall_suggestions}`, '')
    }

    plan.days.forEach((day, idx) => {
      const dayTitle = `## Day ${idx + 1} · ${day.date}${day.city ? `（${day.city}）` : ''}`
      lines.push(dayTitle, '')
      if (day.description) {
        lines.push(day.description, '')
      }
      day.attractions.forEach((spot, spotIdx) => {
        if (spotIdx > 0 && spot.transit_from_prev) {
          const leg = spot.transit_from_prev
          const km = leg.distance_meters >= 1000
            ? `${(leg.distance_meters / 1000).toFixed(1)}km`
            : `${leg.distance_meters}m`
          const fare = leg.cost_yuan && leg.cost_yuan > 0 ? ` · 约¥${leg.cost_yuan}` : ''
          lines.push(`  ↓ ${leg.summary || leg.mode} · 约 ${leg.duration_minutes} 分钟 · ${km}${fare}`)
        }
        const timeRange = spot.start_time && spot.end_time ? `${spot.start_time}-${spot.end_time} ` : ''
        let ticket: string
        if (isUnverifiedTicket(spot)) {
          ticket = '以官方为准'
        } else if ((spot.ticket_price ?? 0) === 0) {
          ticket = spot.price_type === 'free_reservation'
            ? '免费·需预约'
            : spot.price_type === 'partial_free'
              ? '大门票免费'
              : '免费开放'
        } else {
          ticket = `¥${spot.ticket_price}`
        }
        if (spot.price_note) {
          ticket += ` · ${spot.price_note}`
        }
        lines.push(`- **${timeRange}${spot.name}**（${ticket}）`)
        if (spot.address) lines.push(`  - 地址：${spot.address}`)
        if (spot.open_time) lines.push(`  - 开放时间：${spot.open_time}`)
        if (spot.tips) lines.push(`  - 贴士：${spot.tips}`)
      })
      if (day.hotel?.name) {
        lines.push(`- **住宿**：${day.hotel.name}（${day.hotel.estimated_cost ? `约¥${day.hotel.estimated_cost}/晚` : '参考住宿'}）`)
      }
      if (day.meals?.length) {
        const mealText = day.meals
          .map((m) => `${m.start_time ? `${m.start_time} ` : ''}${m.name}${m.estimated_cost ? `(¥${m.estimated_cost})` : ''}`)
          .join(' / ')
        lines.push(`- **餐饮建议**：${mealText}`)
      }
      lines.push('')
    })

    if (plan.budget) {
      const unverified = plan.budget.unverified_ticket_count ?? 0
      const ticketLabel = unverified > 0
        ? `¥${plan.budget.total_attractions}（另有 ${unverified} 处以官方为准，未计入）`
        : `¥${plan.budget.total_attractions}`
      lines.push(
        '## 预算明细',
        '',
        '| 项目 | 预估费用 |',
        '| --- | ---: |',
        `| 景点门票 | ${ticketLabel} |`,
        `| 酒店住宿 | ¥${plan.budget.total_hotels} |`,
        `| 餐饮美食 | ¥${plan.budget.total_meals} |`,
        `| 交通出行 | ¥${plan.budget.total_transportation} |`,
        `| **合计** | **¥${plan.budget.total}** |`,
        ''
      )
    }

    lines.push('---', '_由 织途 · 智能行程规划 生成（把灵感织成顺路好行程，含高德实时路网与 POI 数据）_')
    return lines.join('\n')
  }, [plan, targetBudget])

  const exportMarkdown = useCallback(() => {
    if (!plan) return
    const md = buildMarkdown()
    const blob = new Blob([md], { type: 'text/markdown;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `织途-${plan.city || 'plan'}-行程清单.md`
    anchor.click()
    URL.revokeObjectURL(url)
  }, [buildMarkdown, plan])

  const copyMarkdown = useCallback(async () => {
    if (!plan) return false
    const md = buildMarkdown()
    try {
      await navigator.clipboard.writeText(md)
      return true
    } catch {
      return false
    }
  }, [buildMarkdown, plan])

  const exportJson = useCallback(() => {
    if (!plan) return
    const payload = {
      version: 1,
      exported_at: new Date().toISOString(),
      plan_id: planId,
      target_budget: targetBudget,
      plan,
    }
    const blob = new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `织途-${plan.city || 'plan'}.json`
    anchor.click()
    URL.revokeObjectURL(url)
  }, [plan, planId, targetBudget])

  const planModeLabel =
    mode === TRIP_PLANNING_MODES.XHS_NOTE
      ? '小红书笔记生成'
      : planMessage.includes('规则')
        ? '规则引擎极速版'
        : planMessage.includes('AI')
          ? 'AI 智能规划'
          : 'AI 规划'

  return {
    plan,
    loaded,
    planId,
    planMessage,
    targetBudget,
    mode,
    review,
    previousReview,
    updateReview,
    repairRounds,
    strategyUsed,
    planModeLabel,
    editMode,
    isDirty,
    adjusting,
    enterEditMode,
    saveEditMode,
    cancelEditMode,
    moveAttraction,
    reorderAttractionsLocal,
    removeAttraction,
    updateAttractionTime,
    updateMealTime,
    updateHotelReturnTime,
    replaceHotel,
    swapWithNextDay,
    applyOps,
    applyResponse,
    restorePlan,
    exportJson,
    exportMarkdown,
    copyMarkdown,
  }
}
