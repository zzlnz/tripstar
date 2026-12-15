import { useCallback, useEffect, useState } from 'react'
import {
  clearPlanHistory,
  findPlanHistory,
  listPlanHistory,
  removePlanHistory,
  savePlanHistory,
  type LocalHistoryEntry,
} from '@/lib/history'
import { savePlanSession } from '@/lib/session'
import { normalizeTripPlan } from '@/lib/trip'
import type { TripPlanResponse, TripPlanningMode } from '@/types/trip'
import { TRIP_PLANNING_MODES } from '@/types/trip'

/** 本地规划历史：列表加载、打开回放、生成成功后写入。 */
export const useTripHistory = () => {
  const [entries, setEntries] = useState<LocalHistoryEntry[]>([])

  const refresh = useCallback(() => {
    setEntries(listPlanHistory().slice(0, 6))
  }, [])

  useEffect(() => {
    refresh()
  }, [refresh])

  const openPlan = useCallback((planId: string): boolean => {
    const entry = findPlanHistory(planId)
    if (!entry) {
      refresh()
      return false
    }
    const plan = normalizeTripPlan(entry.plan)
    if (!plan) {
      refresh()
      return false
    }
    savePlanSession({
      plan,
      planId: entry.plan_id,
      planMessage: entry.plan_message || '',
      targetBudget: entry.target_budget ?? null,
      mode: entry.mode || TRIP_PLANNING_MODES.AUTONOMOUS,
    })
    return true
  }, [refresh])

  const record = useCallback(
    (response: TripPlanResponse, mode: TripPlanningMode, targetBudget: number | null) => {
      if (!response.data) return
      setEntries(
        savePlanHistory({
          plan_id: response.plan_id,
          city: response.data.city,
          cities: response.data.cities ?? [],
          start_date: response.data.start_date,
          end_date: response.data.end_date,
          travel_days: response.data.days.length,
          plan: response.data,
          plan_message: response.message || '',
          target_budget: targetBudget,
          mode,
        }).slice(0, 6)
      )
    },
    []
  )

  const remove = useCallback((planId: string) => {
    setEntries(removePlanHistory(planId).slice(0, 6))
  }, [])

  const clear = useCallback(() => {
    clearPlanHistory()
    setEntries([])
  }, [])

  return { entries, refresh, openPlan, record, remove, clear }
}
