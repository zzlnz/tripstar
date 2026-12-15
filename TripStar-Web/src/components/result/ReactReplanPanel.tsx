import { useCallback, useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Badge, Textarea } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { adjustTripPlan } from '@/lib/api'
import { runReactAdjustApi } from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import type { ReactAdjustResponse } from '@/types/ssm'
import type { AiAdjustOp, TripPlan, TripPlanResponse } from '@/types/trip'

export interface PendingReactTask {
  id: number
  prompt: string
  autoRun?: boolean
}

interface ReactReplanPanelProps {
  planId: string
  plan: TripPlan
  targetBudget?: number | null
  pendingTask?: PendingReactTask | null
  onPendingTaskConsumed?: () => void
  onApplied: (response: TripPlanResponse) => void
}

const DEMO_PROMPTS = [
  {
    icon: 'ri-rainy-line',
    label: '雨天/避寒改室内 + 查余票',
    text: '先查一下当地天气，无论是否降雨我第 2 天都想避寒防雨，请直接帮我把第 2 天的户外景点替换成当地有余票的室内博物馆，并核对换完后路线通勤时间和预算。',
  },
  {
    icon: 'ri-wallet-3-line',
    label: '压低预算换酒店',
    text: '当前住宿花费偏高，帮我查本地库里更实惠且有余房的酒店替换一下，算清楚总共能省多少钱。',
  },
  {
    icon: 'ri-route-line',
    label: '核对天气与余票优化节奏',
    text: '请结合实时天气、本地门票余量和高德路网耗时，检查当前行程有没有不顺路或容易踩坑的地方，并给出具体替换方案。',
  },
]

const DIM_LABELS: Array<{ key: string; label: string }> = [
  { key: 'feasibility', label: '可行性' },
  { key: 'reasonableness', label: '合理性' },
  { key: 'time_fit', label: '时间匹配' },
  { key: 'budget_fit', label: '预算匹配' },
  { key: 'adaptation', label: '适配性' },
]

const formatOpLabel = (op: AiAdjustOp, plan: TripPlan): string => {
  const dayIdx = op.day_index ?? 0
  const day = plan.days?.[dayIdx]
  const dayTitle = `第 ${dayIdx + 1} 天`
  const city = day?.city || plan.city || '当前城市'
  switch (op.type) {
    case 'remove_attraction': {
      const targetName =
        op.item_index != null ? day?.attractions?.[op.item_index]?.name : undefined
      return `移除 ${dayTitle}${targetName ? `「${targetName}」` : `第 ${(op.item_index ?? 0) + 1} 个景点`}`
    }
    case 'add_attraction':
      return `在 ${dayTitle}加入景点「${op.keyword || ''}」`
    case 'move_attraction': {
      const targetName =
        op.item_index != null ? day?.attractions?.[op.item_index]?.name : undefined
      const toDay = (op.target_day_index ?? 0) + 1
      return `将 ${dayTitle}${targetName ? `「${targetName}」` : '景点'}移至第 ${toDay} 天`
    }
    case 'swap_days':
      return `对调 ${dayTitle} 与第 ${(op.target_day_index ?? 0) + 1} 天的日程`
    case 'replace_hotel':
      return `将 ${dayTitle}酒店更换为「${op.keyword || ''}」`
    case 'replace_city_hotel':
      return `将 ${city} 全部入住日酒店统一更换为「${op.keyword || ''}」`
    case 'optimize_day_route':
      return `顺路重排 ${dayTitle}动线，减少折返通勤`
    default:
      return `[${op.type}] ${dayTitle}${op.keyword ? ` → ${op.keyword}` : ''}`
  }
}

