import {
  ChevronDown,
  ChevronLeft,
  ChevronUp,
  Cloud,
  Copy,
  Download,
  FileText,
  Loader2,
  Pencil,
  ReceiptText,
  Share2,
  ShieldCheck,
  Wallet,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { DropdownMenu, type DropdownMenuItem } from '@/components/ui/dropdown-menu'
import { Badge } from '@/components/ui/form'
import { formatMoney } from '@/lib/trip'
import { cn } from '@/lib/utils'
import type { TripPlan } from '@/types/trip'

interface TripStickyBarProps {
  plan: TripPlan
  targetBudget: number | null
  planModeLabel: string
  strategyUsed?: string
  editMode: boolean
  isDirty?: boolean
  adjusting: boolean
  savedToCloud?: boolean
  reviewScore?: number | null
  scoreDelta?: number
  reviewOpen?: boolean
  onShowReview?: () => void
  onBack: () => void
  onStartEdit: () => void
  onSave: () => void
  onCancel: () => void
  onExport: () => void
  onExportMarkdown?: () => void
  onCopyMarkdown?: () => void
  onShowBudget: () => void
  onBook?: () => void
  onSaveToCloud?: () => void
  savingCloud?: boolean
}

const strategyLabel = (strategyUsed?: string): string => {
  if (!strategyUsed) return ''
  if (strategyUsed === 'manual-ssm' || strategyUsed === 'MANUAL') return '手动规划 · SSM'
  if (strategyUsed.startsWith('ai-free') || strategyUsed === 'AI_FREE') return 'AI 编排'
  if (strategyUsed.startsWith('skeleton-fallback') || strategyUsed === 'RULE_FALLBACK') return 'AI 编排 · 算法兜底'
  if (strategyUsed.startsWith('hybrid-ai')) return '算法骨架 · AI 选点'
  if (strategyUsed.startsWith('hybrid-algo')) return '算法骨架 · 自动选点'
  return ''
}

/** 结果页超薄单行毛玻璃摘要栏：紧贴 48px NavBar 下方，收敛次级徽标，突出核心动作。 */
export default function TripStickyBar({
  plan,
  targetBudget,
  planModeLabel,
  strategyUsed,
  editMode,
  isDirty = false,
  adjusting,
  savedToCloud = false,
  reviewScore,
  scoreDelta = 0,
  reviewOpen = false,
  onShowReview,
  onBack,
  onStartEdit,
  onSave,
  onCancel,
  onExport,
  onExportMarkdown,
  onCopyMarkdown,
  onShowBudget,
  onBook,
  onSaveToCloud,
  savingCloud,
}: TripStickyBarProps) {
  const total = plan.budget?.total ?? 0
  const over = targetBudget ? total > targetBudget : false
  const strategyText = strategyLabel(strategyUsed)
  const rawTitle = plan.title || (plan.cities?.length ? plan.cities.join(' · ') : plan.city)
  const titleHasDays = /天|日/.test(rawTitle)

  const shareMenuItems: DropdownMenuItem[] = [
    ...(onCopyMarkdown
      ? [
          {
            label: '复制分享文本',
            description: '一键复制到剪贴板，发送给同行伙伴',
            icon: <Copy className="h-4 w-4" />,
            onClick: onCopyMarkdown,
          },
        ]
      : []),
    ...(onExportMarkdown
      ? [
          {
            label: '导出攻略 (.md)',
            description: '下载排版完整的 Markdown 清单',
            icon: <FileText className="h-4 w-4" />,
            onClick: onExportMarkdown,
          },
        ]
      : []),
    {
      label: '导出 JSON 数据',
      description: '下载结构化行程备份文件',
      icon: <Download className="h-4 w-4" />,
      onClick: onExport,
    },
  ]

  return (
    <header className="apple-glass-strong sticky top-12 z-20 w-full border-b border-[var(--apple-glass-border)]">
      <div className="mx-auto flex max-w-[1320px] flex-wrap items-center justify-between gap-3 px-4 py-2.5 sm:px-6">
        {/* 左侧：返回 + 标题与精简元信息 */}
        <div className="flex min-w-0 flex-1 items-center gap-3">
          <button
            type="button"
            onClick={onBack}
            className="apple-press inline-flex h-8 shrink-0 items-center gap-1 rounded-pill border border-line bg-surface/80 pl-2 pr-3 text-[12px] font-semibold text-ink-secondary transition-colors hover:border-line-strong hover:text-ink"
          >
            <ChevronLeft className="h-3.5 w-3.5" strokeWidth={2.2} />
            <span>重新规划</span>
          </button>

          <div className="min-w-0 flex-1">
            <div className="flex items-center gap-2">
              <h1 className="truncate text-[16px] font-bold tracking-[-0.02em] text-ink sm:text-[17px]">
                {rawTitle}
              </h1>
              {!titleHasDays && (
                <span className="shrink-0 rounded-pill bg-primary-soft px-2 py-0.5 text-[11px] font-semibold text-primary tabular-nums">
                  {plan.days.length} 天
                </span>
              )}
              {reviewScore != null &&
                (onShowReview ? (
                  <button
                    type="button"
                    onClick={onShowReview}
                    aria-expanded={reviewOpen}
                    aria-label={`查看五维评分明细，当前综合 ${reviewScore} 分`}
                    className={cn(
                      'apple-press inline-flex shrink-0 items-center gap-1 rounded-pill px-2.5 py-0.5 text-[11px] font-semibold tabular-nums transition-all focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40',
                      reviewScore >= 80
                        ? 'bg-[var(--apple-green-soft)] text-[var(--apple-success-text)]'
                        : 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]',
                      reviewOpen && 'ring-2 ring-primary/40'
                    )}
                  >
                    <ShieldCheck className="h-3.5 w-3.5" strokeWidth={2.2} />
                    <span>
                      五维 {reviewScore} 分{scoreDelta > 0 ? ` (+${scoreDelta})` : ''}
                    </span>
                    {reviewOpen ? <ChevronUp className="h-3 w-3" /> : <ChevronDown className="h-3 w-3" />}
                  </button>
                ) : (
                  <Badge tone={reviewScore >= 80 ? 'success' : 'warning'}>审核 {reviewScore} 分</Badge>
                ))}
            </div>

            <div className="mt-0.5 flex items-center gap-1.5 overflow-hidden text-[11px] text-ink-muted">
              <span className="shrink-0 tabular-nums">
                {plan.start_date} – {plan.end_date}
              </span>
              {planModeLabel && <span className="hidden truncate sm:inline">· {planModeLabel}</span>}
              {strategyText && (
                <span className="hidden shrink-0 items-center gap-1.5 text-ink-muted/85 md:inline-flex">
                  <span aria-hidden="true">·</span>
                  <span>{strategyText}</span>
                </span>
              )}
            </div>
          </div>
        </div>

        {/* 右侧：预算摘要 + 核心操作组 */}
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={onShowBudget}
            className="apple-press group flex items-center gap-2 rounded-pill border border-line bg-surface/75 px-3 py-1.5 text-left transition-colors hover:border-primary/35"
            title="点击查看右侧预算明细"
          >
            <Wallet className="h-3.5 w-3.5 text-primary" strokeWidth={2} />
            <div className="flex items-baseline gap-1 text-[12px]">
              <span className="font-bold text-ink tabular-nums">¥{formatMoney(total)}</span>
              {targetBudget ? (
                <span className={cn('text-[11px] tabular-nums', over ? 'text-apple-orange' : 'text-ink-muted')}>
                  / ¥{formatMoney(targetBudget)}
                </span>
              ) : null}
            </div>
          </button>

          {!editMode ? (
            <div className="flex items-center gap-1.5">
              {onBook && (
                <Button size="sm" variant="primary" onClick={onBook} className="rounded-pill px-3.5">
                  <ReceiptText className="h-3.5 w-3.5" strokeWidth={2} />
                  一键预订
                </Button>
              )}
              <Button size="sm" variant="secondary" onClick={onStartEdit} className="rounded-pill px-3">
                <Pencil className="h-3.5 w-3.5" strokeWidth={2} />
                调整行程
              </Button>
              {onSaveToCloud && (
                <Button
                  size="sm"
                  variant="ghost"
                  onClick={onSaveToCloud}
                  disabled={savingCloud}
                  className="rounded-pill px-3 text-ink-secondary"
                >
                  {savingCloud ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <Cloud className="h-3.5 w-3.5" strokeWidth={2} />
                  )}
                  <span className="hidden sm:inline">
                    {savingCloud ? '保存中…' : savedToCloud ? '已存云端' : '存至云端'}
                  </span>
                </Button>
              )}
              <DropdownMenu
                menuLabel="导出与分享选项"
                items={shareMenuItems}
                trigger={(open) => (
                  <Button
                    size="sm"
                    variant="ghost"
                    aria-expanded={open}
                    className="rounded-pill px-2.5 text-ink-secondary"
                  >
                    <Share2 className="h-3.5 w-3.5" strokeWidth={2} />
                    <span className="hidden sm:inline">导出与分享</span>
                    <ChevronDown className="h-3.5 w-3.5" />
                  </Button>
                )}
              />
            </div>
          ) : (
            <div className="flex items-center gap-1.5">
              <Badge tone={isDirty ? 'warning' : 'neutral'}>
                {isDirty ? '有未保存修改' : '编辑模式'}
              </Badge>
              <Button size="sm" onClick={onSave} disabled={adjusting} className="rounded-pill px-3.5">
                {adjusting ? '保存中…' : '完成保存'}
              </Button>
              <Button size="sm" variant="secondary" onClick={onCancel} disabled={adjusting} className="rounded-pill px-3">
                取消
              </Button>
            </div>
          )}
        </div>
      </div>
    </header>
  )
}
