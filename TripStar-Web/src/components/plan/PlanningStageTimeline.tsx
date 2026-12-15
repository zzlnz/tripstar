import { motion } from 'framer-motion'
import { AlertCircle, Check, CheckCircle2, Loader2, XCircle } from 'lucide-react'
import type { PlanningTransportMode } from '@/hooks/usePlanningJob'
import {
  PLANNING_STAGE_META,
  type PlanningEvent,
  type PlanningStage,
  type PlanningTraceEntry,
} from '@/types/planning'
import { cn } from '@/lib/utils'

interface PlanningStageTimelineProps {
  stage: PlanningStage
  progress: number
  message: string
  running: boolean
  error?: string
  trace?: PlanningTraceEntry[]
  events?: PlanningEvent[]
  transportMode?: PlanningTransportMode
  onCancel?: () => void
}

const MAIN_STAGES = PLANNING_STAGE_META.filter((item) => item.stage !== 'FAILED')

/** 9 阶段灵动岛风格实时进度时间轴：光滑弹簧进度条与 SSE 实时流指示。 */
export default function PlanningStageTimeline({
  stage,
  progress,
  message,
  running,
  error,
  trace,
  events,
  transportMode = 'idle',
  onCancel,
}: PlanningStageTimelineProps) {
  const currentIndex = MAIN_STAGES.findIndex((item) => item.stage === stage)
  const failed = stage === 'FAILED'
  const activeIndex = currentIndex < 0 ? (failed ? MAIN_STAGES.length : 0) : currentIndex
  const safeProgress = Math.max(0, Math.min(100, progress))
  const effectiveTrace: PlanningTraceEntry[] =
    trace && trace.length > 0
      ? trace
      : (events ?? []).map((e) => ({
          stage: e.stage,
          status: e.status,
          message: e.message,
          elapsed_ms: e.elapsed_ms,
        }))

  return (
    <div className="apple-glass-card overflow-hidden p-6">
      <div className="flex items-center justify-between gap-2">
        <div className="flex items-center gap-2.5">
          <span
            className={cn(
              'flex h-8 w-8 items-center justify-center rounded-full',
              failed
                ? 'bg-[var(--apple-red-soft)] text-[var(--apple-danger-text)]'
                : 'bg-primary-soft text-primary'
            )}
          >
            {failed ? (
              <AlertCircle className="h-4 w-4" strokeWidth={2.2} />
            ) : running ? (
              <Loader2 className="h-4 w-4 animate-spin" strokeWidth={2.2} />
            ) : (
              <CheckCircle2 className="h-4 w-4" strokeWidth={2.2} />
            )}
          </span>
          <div>
            <div className="flex items-center gap-2">
              <p className="text-[15px] font-bold tracking-[-0.015em] text-ink">正在编排行程</p>
              {running && transportMode !== 'idle' && (
                <span
                  className={cn(
                    'inline-flex items-center gap-1 rounded-pill px-2 py-0.5 text-[10px] font-semibold',
                    transportMode === 'sse'
                      ? 'bg-[var(--apple-green-soft)] text-[var(--apple-success-text)]'
                      : 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
                  )}
                  title={
                    transportMode === 'sse'
                      ? 'Server-Sent Events 实时流式推送中（支持断线续传与心跳保活）'
                      : 'SSE 通道不可用，已自动切换高频轮询兜底'
                  }
                >
                  <span
                    className={cn(
                      'h-1.5 w-1.5 rounded-full',
                      transportMode === 'sse' ? 'animate-pulse bg-apple-green' : 'bg-apple-orange'
                    )}
                  />
                  {transportMode === 'sse' ? 'SSE 实时流' : '轮询兜底'}
                </span>
              )}
            </div>
          </div>
        </div>

        <div className="flex items-center gap-2">
          {running && onCancel && (
            <button
              type="button"
              onClick={onCancel}
              className="apple-press inline-flex items-center gap-1 rounded-pill bg-surface-soft px-2.5 py-1 text-[11px] font-semibold text-ink-secondary hover:bg-[var(--apple-red-soft)] hover:text-[var(--apple-danger-text)]"
            >
              <XCircle className="h-3.5 w-3.5" />
              取消生成
            </button>
          )}
          <span className="text-[18px] font-bold tracking-tight text-primary tabular-nums">
            {safeProgress}%
          </span>
        </div>
      </div>

      {/* 光滑弹簧进度条 */}
      <div className="mt-4 h-2 overflow-hidden rounded-pill bg-surface-soft">
        <motion.div
          initial={false}
          animate={{ width: `${Math.max(4, safeProgress)}%` }}
          transition={{ type: 'spring', stiffness: 120, damping: 20 }}
          className={cn(
            'h-full rounded-pill',
            failed ? 'bg-apple-red' : 'bg-gradient-to-r from-[#007AFF] to-[#32ADE6]'
          )}
        />
      </div>

      <p
        className={cn(
          'mt-3 text-[13px] leading-relaxed',
          failed ? 'font-medium text-[var(--apple-danger-text)]' : 'text-ink-secondary'
        )}
      >
        {failed ? error || message || '规划失败' : message || '等待开始…'}
      </p>

      <ol className="mt-5 space-y-3">
        {MAIN_STAGES.map((item, index) => {
          const done = !failed && index < activeIndex
          const active = !failed && index === activeIndex && running
          const reached = !failed && index <= activeIndex
          return (
            <li key={item.stage} className="flex items-start gap-3">
              <span
                className={cn(
                  'mt-0.5 flex h-5 w-5 flex-shrink-0 items-center justify-center rounded-full text-[11px] font-bold transition-colors',
                  done && 'bg-apple-green text-white',
                  active && 'bg-primary-soft text-primary ring-2 ring-primary/25',
                  !reached && 'bg-surface-soft text-ink-muted'
                )}
              >
                {done ? (
                  <Check className="h-3 w-3" strokeWidth={2.8} />
                ) : active ? (
                  <Loader2 className="h-3 w-3 animate-spin" strokeWidth={2.6} />
                ) : (
                  index + 1
                )}
              </span>
              <div className="min-w-0">
                <p
                  className={cn(
                    'text-[13px] leading-tight',
                    reached ? 'font-semibold text-ink' : 'text-ink-muted',
                    active && 'text-primary'
                  )}
                >
                  {item.label}
                </p>
                <p className="mt-0.5 truncate text-[11px] text-ink-muted">{item.description}</p>
              </div>
            </li>
          )
        })}
      </ol>

      {effectiveTrace.length > 0 && (
        <details className="mt-5 rounded-[14px] bg-surface-soft/65 px-3.5 py-2.5" open={running}>
          <summary className="cursor-pointer text-[12px] font-semibold text-ink-secondary">
            实时阶段流（{effectiveTrace.length}）
          </summary>
          <ul className="mt-2 space-y-1">
            {effectiveTrace.map((entry, index) => (
              <li key={`${entry.stage}-${index}`} className="text-[11px] text-ink-muted">
                <span className="font-semibold text-ink-secondary">{entry.stage}</span> · {entry.message}
                {entry.elapsed_ms > 0 ? ` · ${(entry.elapsed_ms / 1000).toFixed(1)}s` : ''}
              </li>
            ))}
          </ul>
        </details>
      )}
    </div>
  )
}