export default function ReactReplanPanel({
  planId,
  plan,
  targetBudget,
  pendingTask,
  onPendingTaskConsumed,
  onApplied,
}: ReactReplanPanelProps) {
  const [instruction, setInstruction] = useState(DEMO_PROMPTS[0].text)
  const [running, setRunning] = useState(false)
  const [elapsedSec, setElapsedSec] = useState(0)
  const [applying, setApplying] = useState(false)
  const [applied, setApplied] = useState(false)
  const [stepsExpanded, setStepsExpanded] = useState(false)
  const [result, setResult] = useState<ReactAdjustResponse | null>(null)
  const [undoPlan, setUndoPlan] = useState<TripPlan | null>(null)
  const abortRef = useRef<AbortController | null>(null)

  useEffect(() => {
    setApplied(false)
    setResult(null)
    setUndoPlan(null)
  }, [planId])

  useEffect(() => {
    if (!running) {
      setElapsedSec(0)
      return
    }
    setElapsedSec(0)
    const timer = window.setInterval(() => {
      setElapsedSec((s) => s + 1)
    }, 1000)
    return () => window.clearInterval(timer)
  }, [running])

  useEffect(
    () => () => {
      abortRef.current?.abort()
    },
    []
  )

  const handleCancel = () => {
    abortRef.current?.abort()
    abortRef.current = null
    setRunning(false)
  }

  const handleRun = useCallback(
    async (customText?: string) => {
      const text = (customText ?? instruction).trim()
      if (!text) {
        toast.error('请输入动态调整需求')
        return
      }
      abortRef.current?.abort()
      const controller = new AbortController()
      abortRef.current = controller
      setInstruction(text)
      setRunning(true)
      setApplied(false)
      setUndoPlan(null)
      try {
        const res = await runReactAdjustApi(
          {
            planId,
            instruction: text,
            targetBudget: targetBudget ?? null,
            plan,
          },
          { signal: controller.signal }
        )
        setResult(res)
        setStepsExpanded(res.steps.length <= 3)
        const deltaHint =
          res.beforeReview && res.afterReview && typeof res.scoreDelta === 'number' && res.scoreDelta !== 0
            ? `，评分预计 ${res.beforeReview.score} → ${res.afterReview.score}（${res.scoreDelta > 0 ? `+${res.scoreDelta}` : res.scoreDelta} 分）`
            : ''
        toast.success(
          res.ops.length > 0
            ? `ReAct 推理完成（${(res.elapsedMs / 1000).toFixed(1)}s）：已生成 ${res.ops.length} 项调整${deltaHint}，请点击「一键应用」生效`
            : `ReAct 核验完成：调用了 ${res.steps.length} 次工具`
        )
      } catch (err: any) {
        if (err?.message?.includes('已取消')) {
          toast.info('已取消本次 ReAct 动态规划')
        } else {
          toast.error(err?.message || 'ReAct 动态规划执行失败')
        }
      } finally {
        if (abortRef.current === controller) {
          abortRef.current = null
        }
        setRunning(false)
      }
    },
    [instruction, plan, planId, targetBudget]
  )

  useEffect(() => {
    if (!pendingTask?.id) return
    setInstruction(pendingTask.prompt)
    if (pendingTask.autoRun) {
      void handleRun(pendingTask.prompt)
    }
    onPendingTaskConsumed?.()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pendingTask?.id])

  const handleApplyOps = async () => {
    if (!result || !result.ops || result.ops.length === 0) return
    setApplying(true)
    const snapshotBefore = plan
    try {
      const response = await adjustTripPlan(planId, {
        plan,
        action: 'apply_ops',
        ops: result.ops,
        budget: targetBudget ?? undefined,
      })
      const mergedResponse: TripPlanResponse = {
        ...response,
        review: response.review ?? result.afterReview ?? null,
      }
      setUndoPlan(snapshotBefore)
      onApplied(mergedResponse)
      setApplied(true)
      const finalScore = mergedResponse.review?.score
      const prevScore = result.beforeReview?.score
      if (finalScore != null && prevScore != null && finalScore !== prevScore) {
        const delta = finalScore - prevScore
        toast.success(`已应用到左侧行程！评分 ${prevScore} → ${finalScore}（${delta > 0 ? `+${delta}` : delta} 分）`)
      } else {
        toast.success('已应用到左侧行程并重算路线与预算！')
      }
    } catch (err: any) {
      toast.error(err?.message || '应用调整失败')
    } finally {
      setApplying(false)
    }
  }

  const handleUndoApplied = async () => {
    if (!undoPlan) return
    setApplying(true)
    try {
      const response = await adjustTripPlan(planId, {
        plan: undoPlan,
        action: 'update_plan',
        budget: targetBudget ?? undefined,
      })
      onApplied(response)
      setApplied(false)
      setUndoPlan(null)
      toast.info('已撤销本次 ReAct 调整，恢复原行程')
    } catch (err: any) {
      toast.error(err?.message || '撤销失败')
    } finally {
      setApplying(false)
    }
  }

  return (
    <div className="space-y-4">
      <div className="rounded-[16px] bg-gradient-to-br from-primary/15 via-primary/5 to-surface-soft/40 p-4">
        <div className="flex items-center gap-2">
          <span className="flex h-7 w-7 items-center justify-center rounded-[9px] bg-primary text-white">
            <AppIcon name="ri-cpu-fill" size="sm" />
          </span>
          <h3 className="text-base font-bold text-ink">AI 动态重规划</h3>
        </div>
        <p className="mt-2 text-xs leading-relaxed text-ink-secondary">
          根据突发需求自动核查<strong className="text-ink">实时天气</strong>、
          <strong className="text-ink">门票与酒店库存</strong>及
          <strong className="text-ink">真实路网耗时</strong>，给出可执行调整方案。
        </p>

        <div className="mt-3 flex flex-wrap gap-1.5">
          {DEMO_PROMPTS.map(({ icon, label, text }) => (
            <button
              key={label}
              type="button"
              onClick={() => handleRun(text)}
              disabled={running}
              className="apple-press inline-flex items-center gap-1 rounded-pill bg-surface px-3 py-1 text-xs font-semibold text-ink-secondary shadow-sm hover:text-primary disabled:opacity-50"
            >
              <AppIcon name={icon} size="xs" className="text-primary" />
              {label}
            </button>
          ))}
        </div>

        <div className="mt-3 space-y-2.5">
          <Textarea
            value={instruction}
            onChange={(e) => setInstruction(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && (e.metaKey || e.ctrlKey) && !e.nativeEvent.isComposing) {
                e.preventDefault()
                handleRun()
              }
            }}
            placeholder="输入你的动态变更诉求（例如：第2天下雨改室内、换便宜点还有房的酒店）…"
            className="min-h-[76px] bg-surface text-sm"
          />
          <div className="flex items-center justify-between gap-2">
            <span className="text-[11px] text-ink-muted">⌘ / Ctrl + Enter 快速运行</span>
            <div className="flex items-center gap-1.5">
              {running && (
                <Button size="sm" variant="ghost" onClick={handleCancel}>
                  <AppIcon name="ri-close-circle-line" size="xs" />
                  取消
                </Button>
              )}
              <Button size="sm" disabled={running} onClick={() => handleRun()}>
                <AppIcon name={running ? 'ri-loader-4-line' : 'ri-sparkling-2-fill'} size="xs" spin={running} />
                {running ? `思考与调用工具中 (${elapsedSec}s)…` : '运行 AI 动态规划'}
              </Button>
            </div>
          </div>
        </div>
      </div>

      {result && (
        <div className="apple-group space-y-3.5 p-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-1.5 text-sm font-bold text-ink">
              <AppIcon name="ri-robot-2-fill" size="md" className="text-primary" />
              <span>优化结论与可执行调整</span>
            </div>
            <div className="flex items-center gap-1.5">
              <Badge tone={result.usedReact ? 'success' : 'warning'}>
                {result.usedReact ? 'ReAct 实时推理' : '确定性规则兜底'}
              </Badge>
              <Badge tone="neutral" className="tabular-nums">
                {result.steps.length} 次工具 · {(result.elapsedMs / 1000).toFixed(1)}s
              </Badge>
            </div>
          </div>

          {result.ops && result.ops.length > 0 ? (
            <div className="space-y-2.5 rounded-[14px] bg-[var(--apple-green-soft)] p-3.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs font-bold text-[var(--apple-success-text)]">
                  已生成 {result.ops.length} 项可执行调整（点击立即更新左侧行程）：
                </span>
                {result.estimatedBudgetBefore > 0 && result.estimatedBudgetAfter > 0 && (
                  <span className="inline-flex items-center gap-1 rounded-pill bg-surface px-2.5 py-0.5 text-[11px] font-semibold text-ink tabular-nums">
                    <AppIcon name="ri-ticket-2-line" size="xs" className="text-primary" />
                    ¥{result.estimatedBudgetBefore} → <span className="text-primary">¥{result.estimatedBudgetAfter}</span>
                  </span>
                )}
              </div>
              <ul className="space-y-1 text-xs text-ink">
                {result.ops.map((op, i) => (
                  <li key={i}>• {formatOpLabel(op, plan)}</li>
                ))}
              </ul>
              <div className="flex flex-wrap items-center gap-2 pt-1">
                <Button size="sm" variant="primary" disabled={applying || applied} onClick={handleApplyOps}>
                  <AppIcon name="ri-checkbox-circle-line" size="xs" />
                  {applied ? '已应用到当前行程' : applying ? '正在应用并重算路线…' : '一键应用到当前行程'}
                </Button>
                {applied && undoPlan && (
                  <Button size="sm" variant="secondary" disabled={applying} onClick={handleUndoApplied}>
                    <AppIcon name="ri-arrow-go-back-line" size="xs" />
                    撤销本次调整
                  </Button>
                )}
              </div>
            </div>
          ) : (
            <div className="rounded-[12px] bg-[var(--apple-orange-soft)] px-3.5 py-2.5 text-xs text-[var(--apple-warning-text)]">
              本次核验未生成需修改的操作（可能当前安排已较合理，或暂未匹配到更优替代；可补充更具体的目标）。
            </div>
          )}

          <div className="rounded-[12px] bg-surface-soft/55 p-3 text-sm">
            <div className="font-bold text-ink">{result.summary}</div>
            {result.reasoning && <p className="mt-1 text-xs leading-relaxed text-ink-secondary">{result.reasoning}</p>}
          </div>

          {result.beforeReview && result.afterReview && (
            <div
              role="status"
              aria-live="polite"
              className={cn(
                'rounded-[14px] p-3.5',
                result.afterReview.score >= result.beforeReview.score
                  ? 'bg-[var(--apple-green-soft)]'
                  : 'bg-[var(--apple-orange-soft)]'
              )}
            >
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="inline-flex items-center gap-1.5 text-xs font-bold text-ink">
                  <AppIcon name="ri-line-chart-line" size="sm" className="text-[var(--apple-success-text)]" />
                  五维质量评分预演
                </span>
                <span className="text-sm font-bold tabular-nums text-[var(--apple-success-text)]">
                  {result.beforeReview.score} 分 → {result.afterReview.score} 分
                  <span className="ml-1">
                    （{result.afterReview.score - result.beforeReview.score >= 0 ? '+' : ''}
                    {result.afterReview.score - result.beforeReview.score} 分）
                  </span>
                </span>
              </div>
              <div className="mt-2 flex flex-wrap gap-1.5">
                {DIM_LABELS.map((dim) => {
                  const beforeVal = result.beforeReview?.dimensions?.[dim.key] ?? 0
                  const afterVal = result.afterReview?.dimensions?.[dim.key] ?? 0
                  const diff = afterVal - beforeVal
                  if (diff === 0) return null
                  return (
                    <span
                      key={dim.key}
                      className={cn(
                        'rounded-pill bg-surface px-2.5 py-0.5 text-[11px] font-bold tabular-nums',
                        diff > 0 ? 'text-[var(--apple-success-text)]' : 'text-[var(--apple-warning-text)]'
                      )}
                    >
                      {dim.label} {beforeVal}→{afterVal} ({diff > 0 ? `+${diff}` : diff})
                    </span>
                  )
                })}
              </div>
            </div>
          )}

          {result.steps.length > 0 && (
            <div className="rounded-[12px] bg-surface-soft/55 p-3">
              <button
                type="button"
                onClick={() => setStepsExpanded((v) => !v)}
                className="flex w-full items-center justify-between text-xs font-bold text-ink-secondary"
              >
                <span className="inline-flex items-center gap-1.5">
                  <AppIcon name="ri-tools-line" size="xs" className="text-primary" />
                  工具调用轨迹（{result.steps.length} 步）
                </span>
                <AppIcon name={stepsExpanded ? 'ri-arrow-down-s-line' : 'ri-arrow-right-s-line'} size="sm" />
              </button>
              {stepsExpanded && (
                <ol className="mt-2.5 space-y-2 border-l-2 border-primary/35 pl-3.5">
                  {result.steps.map((s) => (
                    <li key={s.step} className="rounded-[10px] bg-surface p-2.5 text-xs shadow-sm">
                      <div className="flex items-center justify-between gap-2 font-semibold text-ink">
                        <span className="inline-flex items-center gap-1.5">
                          <AppIcon name="ri-tools-line" size="xs" className="text-primary" />
                          Step {s.step} · {s.toolLabel}
                          <code className="rounded bg-surface-soft px-1.5 py-0.5 text-[10px] font-normal text-ink-muted">
                            {s.toolName}
                          </code>
                        </span>
                        <span className="text-[11px] text-ink-muted tabular-nums">{s.elapsedMs}ms</span>
                      </div>
                      <div className="mt-1 text-ink-muted">入参：{s.inputSummary}</div>
                      <div className="mt-0.5 text-ink-secondary">观察：{s.outputSummary}</div>
                    </li>
                  ))}
                </ol>
              )}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
