import { useCallback, useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import { ArrowRight, FileText, History, SlidersHorizontal, Sparkles } from 'lucide-react'
import { toast } from 'sonner'
import NavBar from '@/components/layout/NavBar'
import ManualTripBuilder from '@/components/plan/ManualTripBuilder'
import TextGuideImporter from '@/components/plan/TextGuideImporter'
import PlanningStageTimeline from '@/components/plan/PlanningStageTimeline'
import PlanForm from '@/components/plan/PlanForm'
import PlanPreviewCard, { type PlanDraftPreview } from '@/components/plan/PlanPreviewCard'
import HistoryList from '@/components/plan/HistoryList'
import { usePlanningJob } from '@/hooks/usePlanningJob'
import { useTripHistory } from '@/hooks/useTripHistory'
import { createPlanningJob } from '@/lib/api'
import { clearAiPlanDraft, peekPendingTransfer, readAiPlanDraft, TRANSFER_EVENT } from '@/lib/drafts'
import { getAuthToken } from '@/lib/http'
import { saveTripPlanApi } from '@/lib/ssmApi'
import {
  persistPlanToSession,
  readCompletedJobId,
  readJobId,
  readStoredPlan,
  readStoredPlanId,
  saveCompletedJobId,
  saveJobId,
} from '@/lib/session'
import type { JobSnapshot, TripForm } from '@/types/planning'
import type { TripPlanResponse } from '@/types/trip'
import { TRIP_PLANNING_MODES } from '@/types/trip'
import { cn } from '@/lib/utils'

const VALID_TABS = ['form', 'manual', 'import'] as const
type WorkspaceTab = (typeof VALID_TABS)[number]

const MODE_TABS: { id: WorkspaceTab; label: string; Icon: typeof Sparkles }[] = [
  { id: 'form', label: 'AI 智能规划', Icon: Sparkles },
  { id: 'manual', label: '手动排程', Icon: SlidersHorizontal },
  { id: 'import', label: '攻略提取', Icon: FileText },
]

const SPRING_TAB = { type: 'spring', stiffness: 440, damping: 34, mass: 0.8 } as const

const resolveTab = (raw: string | null): WorkspaceTab => {
  if (raw && (VALID_TABS as readonly string[]).includes(raw)) return raw as WorkspaceTab
  return 'form'
}

const initialPreviewFromDraft = (): PlanDraftPreview => {
  const draft = readAiPlanDraft()
  const d = new Date()
  d.setDate(d.getDate() + 1)
  return {
    cities: draft?.cities ?? [{ city: '', days: 2 }],
    startDate: draft?.startDate || d.toISOString().slice(0, 10),
    budget: draft?.budget ?? '',
    transportation: draft?.transportation || '公共交通',
    accommodation: draft?.accommodation || '中端舒适',
    preferences: draft?.preferences ?? ['历史文化', '美食'],
    mustSee: draft?.mustSee ?? [],
    freeText: draft?.freeText ?? '',
  }
}

/** 规划工作台：Apple 官网级画报开场 + iOS 分段控制器 + 宽敞桌面双栏工作区。 */
export default function PlanWorkspace() {
  const navigate = useNavigate()
  const [searchParams, setSearchParams] = useSearchParams()
  const [tab, setTab] = useState<WorkspaceTab>(() => resolveTab(searchParams.get('tab')))
  const [preview, setPreview] = useState<PlanDraftPreview>(() => initialPreviewFromDraft())

  useEffect(() => {
    const next = searchParams.get('tab')
    if (next && (VALID_TABS as readonly string[]).includes(next)) {
      setTab(next as WorkspaceTab)
    }
  }, [searchParams])

  const handleTabChange = useCallback(
    (nextTab: string) => {
      const safe = resolveTab(nextTab)
      setTab(safe)
      setSearchParams({ tab: safe }, { replace: true })
    },
    [setSearchParams]
  )

  useEffect(() => {
    const pending = peekPendingTransfer()
    if (pending) {
      handleTabChange(pending.target)
    }
    const onTransfer = (e: Event) => {
      const detail = (e as CustomEvent<{ target?: string }>).detail
      if (detail?.target) handleTabChange(detail.target)
    }
    window.addEventListener(TRANSFER_EVENT, onTransfer)
    return () => window.removeEventListener(TRANSFER_EVENT, onTransfer)
  }, [handleTabChange])

  const [formSubmitting, setFormSubmitting] = useState(false)
  const [submittedBudget, setSubmittedBudget] = useState<number | null>(null)
  const [storedPlan] = useState(() => readStoredPlan())
  const [storedPlanId] = useState(() => readStoredPlanId())
  const { entries, openPlan, record, refresh, remove, clear } = useTripHistory()

  const openResult = (planId: string, mode: string) => {
    navigate(`/result?plan_id=${encodeURIComponent(planId)}&mode=${mode}`)
  }

  const persistSnapshot = (snapshot: JobSnapshot): string | null => {
    if (!snapshot.plan) {
      toast.error('任务完成但没有返回行程，请重试')
      return null
    }
    const review = snapshot.review
    const message = `AI 智能规划${review ? ` · 审核 ${review.score} 分` : ''}`
    const planId = snapshot.plan_id || snapshot.job_id
    const targetBudget =
      submittedBudget !== null && submittedBudget > 0 && submittedBudget < 100000
        ? submittedBudget
        : null
    const repairRounds = snapshot.trace?.filter((entry) => entry.stage === 'REPAIRING').length ?? 0
    const response: TripPlanResponse = {
      success: true,
      message,
      plan_id: planId,
      data: snapshot.plan,
    }
    persistPlanToSession(
      response,
      TRIP_PLANNING_MODES.AUTONOMOUS,
      targetBudget,
      review,
      repairRounds,
      snapshot.strategy_used
    )
    record(response, TRIP_PLANNING_MODES.AUTONOMOUS, targetBudget)
    saveCompletedJobId(snapshot.job_id)
    saveJobId('')
    clearAiPlanDraft()
    if (getAuthToken()) {
      const sourceMode =
        snapshot.strategy_used?.includes('fallback') || snapshot.strategy_used?.includes('rule')
          ? 'RULE_FALLBACK'
          : 'AI_FREE'
      void saveTripPlanApi({
        planUid: planId,
        title: snapshot.plan.title || `${snapshot.plan.city} ${snapshot.plan.days.length} 日行程`,
        targetBudget,
        sourceMode,
        strategyUsed: snapshot.strategy_used || 'ai-free',
        plan: snapshot.plan,
        review: review ?? null,
      }).catch(() => {})
    }
    return planId
  }

  const job = usePlanningJob({
    onCompleted: (snapshot: JobSnapshot) => {
      const planId = persistSnapshot(snapshot)
      if (!planId) return
      toast.success('行程已生成，正在打开结果页')
      openResult(planId, TRIP_PLANNING_MODES.AUTONOMOUS)
    },
    onFailed: (reason) => {
      saveCompletedJobId('')
      toast.error(reason)
    },
  })

  useEffect(() => {
    if (!getAuthToken()) return
    const storedJob = readJobId()
    if (!storedJob || readCompletedJobId() === storedJob) return
    if (job.jobId === storedJob) return
    job.track(storedJob)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const submitForm = async (form: TripForm) => {
    if (!getAuthToken()) {
      toast.info('请先登录后再使用 AI 智能规划')
      navigate('/login', { state: { from: '/' } })
      return
    }
    if (job.jobId && job.running) {
      job.reset()
    }
    setFormSubmitting(true)
    setSubmittedBudget(form.budget)
    try {
      const snapshot = await createPlanningJob({ form })
      saveCompletedJobId('')
      job.track(snapshot.job_id)
    } catch (err: any) {
      toast.error(err?.message || '创建规划任务失败')
    } finally {
      setFormSubmitting(false)
    }
  }

  const handleResetAll = () => {
    job.reset()
    saveCompletedJobId('')
    setSubmittedBudget(null)
  }

  const handleOpenHistory = (planId: string) => {
    if (openPlan(planId)) {
      openResult(planId, 'history')
    } else {
      toast.warning('本地历史中已找不到这份行程，请重新规划')
    }
  }

  return (
    <div className="min-h-screen bg-bg pb-24 md:pb-16">
      <NavBar scrolledTitle="行程规划" />

      {/* Apple 官网级纯白画报开场区 */}
      <section className="apple-hero-canvas border-b border-line">
        <div className="mx-auto max-w-[1160px] px-4 pb-9 pt-10 text-center sm:px-6 md:pb-11 md:pt-14">
          <motion.div
            initial={{ opacity: 0, y: 10 }}
            animate={{ opacity: 1, y: 0 }}
            transition={{ duration: 0.42, ease: [0.25, 0.1, 0.25, 1] }}
            className="mx-auto max-w-[680px]"
          >
            <span className="inline-flex items-center gap-1.5 rounded-pill border border-primary/15 bg-primary-soft px-3 py-1 text-[12px] font-semibold tracking-[-0.01em] text-primary">
              <Sparkles className="h-3 w-3" strokeWidth={2.2} />
              织途 · 智能行程工作台
            </span>

            <h1 className="mt-4 text-[34px] font-bold leading-[1.12] tracking-[-0.035em] text-ink sm:text-[44px]">
              把灵感，织成
              <span className="bg-gradient-to-r from-[#007AFF] to-[#32ADE6] bg-clip-text text-transparent">
                顺路好行程
              </span>
              。
            </h1>

            <p className="mt-3.5 text-[15px] leading-[1.6] text-ink-secondary sm:text-[17px]">
              一键 AI 智能编排高评分景点、顺路动线与实时预算，也支持零 AI 手动排程与攻略提取。
            </p>
          </motion.div>

          {/* 居中 iOS 原生感分段切换器 */}
          <motion.div
            initial={{ opacity: 0, y: 12 }}
            animate={{ opacity: 1, y: 0 }}
            transition={{ duration: 0.45, delay: 0.06, ease: [0.25, 0.1, 0.25, 1] }}
            className="mt-7 flex flex-col items-center gap-4"
          >
            <div
              role="tablist"
              aria-label="规划模式切换"
              className="inline-flex items-center gap-1 rounded-[16px] border border-line bg-surface-soft/90 p-1 shadow-[inset_0_1px_2px_rgba(0,0,0,0.04)]"
            >
              {MODE_TABS.map(({ id, label, Icon }) => {
                const active = tab === id
                return (
                  <button
                    key={id}
                    type="button"
                    role="tab"
                    aria-selected={active}
                    onClick={() => handleTabChange(id)}
                    className={cn(
                      'relative inline-flex items-center gap-1.5 rounded-[12px] px-4 py-2 text-[13px] font-semibold tracking-[-0.01em] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40 sm:px-5 sm:text-[14px]',
                      active ? 'text-ink' : 'text-ink-secondary hover:text-ink'
                    )}
                  >
                    {active && (
                      <motion.span
                        layoutId="workspace-mode-pill"
                        transition={SPRING_TAB}
                        className="absolute inset-0 rounded-[12px] bg-surface shadow-[0_1px_3px_rgba(0,0,0,0.08),0_4px_12px_rgba(0,0,0,0.05)] dark:bg-surface-elevated"
                      />
                    )}
                    <Icon
                      className={cn('relative z-10 h-4 w-4', active ? 'text-primary' : 'text-ink-muted')}
                      strokeWidth={2}
                    />
                    <span className="relative z-10">{label}</span>
                  </button>
                )
              })}
            </div>

            {/* 上次行程快捷恢复药丸 */}
            {storedPlan && (
              <button
                type="button"
                onClick={() => openResult(storedPlanId, 'history')}
                className="apple-press group inline-flex items-center gap-2 rounded-pill border border-line bg-surface/90 px-4 py-1.5 text-[12px] text-ink-secondary shadow-sm transition-colors hover:border-primary/35 hover:text-ink"
              >
                <History className="h-3.5 w-3.5 text-primary" strokeWidth={2} />
                <span>
                  上次生成：
                  <strong className="font-semibold text-ink">
                    {storedPlan.cities?.length ? storedPlan.cities.join(' · ') : storedPlan.city}
                  </strong>
                  <span className="mx-1.5 text-ink-muted">·</span>
                  <span className="tabular-nums">{storedPlan.days.length} 天</span>
                </span>
                <span className="inline-flex items-center gap-0.5 font-semibold text-primary">
                  继续查看
                  <ArrowRight className="h-3 w-3 transition-transform duration-200 group-hover:translate-x-0.5" />
                </span>
              </button>
            )}
          </motion.div>
        </div>
      </section>

      {/* 主工作区内容 */}
      <main className="mx-auto max-w-[1160px] px-4 pt-8 sm:px-6 md:pt-10">
        <AnimatePresence mode="wait">
          {tab === 'form' && (
            <motion.div
              key="tab-form"
              initial={{ opacity: 0, y: 8 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.24, ease: [0.25, 0.1, 0.25, 1] }}
              className="grid items-start gap-7 lg:grid-cols-[minmax(0,1fr)_396px] lg:gap-8"
            >
              <PlanForm
                submitting={formSubmitting}
                running={job.running}
                onSubmit={submitForm}
                onReset={handleResetAll}
                onPreviewChange={setPreview}
              />

              <aside className="space-y-3.5 lg:sticky lg:top-[68px]">
                <AnimatePresence mode="wait">
                  {job.running || job.snapshot ? (
                    <motion.div
                      key="progress"
                      initial={{ opacity: 0, scale: 0.98 }}
                      animate={{ opacity: 1, scale: 1 }}
                      exit={{ opacity: 0, scale: 0.98 }}
                      transition={{ duration: 0.25, ease: [0.25, 0.1, 0.25, 1] }}
                    >
                      <PlanningStageTimeline
                        stage={job.stage}
                        progress={job.progress}
                        message={job.message}
                        running={job.running}
                        error={job.error}
                        trace={job.snapshot?.trace}
                        events={job.events}
                        transportMode={job.transportMode}
                        onCancel={() => {
                          handleResetAll()
                          toast.info('已取消本次行程生成')
                        }}
                      />
                    </motion.div>
                  ) : (
                    <motion.div
                      key="preview"
                      initial={{ opacity: 0, scale: 0.98 }}
                      animate={{ opacity: 1, scale: 1 }}
                      exit={{ opacity: 0, scale: 0.98 }}
                      transition={{ duration: 0.25, ease: [0.25, 0.1, 0.25, 1] }}
                    >
                      <PlanPreviewCard preview={preview} />
                    </motion.div>
                  )}
                </AnimatePresence>

                {job.error && !job.running && (
                  <div className="rounded-[18px] border border-apple-red/20 bg-[var(--apple-red-soft)] px-4 py-3 text-[13px] font-medium text-[var(--apple-danger-text)]">
                    {job.error}
                  </div>
                )}
              </aside>
            </motion.div>
          )}

          {tab === 'manual' && (
            <motion.div
              key="tab-manual"
              initial={{ opacity: 0, y: 8 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.24, ease: [0.25, 0.1, 0.25, 1] }}
            >
              <ManualTripBuilder />
            </motion.div>
          )}

          {tab === 'import' && (
            <motion.div
              key="tab-import"
              initial={{ opacity: 0, y: 8 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.24, ease: [0.25, 0.1, 0.25, 1] }}
            >
              <TextGuideImporter
                onPlanJobCreated={(jobId) => {
                  saveCompletedJobId('')
                  job.track(jobId)
                  handleTabChange('form')
                }}
              />
            </motion.div>
          )}
        </AnimatePresence>

        <HistoryList
          entries={entries}
          onOpen={handleOpenHistory}
          onRefresh={refresh}
          onRemove={remove}
          onClear={clear}
        />
      </main>
    </div>
  )
}
