import { useState } from 'react'
import { ArrowUpRight, Clock, MapPin, RefreshCw, Trash2 } from 'lucide-react'
import { toast } from 'sonner'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import type { LocalHistoryEntry } from '@/lib/history'
import { formatHistoryTime } from '@/lib/trip'
import { cn } from '@/lib/utils'

interface HistoryListProps {
  entries: LocalHistoryEntry[]
  onOpen: (planId: string) => void
  onRefresh?: () => void
  onRemove?: (planId: string) => void
  onClear?: () => void
}

/** 最近规划：Apple Journal 杂志目录感卡片网格，支持打开回放、单条移除与一键清空。 */
export default function HistoryList({ entries, onOpen, onRefresh, onRemove, onClear }: HistoryListProps) {
  const [confirmClearOpen, setConfirmClearOpen] = useState(false)

  if (entries.length === 0) return null

  return (
    <section className="mt-12">
      <div className="mb-4 flex flex-wrap items-end justify-between gap-2 px-1">
        <div>
          <span className="apple-section-kicker">RECENT JOURNEYS</span>
          <div className="mt-0.5 flex items-baseline gap-2.5">
            <h2 className="text-[22px] font-bold tracking-[-0.025em] text-ink">最近规划</h2>
            <span className="text-[12px] text-ink-muted">保存在本机浏览器</span>
          </div>
        </div>

        <div className="flex items-center gap-2">
          {onRefresh && (
            <button
              type="button"
              onClick={() => {
                onRefresh()
                toast.success('最近规划已刷新')
              }}
              className="apple-press inline-flex items-center gap-1 rounded-pill px-3 py-1.5 text-[12px] font-semibold text-primary hover:bg-primary-soft"
            >
              <RefreshCw className="h-3.5 w-3.5" strokeWidth={2} />
              刷新
            </button>
          )}
          {onClear && (
            <button
              type="button"
              onClick={() => setConfirmClearOpen(true)}
              className="apple-press inline-flex items-center gap-1 rounded-pill px-3 py-1.5 text-[12px] font-semibold text-ink-muted hover:bg-[var(--apple-red-soft)] hover:text-[var(--apple-danger-text)]"
            >
              <Trash2 className="h-3.5 w-3.5" strokeWidth={2} />
              清空记录
            </button>
          )}
        </div>
      </div>

      <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
        {entries.map((entry) => {
          const destLabel = entry.cities?.length ? entry.cities.join(' · ') : entry.city
          const isNote = entry.mode === 'xhs_note'
          return (
            <div
              key={entry.plan_id}
              className="apple-group group relative flex items-stretch transition-all duration-200 ease-apple hover:-translate-y-0.5 hover:border-primary/35 hover:shadow-md"
            >
              <button
                type="button"
                onClick={() => onOpen(entry.plan_id)}
                className="flex-1 rounded-[22px] p-5 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40"
              >
                <div className="flex items-center justify-between gap-2 pr-8">
                  <span className="flex min-w-0 items-center gap-2 text-[17px] font-bold tracking-[-0.02em] text-ink">
                    <span className="flex h-7 w-7 shrink-0 items-center justify-center rounded-[10px] bg-primary-soft text-primary">
                      <MapPin className="h-3.5 w-3.5" strokeWidth={2.2} />
                    </span>
                    <span className="truncate">{destLabel}</span>
                  </span>
                  <span
                    className={cn(
                      'shrink-0 rounded-pill px-2.5 py-0.5 text-[11px] font-semibold',
                      isNote
                        ? 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
                        : 'bg-primary-soft text-primary'
                    )}
                  >
                    {isNote ? '笔记' : '行程'}
                  </span>
                </div>

                <p className="mt-3 text-[13px] font-medium text-ink-secondary tabular-nums">
                  {entry.start_date} 出发 · {entry.travel_days} 天
                </p>

                <div className="mt-3 flex items-center justify-between text-[12px] text-ink-muted">
                  <span className="inline-flex items-center gap-1">
                    <Clock className="h-3.5 w-3.5" strokeWidth={1.85} />
                    {formatHistoryTime(entry.updated_at)} 更新
                  </span>
                  <span className="inline-flex items-center gap-0.5 font-semibold text-primary opacity-0 transition-opacity duration-200 group-hover:opacity-100">
                    查看
                    <ArrowUpRight className="h-3.5 w-3.5" />
                  </span>
                </div>
              </button>

              {onRemove && (
                <button
                  type="button"
                  onClick={() => {
                    onRemove(entry.plan_id)
                    toast.success(`已移除「${destLabel}」历史记录`)
                  }}
                  aria-label={`移除 ${destLabel} 历史记录`}
                  title="移除此记录"
                  className="apple-press absolute right-3 top-3 flex h-7 w-7 items-center justify-center rounded-full text-ink-muted opacity-70 transition-opacity hover:bg-[var(--apple-red-soft)] hover:text-[var(--apple-danger-text)] group-hover:opacity-100"
                >
                  <Trash2 className="h-3.5 w-3.5" strokeWidth={1.9} />
                </button>
              )}
            </div>
          )
        })}
      </div>

      {onClear && (
        <ConfirmDialog
          open={confirmClearOpen}
          onOpenChange={setConfirmClearOpen}
          title="清空本地规划历史？"
          description="将清空本机浏览器中保存的最近规划快照（已保存到「我的行程」云端列表的记录不受影响）。"
          confirmText="确认清空"
          tone="danger"
          onConfirm={() => {
            onClear()
            toast.success('已清空本地历史记录')
          }}
        />
      )}
    </section>
  )
}
