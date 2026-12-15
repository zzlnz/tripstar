import { useEffect, useMemo, useRef, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import {
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Compass,
  Lightbulb,
  Link2,
  Map as MapIcon,
  Sparkles,
  Wallet,
} from 'lucide-react'
import { toast } from 'sonner'
import NavBar from '@/components/layout/NavBar'
import TripStickyBar from '@/components/result/TripStickyBar'
import QualityReviewCard from '@/components/result/QualityReviewCard'
import DayPills from '@/components/result/DayPills'
import DaySummaryCard from '@/components/result/DaySummaryCard'
import TripTimeline from '@/components/result/TripTimeline'
import MapPanel from '@/components/result/MapPanel'
import BudgetPanel from '@/components/result/BudgetPanel'
import ReactReplanPanel, { type PendingReactTask } from '@/components/result/ReactReplanPanel'
import AlternativePickerModal, { type AlternativeTarget } from '@/components/result/AlternativePickerModal'
import InsertSpotModal, { type InsertSpotTarget } from '@/components/result/InsertSpotModal'
import TripBookingModal from '@/components/result/TripBookingModal'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { ResultPageSkeleton } from '@/components/ui/skeleton'
import { useTripPlan } from '@/hooks/useTripPlan'
import { inferRouteMode, useAmapDayRoute } from '@/hooks/useAmapDayRoute'
import { useAuth } from '@/lib/auth'
import { adjustTripPlan } from '@/lib/api'
import { evaluateTripPlanApi, fetchSavedTripDetail, saveTripPlanApi } from '@/lib/ssmApi'
import { weatherObjectForDay } from '@/lib/trip'
import { cn } from '@/lib/utils'
import type { PlanDefect, QualityReview } from '@/types/planning'
import type { AlternativeOption, AmapPoiItem, Location, Meal, TripPlan } from '@/types/trip'

type RightTab = 'map' | 'budget' | 'react'

/** 行程结果页：超薄双层毛玻璃顶栏 + 按需展开五维面板 + 降噪时间轴 + 右侧 Apple 分段联动工作区。 */
export default function Result() {
  const navigate = useNavigate()
  const [searchParams] = useSearchParams()
  const planIdParam = searchParams.get('plan_id') || searchParams.get('planId') || undefined
  const dbIdParam = searchParams.get('db_id') || undefined
  const { isAuthenticated } = useAuth()
  const [dbTripId, setDbTripId] = useState<string | number | null>(dbIdParam ?? null)
  const [bookingOpen, setBookingOpen] = useState(false)
  const [savingCloud, setSavingCloud] = useState(false)
  const [leaveConfirmOpen, setLeaveConfirmOpen] = useState(false)

  const {
    plan,
    loaded,
    planId,
    planModeLabel,
    strategyUsed,
    targetBudget,
    review,
    previousReview,
    updateReview,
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
    swapWithNextDay,
    applyResponse,
    restorePlan,
    exportJson,
    exportMarkdown,
    copyMarkdown,
  } = useTripPlan(planIdParam)

  const [activeDayIndex, setActiveDayIndex] = useState(0)
  const [rightTab, setRightTab] = useState<RightTab>('map')
  const [highlightedCardId, setHighlightedCardId] = useState('')
  const [mapHoveredCardId, setMapHoveredCardId] = useState<string | null>(null)
  const [mapExpanded, setMapExpanded] = useState(false)
  // 首屏极致清爽：默认隐藏五维面板，点击顶栏五维评分徽章按需展开
  const [reviewOpen, setReviewOpen] = useState(false)
  const [sourcesOpen, setSourcesOpen] = useState(false)
  const [quickAdjusting, setQuickAdjusting] = useState(false)
  const [pendingReactTask, setPendingReactTask] = useState<PendingReactTask | null>(null)
  const [altModalOpen, setAltModalOpen] = useState(false)
  const [altTarget, setAltTarget] = useState<AlternativeTarget | null>(null)
  const [insertModalOpen, setInsertModalOpen] = useState(false)
  const [insertTarget, setInsertTarget] = useState<InsertSpotTarget | null>(null)
  const evaluatedPlanKeyRef = useRef<string>('')
  const reviewCardRef = useRef<HTMLDivElement | null>(null)
  const asidePanelRef = useRef<HTMLElement | null>(null)
  const mapContainerRef = useRef<HTMLDivElement | null>(null)
  const highlightTimer = useRef<number | null>(null)

  useEffect(() => {
    setActiveDayIndex(0)
    setReviewOpen(false)
    setDbTripId(dbIdParam ?? null)
    window.scrollTo(0, 0)
  }, [planIdParam, dbIdParam])

  useEffect(() => {
    if (!plan?.days?.length) return
    if (activeDayIndex >= plan.days.length) {
      setActiveDayIndex(Math.max(0, plan.days.length - 1))
    }
  }, [activeDayIndex, plan?.days?.length])

  useEffect(() => {
    if (!editMode || !isDirty) return
    const handleBeforeUnload = (e: BeforeUnloadEvent) => {
      e.preventDefault()
      e.returnValue = ''
    }
    window.addEventListener('beforeunload', handleBeforeUnload)
    return () => window.removeEventListener('beforeunload', handleBeforeUnload)
  }, [editMode, isDirty])

  const currentDay = useMemo(() => plan?.days?.[activeDayIndex] ?? null, [plan, activeDayIndex])
  const dayCity = currentDay?.city || plan?.city || ''

  const matchedRequirementsByCardId = useMemo(() => {
    const map: Record<string, string[]> = {}
    for (const h of plan?.requirement_highlights ?? []) {
      if (h.matched && h.card_id) {
        if (!map[h.card_id]) map[h.card_id] = []
        map[h.card_id].push(h.text)
      }
    }
    return map
  }, [plan?.requirement_highlights])

  const jumpToCard = (dayIndex: number, cardId: string) => {
    setMapExpanded(false)
    setActiveDayIndex(dayIndex)
    setHighlightedCardId(cardId)
    if (highlightTimer.current) window.clearTimeout(highlightTimer.current)
    highlightTimer.current = window.setTimeout(() => setHighlightedCardId(''), 2200)
    window.setTimeout(() => {
      document.getElementById(cardId)?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    }, 90)
  }

  const map = useAmapDayRoute({
    containerRef: mapContainerRef,
    day: currentDay,
    city: dayCity,
    dayIndex: activeDayIndex,
    onMarkerClick: (dayIndex, cardId) => jumpToCard(dayIndex, cardId),
    onMarkerHover: (cardId) => setMapHoveredCardId(cardId),
  })

  useEffect(() => {
    if (!currentDay) return
    map.setMode(inferRouteMode(currentDay.transportation))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeDayIndex, currentDay?.transportation])

  useEffect(() => {
    if (rightTab === 'map') {
      window.setTimeout(() => map.resize(), 80)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [rightTab])

  useEffect(
    () => () => {
      if (highlightTimer.current) window.clearTimeout(highlightTimer.current)
    },
    []
  )

  const focusOnMap = (location?: Location | null, name?: string, cardId?: string) => {
    if (editMode) return
    if (!location?.longitude || !location?.latitude) {
      toast.info(name ? `「${name}」暂无精确坐标，可点击「导航」按名称检索` : '该地点暂无精确坐标')
      return
    }
    setRightTab('map')
    if (typeof window !== 'undefined' && window.innerWidth < 1024) {
      asidePanelRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    }
    window.setTimeout(() => map.focus(location, cardId), 110)
  }

  const handleHoverCard = (cardId: string | null) => {
    if (rightTab !== 'map') return
    map.highlightMarker(cardId)
  }

  useEffect(() => {
    if (!loaded || !isAuthenticated) return
    const lookupKey = dbIdParam || planIdParam
    if (!lookupKey || lookupKey === 'local') return
    if (plan && dbTripId) return
    fetchSavedTripDetail(lookupKey)
      .then((saved) => {
        setDbTripId(saved.id)
        if (!plan && saved.plan) {
          applyResponse({
            success: true,
            message: saved.sourceMode === 'MANUAL' ? '手动规划行程' : 'AI 智能规划行程',
            plan_id: saved.planUid,
            data: saved.plan,
            review: saved.review ?? undefined,
          })
        } else if (saved.review && !review) {
          updateReview(saved.review, false)
        }
      })
      .catch(() => {})
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [loaded, isAuthenticated, dbIdParam, planIdParam])

  useEffect(() => {
    if (!loaded || !plan || review) return
    const key = `${planId}:${plan.start_date}:${plan.days?.length ?? 0}:${plan.budget?.total ?? 0}`
    if (evaluatedPlanKeyRef.current === key) return
    evaluatedPlanKeyRef.current = key
    evaluateTripPlanApi({ plan, targetBudget })
      .then((evaluated) => updateReview(evaluated, false))
      .catch(() => {})
  }, [loaded, plan, planId, review, targetBudget, updateReview])

  const syncPlanToDb = async (nextPlan: TripPlan, nextReview?: QualityReview | null) => {
    if (!isAuthenticated) return
    try {
      const saved = await saveTripPlanApi({
        planUid: planId && planId !== 'local' ? planId : undefined,
        title: nextPlan.title || `${nextPlan.city} ${nextPlan.days.length} 日行程`,
        targetBudget,
        sourceMode: strategyUsed === 'manual-ssm' ? 'MANUAL' : 'AI_FREE',
        strategyUsed: strategyUsed || 'ai-free',
        plan: nextPlan,
        review: (nextReview !== undefined ? nextReview : review) ?? null,
      })
      setDbTripId(saved.id)
    } catch {
      // 静默同步失败时不阻断主流程
    }
  }

  const handleSaveToCloud = async () => {
    if (!plan) return
    if (!isAuthenticated) {
      toast.info('保存到云端行程库请先登录')
      navigate('/login', { state: { from: window.location.pathname + window.location.search } })
      return
    }
    setSavingCloud(true)
    try {
      const saved = await saveTripPlanApi({
        planUid: planId && planId !== 'local' ? planId : undefined,
        title: plan.title || `${plan.city} ${plan.days.length} 日行程`,
        targetBudget,
        sourceMode: strategyUsed === 'manual-ssm' ? 'MANUAL' : 'AI_FREE',
        strategyUsed: strategyUsed || 'ai-free',
        plan,
        review: review ?? null,
      })
      setDbTripId(saved.id)
      toast.success(`已保存到「我的行程」（#${saved.id}）`)
    } catch (err: any) {
      toast.error(err?.message || '保存失败')
    } finally {
      setSavingCloud(false)
    }
  }

  const handleApplied = (response: Parameters<typeof applyResponse>[0]) => {
    const updated = applyResponse(response)
    if (updated) {
      void syncPlanToDb(updated, response.review)
    }
  }

  const triggerReactOptimization = (prompt: string, autoRun = true) => {
    setRightTab('react')
    if (typeof window !== 'undefined' && window.innerWidth < 1024) {
      asidePanelRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    }
    setPendingReactTask({ id: Date.now(), prompt, autoRun })
  }

  const handleOptimizeIssue = (issue: PlanDefect) => {
    const dayLabel = issue.dayIndex >= 0 ? `第 ${issue.dayIndex + 1} 天` : '全程'
    const advice = issue.advice ? `（建议：${issue.advice}）` : ''
    const prompt = `请针对五维体检发现的问题做 ReAct 动态规划修复：${dayLabel}「${issue.target || '当前安排'}」存在「${issue.detail}」${advice}。请先调用天气、余票/酒店库存和路网工具核验真实数据，再给出可执行提分方案。`
    triggerReactOptimization(prompt, true)
  }

  const handleOptimizeAll = () => {
    if (!review) {
      setRightTab('react')
      return
    }
    const topIssues = (review.issues ?? []).slice(0, 3)
    if (topIssues.length > 0) {
      const details = topIssues
        .map((d) => `${d.dayIndex >= 0 ? `第${d.dayIndex + 1}天` : '全程'}${d.target ? `「${d.target}」` : ''}：${d.detail}`)
        .join('；')
      const prompt = `当前行程五维体检综合 ${review.score} 分，请帮我围绕以下问题一键提分优化：${details}。请先核验天气、本地库存与路网耗时，再输出最优可执行操作。`
      triggerReactOptimization(prompt, true)
      return
    }
    const dimEntries = Object.entries(review.dimensions ?? {}).sort((a, b) => a[1] - b[1])
    const weakest = dimEntries.slice(0, 2).map(([k, v]) => `${k}=${v}`).join('、')
    triggerReactOptimization(
      `当前行程五维体检 ${review.score} 分（偏弱项：${weakest}），请结合天气、余票与路网耗时检查是否还能进一步顺路或提升住宿性价比并实时提分。`,
      true
    )
  }

  const handleSaveEdit = async () => {
    const updated = await saveEditMode()
    if (updated) {
      toast.success('行程修改已保存')
      void syncPlanToDb(updated)
    } else {
      toast.error('保存失败，请检查后端服务')
    }
  }

  const handleReplaceHotel = (dayIndex: number) => {
    const hotelName = plan?.days?.[dayIndex]?.hotel?.name || '当前酒店'
    setAltTarget({
      dayIndex,
      targetType: 'hotel',
      currentName: hotelName,
    })
    setAltModalOpen(true)
  }

  const handleSwapNextDay = async () => {
    const updated = await swapWithNextDay(activeDayIndex)
    if (updated) {
      toast.success('已与下一天互换')
      void syncPlanToDb(updated)
    } else {
      toast.error('互换天次失败')
    }
  }

  const handleOptimizeDayRoute = async (dayIdx: number) => {
    if (!plan) return
    setQuickAdjusting(true)
    try {
      const res = await adjustTripPlan(planId, {
        plan,
        action: 'optimize_day_route',
        day_index: dayIdx,
        budget: targetBudget ?? undefined,
      })
      handleApplied(res)
      toast.success(res.message || '已顺路重排并重算站间通勤')
    } catch (err: any) {
      toast.error(err?.message || '顺路优化失败')
    } finally {
      setQuickAdjusting(false)
    }
  }

  const handleSwapSimilarPoi = (dayIdx: number, itemIdx: number) => {
    if (!plan) return
    const spotName = plan.days?.[dayIdx]?.attractions?.[itemIdx]?.name || '当前景点'
    setAltTarget({
      dayIndex: dayIdx,
      targetType: 'attraction',
      itemIndex: itemIdx,
      currentName: spotName,
    })
    setAltModalOpen(true)
  }

  const handleSwapMeal = (dayIdx: number, mealIdx: number, meal: Meal) => {
    if (!plan) return
    setAltTarget({
      dayIndex: dayIdx,
      targetType: 'meal',
      itemIndex: mealIdx,
      mealType: meal.type,
      currentName: meal.name,
    })
    setAltModalOpen(true)
  }

  const handleConfirmAlternative = async (
    option: AlternativeOption,
    options: { applyAllCityDays: boolean }
  ) => {
    if (!plan || !altTarget) return
    setQuickAdjusting(true)
    try {
      const action =
        altTarget.targetType === 'hotel'
          ? 'replace_hotel_poi'
          : altTarget.targetType === 'meal'
            ? 'replace_meal_poi'
            : 'replace_attraction_poi'
      const res = await adjustTripPlan(planId, {
        plan,
        action,
        day_index: altTarget.dayIndex,
        item_index: altTarget.itemIndex,
        keyword:
          altTarget.targetType === 'hotel'
            ? options.applyAllCityDays
              ? 'all_city_days'
              : 'single_day'
            : altTarget.mealType,
        poi: option.raw_poi,
        budget: targetBudget ?? undefined,
      })
      handleApplied(res)
      setAltModalOpen(false)
      toast.success(res.message || `已更换为「${option.name}」`)
    } catch (err: any) {
      toast.error(err?.message || '替换失败')
    } finally {
      setQuickAdjusting(false)
    }
  }

  const handleInsertSpot = (dayIdx: number, insertIdx: number) => {
    if (!plan) return
    setInsertTarget({ dayIndex: dayIdx, insertIndex: insertIdx })
    setInsertModalOpen(true)
  }

  const handleConfirmInsert = async (poi: AmapPoiItem) => {
    if (!plan || !insertTarget) return
    setQuickAdjusting(true)
    try {
      const res = await adjustTripPlan(planId, {
        plan,
        action: 'add_poi',
        day_index: insertTarget.dayIndex,
        item_index: insertTarget.insertIndex,
        poi,
        budget: targetBudget ?? undefined,
      })
      handleApplied(res)
      setInsertModalOpen(false)
      toast.success(res.message || `已插入「${poi.name}」并重算路线与预算`)
    } catch (err: any) {
      toast.error(err?.message || '插入景点失败')
    } finally {
      setQuickAdjusting(false)
    }
  }

  // 时间调控属于行程编辑：浏览态下首次调时间时自动进入编辑模式，保存时统一提交后端
  const ensureTimeEditMode = () => {
    if (!editMode) {
      enterEditMode()
      toast.info('已进入编辑模式，调整完成后点右上角「完成保存」')
    }
  }

  const handleUpdateAttractionTime = (
    dayIdx: number,
    itemIdx: number,
    start: string,
    end: string,
    shiftFollowing: boolean
  ) => {
    ensureTimeEditMode()
    updateAttractionTime(dayIdx, itemIdx, start, end, shiftFollowing)
  }

  const handleUpdateMealTime = (dayIdx: number, mealIdx: number, time: string) => {
    ensureTimeEditMode()
    updateMealTime(dayIdx, mealIdx, time)
  }

  const handleUpdateHotelReturnTime = (dayIdx: number, time: string) => {
    ensureTimeEditMode()
    updateHotelReturnTime(dayIdx, time)
  }

  const handleReorderDay = async (dayIdx: number, orderIndices: number[]) => {
    if (!plan) return
    const runLocalReorder = () => reorderAttractionsLocal(dayIdx, orderIndices)
    const prefersReducedMotion =
      typeof window !== 'undefined' &&
      typeof window.matchMedia === 'function' &&
      window.matchMedia('(prefers-reduced-motion: reduce)').matches

    const applyOptimisticReorder = () => {
      if (!prefersReducedMotion && typeof (document as any).startViewTransition === 'function') {
        try {
          ;(document as any).startViewTransition(runLocalReorder)
          return
        } catch {
          // 回退到直接更新
        }
      }
      runLocalReorder()
    }

    if (editMode) {
      applyOptimisticReorder()
      return
    }

    const snapshot = plan
    applyOptimisticReorder()
    setQuickAdjusting(true)
    try {
      const res = await adjustTripPlan(planId, {
        plan: snapshot,
        action: 'reorder_day_attractions',
        day_index: dayIdx,
        order_indices: orderIndices,
        budget: targetBudget ?? undefined,
      })
      handleApplied(res)
      toast.success(res.message || '已更新顺序并重算站间通勤')
    } catch (err: any) {
      restorePlan(snapshot)
      toast.error(err?.message || '重排同步失败，已恢复原顺序')
    } finally {
      setQuickAdjusting(false)
    }
  }

  const handleBack = () => {
    if (editMode && isDirty) {
      setLeaveConfirmOpen(true)
      return
    }
    navigate('/')
  }

  if (!loaded) {
    return (
      <div className="min-h-screen bg-bg">
        <NavBar />
        <ResultPageSkeleton />
      </div>
    )
  }

  if (!plan) {
    return (
      <div className="min-h-screen bg-bg pb-24 md:pb-14">
        <NavBar />
        <div className="mx-auto flex min-h-[68vh] max-w-md flex-col items-center justify-center gap-3.5 px-6 text-center">
          <span className="flex h-16 w-16 items-center justify-center rounded-full bg-surface-soft text-ink-muted">
            <Compass className="h-8 w-8" strokeWidth={1.6} />
          </span>
          <p className="text-2xl font-bold text-ink">暂无行程数据</p>
          <p className="text-md text-ink-secondary">
            请先在规划工作台生成一份行程，或从「最近规划 / 我的行程」打开历史记录。
          </p>
          <Button size="lg" onClick={() => navigate('/')} className="rounded-pill px-6">
            <Sparkles className="h-4 w-4" />
            去规划新行程
          </Button>
        </div>
      </div>
    )
  }

  const reviewScore = review?.score ?? null
  const reviewDelta = review && previousReview ? review.score - previousReview.score : 0

  const handleShowReview = () => {
    setReviewOpen((open) => !open)
    window.setTimeout(() => {
      reviewCardRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
    }, 60)
  }

  return (
    <div className="min-h-screen bg-bg pb-24 md:pb-16">
      <NavBar scrolledTitle={plan.title || (plan.cities?.length ? plan.cities.join(' · ') : plan.city)} />

      <TripStickyBar
        plan={plan}
        targetBudget={targetBudget}
        planModeLabel={planModeLabel}
        strategyUsed={strategyUsed}
        editMode={editMode}
        isDirty={isDirty}
        adjusting={adjusting}
        savedToCloud={Boolean(dbTripId)}
        reviewScore={reviewScore}
        scoreDelta={reviewDelta}
        reviewOpen={reviewOpen}
        onShowReview={review ? handleShowReview : undefined}
        onBack={handleBack}
        onStartEdit={enterEditMode}
        onSave={handleSaveEdit}
        onCancel={cancelEditMode}
        onExport={exportJson}
        onExportMarkdown={() => {
          exportMarkdown()
          toast.success('已导出 Markdown 攻略清单')
        }}
        onCopyMarkdown={async () => {
          const ok = await copyMarkdown()
          if (ok) toast.success('已复制行程攻略到剪贴板，可直接发送给同行伙伴')
          else toast.error('剪贴板复制失败，请使用「导出攻略 (.md)」')
        }}
        onShowBudget={() => {
          setRightTab('budget')
          if (typeof window !== 'undefined' && window.innerWidth < 1024) {
            asidePanelRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' })
          }
        }}
        onBook={() => setBookingOpen(true)}
        onSaveToCloud={handleSaveToCloud}
        savingCloud={savingCloud}
      />

      {/* 按需展开五维评估面板：平时零首屏占位 */}
      {review && !editMode && reviewOpen && (
        <div ref={reviewCardRef} className="scroll-mt-[120px]">
          <QualityReviewCard
            review={review}
            previousReview={previousReview}
            expanded={true}
            onToggleExpanded={() => setReviewOpen(false)}
            onOpenReact={() => setRightTab('react')}
            onOptimizeAll={handleOptimizeAll}
            onOptimizeIssue={handleOptimizeIssue}
          />
        </div>
      )}

      <main className="mx-auto grid max-w-[1320px] gap-6 px-4 pt-5 sm:px-6 lg:grid-cols-[minmax(0,1.32fr)_minmax(390px,1fr)] lg:gap-7">
        <section className="min-w-0">
          {(plan.user_notes || (plan.requirement_highlights && plan.requirement_highlights.length > 0)) && (
            <div className="mb-4 rounded-[18px] border border-apple-orange/20 bg-[var(--apple-orange-soft)] px-4 py-3">
              <div className="flex flex-wrap items-center gap-2">
                <span className="inline-flex items-center gap-1 text-[12px] font-semibold text-[var(--apple-warning-text)]">
                  <Sparkles className="h-3.5 w-3.5" />
                  你的补充要求
                </span>
                {plan.user_notes && (
                  <span className="text-[12px] text-ink-secondary">“{plan.user_notes}”</span>
                )}
              </div>
              {plan.requirement_highlights && plan.requirement_highlights.length > 0 && (
                <div className="mt-2 flex flex-wrap gap-1.5">
                  {plan.requirement_highlights.map((h) =>
                    h.matched && h.day_index != null && h.card_id ? (
                      <button
                        key={h.text}
                        type="button"
                        onClick={() => jumpToCard(h.day_index!, h.card_id!)}
                        title={`已安排在第 ${h.day_index + 1} 天「${h.target_name}」，点击定位`}
                        className="apple-press inline-flex items-center gap-1 rounded-pill bg-surface px-2.5 py-0.5 text-[12px] font-semibold text-[var(--apple-success-text)] shadow-sm"
                      >
                        <CheckCircle2 className="h-3 w-3" />
                        {h.text}
                        <span className="text-[11px] text-ink-muted">· Day {h.day_index + 1}</span>
                      </button>
                    ) : (
                      <button
                        key={h.text}
                        type="button"
                        onClick={() =>
                          triggerReactOptimization(
                            `请帮我把用户的补充要求「${h.text}」顺路安排进当前行程（先查天气、高德真实地点与路网再替换/补入）。`,
                            true
                          )
                        }
                        title="暂未直接命中行程卡片，点击让 AI 动态规划自动补入"
                        className="apple-press inline-flex items-center gap-1 rounded-pill bg-surface/85 px-2.5 py-0.5 text-[12px] font-semibold text-[var(--apple-warning-text)] shadow-sm"
                      >
                        {h.text}
                        <span className="text-[11px] underline">去补入</span>
                      </button>
                    )
                  )}
                </div>
              )}
            </div>
          )}

          <DayPills plan={plan} activeIndex={activeDayIndex} onSelect={setActiveDayIndex} />

          {currentDay && (
            <AnimatePresence mode="wait">
              <motion.div
                key={`day-${activeDayIndex}`}
                initial={{ opacity: 0, y: 6 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, y: -4 }}
                transition={{ duration: 0.2, ease: [0.25, 0.1, 0.25, 1] }}
                className="mt-4 space-y-4"
              >
                <DaySummaryCard
                  day={currentDay}
                  dayIndex={activeDayIndex}
                  weather={weatherObjectForDay(plan, activeDayIndex)}
                  highlighted={highlightedCardId === `card-day-${activeDayIndex}-summary`}
                  editMode={editMode}
                  canSwapNextDay={activeDayIndex < plan.days.length - 1}
                  adjusting={adjusting || quickAdjusting}
                  onSwapNextDay={handleSwapNextDay}
                  onOptimizeRoute={handleOptimizeDayRoute}
                />

                <TripTimeline
                  day={currentDay}
                  dayIndex={activeDayIndex}
                  city={dayCity}
                  editMode={editMode}
                  adjusting={adjusting || quickAdjusting}
                  highlightedCardId={highlightedCardId}
                  mapHoveredCardId={mapHoveredCardId}
                  matchedRequirementsByCardId={matchedRequirementsByCardId}
                  onFocus={focusOnMap}
                  onHoverCard={handleHoverCard}
                  onMove={moveAttraction}
                  onRemove={removeAttraction}
                  onReplaceHotel={handleReplaceHotel}
                  onSwapSimilar={handleSwapSimilarPoi}
                  onInsertSpot={handleInsertSpot}
                  onSwapMeal={handleSwapMeal}
                  onReorderDay={handleReorderDay}
                  onUpdateAttractionTime={handleUpdateAttractionTime}
                  onUpdateMealTime={handleUpdateMealTime}
                  onUpdateHotelReturnTime={handleUpdateHotelReturnTime}
                />

                {plan.overall_suggestions && (
                  <div className="apple-group border-primary/15 bg-primary-soft/60 px-5 py-4">
                    <p className="flex items-center gap-1.5 text-[13px] font-semibold text-primary">
                      <Lightbulb className="h-4 w-4" strokeWidth={2} />
                      行程贴士
                    </p>
                    <p className="mt-1.5 text-[13px] leading-relaxed text-ink-secondary">
                      {plan.overall_suggestions}
                    </p>
                  </div>
                )}

                {plan.sources && plan.sources.length > 0 && (
                  <div className="apple-group px-5 py-3.5">
                    <button
                      type="button"
                      onClick={() => setSourcesOpen((open) => !open)}
                      aria-expanded={sourcesOpen}
                      className="flex w-full items-center gap-2 text-left text-[13px] font-semibold text-ink-secondary"
                    >
                      <Link2 className="h-4 w-4 text-primary" strokeWidth={2} />
                      参考来源
                      <span className="text-ink-muted">· {plan.sources.length}</span>
                      <span className="ml-auto text-ink-muted">
                        {sourcesOpen ? <ChevronDown className="h-4 w-4" /> : <ChevronRight className="h-4 w-4" />}
                      </span>
                    </button>
                    {sourcesOpen && (
                      <ul className="mt-3 space-y-1.5 border-t border-line pt-3 text-[12px] leading-relaxed text-ink-muted">
                        {plan.sources.map((source, index) => (
                          <li key={`${source.type}-${index}`}>
                            <span className="font-semibold text-ink-secondary">{source.label}：</span>
                            {source.detail}
                          </li>
                        ))}
                      </ul>
                    )}
                  </div>
                )}
              </motion.div>
            </AnimatePresence>
          )}
        </section>

        {/* 右侧吸顶联动工作区 */}
        <aside ref={asidePanelRef} className="scroll-mt-[116px] lg:sticky lg:top-[108px] lg:max-h-[calc(100vh-124px)]">
          <div className="apple-glass-card overflow-hidden">
            <div className="border-b border-line p-2.5">
              <div
                role="tablist"
                aria-label="右侧工作区切换"
                className="flex gap-1 rounded-[14px] bg-surface-soft/90 p-1"
              >
                {[
                  { value: 'map' as const, label: '地图路线', Icon: MapIcon },
                  { value: 'budget' as const, label: '预算明细', Icon: Wallet },
                  { value: 'react' as const, label: 'AI 动态调整', Icon: Sparkles },
                ].map(({ value, label, Icon }) => {
                  const active = rightTab === value
                  return (
                    <button
                      key={value}
                      type="button"
                      role="tab"
                      aria-selected={active}
                      onClick={() => setRightTab(value)}
                      className={cn(
                        'relative inline-flex flex-1 items-center justify-center gap-1.5 rounded-[10px] px-2.5 py-2 text-[13px] font-semibold transition-colors',
                        active ? 'text-ink' : 'text-ink-secondary hover:text-ink'
                      )}
                    >
                      {active && (
                        <motion.span
                          layoutId="result-right-tab"
                          transition={{ type: 'spring', stiffness: 460, damping: 35, mass: 0.78 }}
                          className="absolute inset-0 rounded-[10px] bg-surface shadow-[0_1px_3px_rgba(0,0,0,0.08)] dark:bg-surface-elevated"
                        />
                      )}
                      <Icon
                        className={cn('relative z-10 h-3.5 w-3.5', active ? 'text-primary' : 'text-ink-muted')}
                        strokeWidth={2}
                      />
                      <span className="relative z-10">{label}</span>
                    </button>
                  )
                })}
              </div>
            </div>

            <div className="max-h-[calc(100vh-196px)] overflow-y-auto p-4">
              <div className={rightTab === 'map' ? 'block' : 'hidden'}>
                <MapPanel
                  containerRef={mapContainerRef}
                  mode={map.mode}
                  onModeChange={map.setMode}
                  segments={map.segments}
                  selectedSegmentIndex={map.selectedSegmentIndex}
                  onSelectSegment={map.selectSegment}
                  onFitAll={map.fitAll}
                  onResize={map.resize}
                  onHoverSegmentCard={(cardId) => {
                    setMapHoveredCardId(cardId)
                    map.highlightMarker(cardId)
                  }}
                  expanded={mapExpanded}
                  onExpandedChange={setMapExpanded}
                  error={map.error}
                  city={dayCity}
                  dayLabel={`Day ${activeDayIndex + 1}`}
                />
              </div>

              <div className={rightTab === 'budget' ? 'block' : 'hidden'}>
                <BudgetPanel plan={plan} onJump={jumpToCard} />
              </div>

              <div className={rightTab === 'react' ? 'block' : 'hidden'}>
                <ReactReplanPanel
                  planId={planId}
                  plan={plan}
                  targetBudget={targetBudget}
                  pendingTask={pendingReactTask}
                  onPendingTaskConsumed={() => setPendingReactTask(null)}
                  onApplied={handleApplied}
                />
              </div>
            </div>
          </div>
        </aside>
      </main>

      <AlternativePickerModal
        open={altModalOpen}
        onOpenChange={setAltModalOpen}
        plan={plan}
        target={altTarget}
        submitting={quickAdjusting}
        onConfirm={handleConfirmAlternative}
      />

      <InsertSpotModal
        open={insertModalOpen}
        onOpenChange={setInsertModalOpen}
        city={
          (insertTarget ? plan.days?.[insertTarget.dayIndex]?.city : '') || plan.city || ''
        }
        target={insertTarget}
        totalSpots={
          (insertTarget ? plan.days?.[insertTarget.dayIndex]?.attractions?.length : 0) ?? 0
        }
        existingNames={
          (insertTarget
            ? plan.days?.[insertTarget.dayIndex]?.attractions?.map((a) => a.name)
            : []) ?? []
        }
        submitting={quickAdjusting}
        onConfirm={handleConfirmInsert}
      />

      <TripBookingModal
        open={bookingOpen}
        onOpenChange={setBookingOpen}
        tripPlanId={dbTripId}
        plan={plan}
        targetBudget={targetBudget}
      />

      <ConfirmDialog
        open={leaveConfirmOpen}
        onOpenChange={setLeaveConfirmOpen}
        title="放弃未保存的行程修改？"
        description="您当前处于行程编辑模式且有未保存的改动，返回工作台将丢弃本次调整。"
        confirmText="放弃修改并返回"
        cancelText="继续编辑"
        tone="warning"
        onConfirm={() => {
          cancelEditMode()
          navigate('/')
        }}
      />
    </div>
  )
}
