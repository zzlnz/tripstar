import { useId, useState, type CSSProperties } from 'react'
import { AppIcon } from '@/components/ui/icon'
import { cn } from '@/lib/utils'
import type { PlanDefect, QualityReview } from '@/types/planning'

interface QualityReviewCardProps {
  review: QualityReview
  previousReview?: QualityReview | null
  expanded: boolean
  onToggleExpanded: () => void
  onOpenReact?: () => void
  onOptimizeAll?: () => void
  onOptimizeIssue?: (issue: PlanDefect) => void
  embedded?: boolean
  title?: string
}

interface DimensionSpec {
  key: 'feasibility' | 'reasonableness' | 'time_fit' | 'budget_fit' | 'adaptation'
  label: string
  weight: string
  basis: string
}

const DIMENSIONS: DimensionSpec[] = [
  { key: 'feasibility', label: '可行性', weight: '25%', basis: '开放时间 · 路网可达 · 无硬冲突' },
  { key: 'reasonableness', label: '合理性', weight: '25%', basis: '片区顺路 · 酒店餐饮就近 · 防绕路' },
  { key: 'time_fit', label: '时间匹配', weight: '20%', basis: '日游览负荷 · 用餐窗口 · 夜游门禁' },
  { key: 'budget_fit', label: '预算匹配', weight: '15%', basis: '高德实测估算花费 vs 目标预算' },
  { key: 'adaptation', label: '适配性', weight: '15%', basis: '必去/避开 · 偏好同义命中 · 同行人' },
]

const clampScore = (raw: unknown, fallback: number): number => {
  const n = typeof raw === 'number' && Number.isFinite(raw) ? raw : fallback
  return Math.max(0, Math.min(100, Math.round(n)))
}

const scoreTone = (value: number): { color: string; textClass: string; badgeClass: string } => {
  if (value >= 80) {
    return {
      color: 'rgb(var(--apple-primary-rgb))',
      textClass: 'text-primary',
      badgeClass: 'bg-primary-soft text-primary',
    }
  }
  if (value >= 65) {
    return {
      color: 'rgb(var(--apple-orange-rgb))',
      textClass: 'text-[var(--apple-warning-text)]',
      badgeClass: 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]',
    }
  }
  return {
    color: 'rgb(var(--apple-red-rgb))',
    textClass: 'text-[var(--apple-danger-text)]',
    badgeClass: 'bg-[var(--apple-red-soft)] text-[var(--apple-danger-text)]',
  }
}

const severityMeta = (severity: string): { label: string; badgeClass: string } => {
  const s = (severity || '').toLowerCase()
  if (s === 'high') {
    return { label: '高危', badgeClass: 'bg-[var(--apple-red-soft)] text-[var(--apple-danger-text)]' }
  }
  if (s === 'medium') {
    return { label: '建议', badgeClass: 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]' }
  }
  return { label: '提示', badgeClass: 'bg-surface-soft text-ink-secondary' }
}

const pentagonPoint = (index: number, radius: number, cx: number, cy: number): [number, number] => {
  const angle = -Math.PI / 2 + (index * 2 * Math.PI) / 5
  return [cx + radius * Math.cos(angle), cy + radius * Math.sin(angle)]
}

const toPointsAttr = (coords: Array<[number, number]>): string =>
  coords.map(([x, y]) => `${x.toFixed(1)},${y.toFixed(1)}`).join(' ')

/** 五维质量评估可视化卡片（双模式动态适配 SVG 雷达图 + 原生 progress 圆环与维度条）。 */
export default function QualityReviewCard({
  review,
  previousReview,
  expanded,
  onToggleExpanded,
  onOpenReact,
  onOptimizeAll,
  onOptimizeIssue,
  embedded = false,
  title = '行程五维质量评估',
}: QualityReviewCardProps) {
  const [issuesOpen, setIssuesOpen] = useState(false)
  const headingId = useId()
  const panelId = useId()

  const score = clampScore(review.score, 0)
  const prevScore = previousReview ? clampScore(previousReview.score, score) : null
  const scoreDelta = prevScore !== null ? score - prevScore : 0
  const dims = DIMENSIONS.map((spec) => {
    const value = clampScore(review.dimensions?.[spec.key], score)
    const prevValue = previousReview ? clampScore(previousReview.dimensions?.[spec.key], value) : null
    return {
      ...spec,
      value,
      delta: prevValue !== null ? value - prevValue : 0,
    }
  })

  const issues: PlanDefect[] = review.issues ?? []
  const highCount = issues.filter((i) => i.severity?.toLowerCase() === 'high').length
  const mediumCount = issues.filter((i) => i.severity?.toLowerCase() === 'medium').length
  const lowCount = issues.length - highCount - mediumCount
  const passed = review.verdict === 'pass' || (score >= 80 && highCount === 0)
  const isDegraded = review.status === 'degraded' || review.status === 'deterministic'
  const ringTone = scoreTone(score)

  const cx = 130
  const cy = 112
  const maxR = 72
  const gridLevels = [0.25, 0.5, 0.75, 1]
  const dataCoords = dims.map((d, idx) => pentagonPoint(idx, (d.value / 100) * maxR, cx, cy))
  const prevDataCoords = previousReview
    ? dims.map((d, idx) => pentagonPoint(idx, ((d.value - d.delta) / 100) * maxR, cx, cy))
    : null
  const labelCoords = dims.map((_, idx) => pentagonPoint(idx, maxR + 24, cx, cy))
  const radarSummaryText = dims.map((d) => `${d.label}${d.value}分`).join('，')
  const showReactCta = !embedded && (issues.length > 0 || score < 95)

  return (
    <section
      aria-labelledby={headingId}
      className={embedded ? 'mt-3' : 'mx-auto mt-4 max-w-[1380px] px-4 sm:px-6 animate-fade-up'}
    >
      <div className="apple-card overflow-hidden">
        <div
          className={cn(
            'flex flex-wrap items-center gap-2.5 px-5 py-3',
            passed ? 'bg-primary/10' : 'bg-[var(--apple-orange-soft)]'
          )}
        >
          <AppIcon
            name={passed ? 'ri-shield-check-fill' : 'ri-error-warning-fill'}
            size="md"
            className={passed ? 'text-primary' : 'text-[var(--apple-warning-text)]'}
          />

          <h2 id={headingId} className="text-md font-bold text-ink">
            {title}
          </h2>

          <span
            className={cn(
              'inline-flex items-center gap-1 rounded-pill px-2.5 py-0.5 text-xs font-bold tabular-nums',
              ringTone.badgeClass
            )}
          >
            综合 {score} 分 · {passed ? '审核通过' : '建议微调'}
          </span>

          {prevScore !== null && scoreDelta !== 0 && (
            <span
              role="status"
              aria-live="polite"
              className={cn(
                'inline-flex items-center gap-1 rounded-pill px-2.5 py-0.5 text-xs font-bold tabular-nums',
                scoreDelta > 0
                  ? 'bg-[var(--apple-green-soft)] text-[var(--apple-success-text)]'
                  : 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
              )}
            >
              <AppIcon name="ri-line-chart-line" size="xs" />
              {prevScore} → {score}（{scoreDelta > 0 ? `+${scoreDelta}` : scoreDelta} 分）
            </span>
          )}

          <span className="inline-flex items-center gap-1 rounded-pill bg-surface/85 px-2.5 py-0.5 text-xs font-medium text-ink-secondary">
            <AppIcon name="ri-sparkling-2-line" size="xs" className="text-primary" />
            {review.status === 'deterministic'
              ? '实时五维核验引擎'
              : isDegraded
                ? '客观规则基线'
                : '客观基线 + AI 语义复核'}
          </span>

          {!expanded && (
            <div className="hidden flex-wrap items-center gap-2.5 text-xs text-ink-secondary md:flex">
              {dims.map((d) => (
                <span key={d.key} className="tabular-nums">
                  {d.label} <strong className={scoreTone(d.value).textClass}>{d.value}</strong>
                </span>
              ))}
            </div>
          )}

          <div className="ml-auto flex items-center gap-2">
            {showReactCta && (
              <button
                type="button"
                onClick={onOptimizeAll ?? onOpenReact}
                className="apple-press inline-flex h-8 items-center gap-1.5 rounded-pill bg-primary px-3 text-xs font-semibold text-white shadow-sm hover:bg-primary-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40"
              >
                <AppIcon name="ri-cpu-line" size="xs" />
                {issues.length > 0 ? 'ReAct 一键优化' : 'ReAct 继续提分'}
              </button>
            )}
            <button
              type="button"
              onClick={onToggleExpanded}
              aria-expanded={expanded}
              aria-controls={panelId}
              className="apple-press inline-flex h-8 items-center gap-1 rounded-pill bg-surface/80 px-3 text-xs font-semibold text-ink-secondary hover:bg-surface hover:text-ink"
            >
              {expanded ? '收起五维面板' : '展开五维详情'}
              <AppIcon name={expanded ? 'ri-arrow-up-s-line' : 'ri-arrow-down-s-line'} size="sm" />
            </button>
          </div>
        </div>

        {expanded && (
          <div id={panelId} className="border-t border-line bg-surface px-5 py-4">
            <div className="grid items-center gap-5 lg:grid-cols-[minmax(290px,0.95fr)_minmax(0,1.45fr)]">
              {/* 左侧：综合分圆环 + 五边形雷达图 */}
              <div className="flex flex-col items-center gap-4 rounded-[16px] bg-surface-soft/50 px-4 py-4 sm:flex-row sm:justify-around">
                <div className="flex flex-col items-center gap-1.5 text-center">
                  <div className="tj-ring-wrapper">
                    <progress
                      className="tj-score-ring"
                      value={score}
                      max={100}
                      aria-label="行程综合质量评分"
                      aria-valuetext={`${score} 分，满分 100 分`}
                      style={
                        {
                          '--tj-ring-val': score,
                          '--tj-ring-fill': ringTone.color,
                        } as CSSProperties
                      }
                    />
                    <div className="pointer-events-none absolute inset-0 flex flex-col items-center justify-center" aria-hidden="true">
                      <span className={cn('text-2xl font-bold leading-none tabular-nums', ringTone.textClass)}>
                        {score}
                      </span>
                      <span className="mt-0.5 text-[11px] font-medium text-ink-muted">/ 100</span>
                    </div>
                  </div>
                  <p className="text-xs font-semibold text-ink-secondary">加权综合得分</p>
                  <p className="text-[11px] text-ink-muted">
                    {highCount === 0 ? '0 高危缺陷' : `${highCount} 项高危待修`}
                  </p>
                </div>

                <figure className="m-0 flex flex-col items-center">
                  <svg
                    role="img"
                    viewBox="0 0 260 220"
                    className="h-[188px] w-[224px] overflow-visible"
                    aria-label={`五维评分雷达图：${radarSummaryText}`}
                  >
                    <title>五维评分雷达图：{radarSummaryText}</title>
                    {gridLevels.map((lvl) => (
                      <polygon
                        key={lvl}
                        points={toPointsAttr(dims.map((_, i) => pentagonPoint(i, maxR * lvl, cx, cy)))}
                        fill="none"
                        stroke="var(--apple-chart-grid)"
                        strokeWidth={lvl === 1 ? 1.2 : 0.8}
                        strokeDasharray={lvl === 1 ? undefined : '2 2'}
                      />
                    ))}
                    {dims.map((d, idx) => {
                      const [x, y] = pentagonPoint(idx, maxR, cx, cy)
                      return (
                        <line
                          key={d.key}
                          x1={cx}
                          y1={cy}
                          x2={x}
                          y2={y}
                          stroke="var(--apple-chart-grid)"
                          strokeWidth="0.9"
                        />
                      )
                    })}
                    {prevDataCoords && scoreDelta !== 0 && (
                      <polygon
                        points={toPointsAttr(prevDataCoords)}
                        fill="none"
                        stroke="var(--apple-label-tertiary)"
                        strokeWidth="1.5"
                        strokeDasharray="4 3"
                      />
                    )}
                    <polygon
                      points={toPointsAttr(dataCoords)}
                      fill="var(--apple-chart-fill)"
                      stroke="rgb(var(--apple-primary-rgb))"
                      strokeWidth="2"
                      strokeLinejoin="round"
                    />
                    {dataCoords.map(([x, y], idx) => (
                      <circle
                        key={dims[idx].key}
                        cx={x}
                        cy={y}
                        r="3.5"
                        fill="rgb(var(--apple-surface-rgb))"
                        stroke="rgb(var(--apple-primary-rgb))"
                        strokeWidth="2"
                      />
                    ))}
                    {labelCoords.map(([x, y], idx) => {
                      const d = dims[idx]
                      const anchor = Math.abs(x - cx) < 6 ? 'middle' : x < cx ? 'end' : 'start'
                      const dy = idx === 0 ? -2 : idx === 2 || idx === 3 ? 6 : 2
                      return (
                        <text
                          key={d.key}
                          x={x}
                          y={y + dy}
                          textAnchor={anchor}
                          fill="var(--apple-label-secondary)"
                          className="text-[11px] font-semibold"
                        >
                          {d.label} {d.value}
                        </text>
                      )
                    })}
                  </svg>
                  <figcaption className="tj-visually-hidden">
                    五维雷达图汇总：{radarSummaryText}
                  </figcaption>
                </figure>
              </div>

              {/* 右侧：五维指标进度条明细 */}
              <ul className="m-0 grid list-none gap-2.5 p-0">
                {dims.map((d) => {
                  const tone = scoreTone(d.value)
                  return (
                    <li key={d.key} className="rounded-[12px] bg-surface-soft/50 px-3.5 py-2.5">
                      <div className="mb-1.5 flex flex-wrap items-baseline justify-between gap-2">
                        <div className="flex flex-wrap items-baseline gap-1.5">
                          <span className="text-sm font-bold text-ink">{d.label}</span>
                          <span className="rounded-pill bg-surface px-2 py-0 text-[11px] font-semibold text-ink-muted">
                            权重 {d.weight}
                          </span>
                          <span className="text-xs text-ink-muted">{d.basis}</span>
                        </div>
                        <span className={cn('inline-flex items-center gap-1.5 text-sm font-bold tabular-nums', tone.textClass)}>
                          {d.delta !== 0 && (
                            <span
                              className={cn(
                                'rounded-pill px-1.5 py-0 text-[11px] font-bold',
                                d.delta > 0
                                  ? 'bg-[var(--apple-green-soft)] text-[var(--apple-success-text)]'
                                  : 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
                              )}
                            >
                              {d.delta > 0 ? `+${d.delta}` : d.delta}
                            </span>
                          )}
                          <span>
                            {d.value} <span className="text-xs font-normal text-ink-muted">/ 100</span>
                          </span>
                        </span>
                      </div>
                      <progress
                        className="tj-dim-bar"
                        value={d.value}
                        max={100}
                        aria-label={`${d.label}得分`}
                        aria-valuetext={`${d.value} 分`}
                        style={{ '--tj-bar-fill': tone.color } as CSSProperties}
                      />
                    </li>
                  )
                })}
              </ul>
            </div>

            {/* 底部：审核评语 + 建议折叠列表 */}
            <div className="mt-4 flex flex-col gap-2.5 border-t border-line pt-3.5">
              <div className="flex flex-wrap items-start justify-between gap-2">
                <p className="min-w-0 flex-1 text-sm leading-relaxed text-ink-secondary">
                  <span className="mr-1.5 inline-flex items-center gap-1 font-bold text-ink">
                    <AppIcon name="ri-checkbox-circle-fill" size="sm" className="text-primary" />
                    复核结论：
                  </span>
                  {review.summary || (passed ? '动线紧凑、预算合理、时间可行，可直接出行。' : '存在可进一步优化的细节，建议结合下方提示微调。')}
                </p>

                {issues.length > 0 && (
                  <button
                    type="button"
                    onClick={() => setIssuesOpen((open) => !open)}
                    aria-expanded={issuesOpen}
                    className="apple-press inline-flex h-8 shrink-0 items-center gap-1.5 rounded-pill bg-surface-soft px-3 text-xs font-semibold text-ink-secondary hover:text-primary"
                  >
                    <span>
                      审核建议 {issues.length} 项
                      {highCount > 0 ? `（高危 ${highCount}` : ''}
                      {highCount > 0 && mediumCount > 0 ? ` · 建议 ${mediumCount}）` : highCount > 0 ? '）' : ''}
                      {highCount === 0 && mediumCount > 0 ? `（建议 ${mediumCount}${lowCount > 0 ? ` · 提示 ${lowCount}` : ''}）` : ''}
                    </span>
                    <AppIcon name={issuesOpen ? 'ri-arrow-up-s-line' : 'ri-arrow-down-s-line'} size="sm" />
                  </button>
                )}
              </div>

              {issuesOpen && issues.length > 0 && (
                <ul className="m-0 grid list-none gap-2.5 p-0 md:grid-cols-2">
                  {issues.map((issue, idx) => {
                    const meta = severityMeta(issue.severity)
                    const dayTag = issue.dayIndex >= 0 ? `Day ${issue.dayIndex + 1}` : '全程'
                    return (
                      <li
                        key={`${issue.code}-${issue.dayIndex}-${idx}`}
                        className="rounded-[14px] bg-surface-soft/55 px-3.5 py-3 text-xs leading-relaxed"
                      >
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className={cn('rounded-pill px-2 py-0.5 text-[11px] font-bold', meta.badgeClass)}>
                            {meta.label}
                          </span>
                          <span className="rounded-pill bg-surface px-2 py-0.5 font-semibold text-ink-secondary">
                            {dayTag}
                          </span>
                          {issue.target && <span className="font-bold text-ink">{issue.target}</span>}
                        </div>
                        <p className="mt-1.5 text-ink-secondary">{issue.detail}</p>
                        {issue.advice && (
                          <p className="mt-1 text-primary">
                            <span className="font-semibold">建议：</span>
                            {issue.advice}
                          </p>
                        )}
                        {onOptimizeIssue && (
                          <div className="mt-2.5 flex justify-end">
                            <button
                              type="button"
                              onClick={() => onOptimizeIssue(issue)}
                              aria-label={`交给 ReAct 修复 ${dayTag} ${issue.target || '问题'}：${issue.detail}`}
                              className="apple-press inline-flex h-7 items-center gap-1 rounded-pill bg-surface px-2.5 text-[11px] font-semibold text-primary shadow-sm hover:bg-primary hover:text-white"
                            >
                              <AppIcon name="ri-cpu-line" size="xs" />
                              交给 ReAct 修复
                            </button>
                          </div>
                        )}
                      </li>
                    )
                  })}
                </ul>
              )}

              {review.riskNotes && review.riskNotes.length > 0 && issuesOpen && (
                <div className="rounded-[12px] bg-primary/10 px-3.5 py-2.5 text-xs text-ink-secondary">
                  <span className="font-bold text-primary">行前风险提示：</span>
                  {review.riskNotes.join('；')}
                </div>
              )}
            </div>
          </div>
        )}
      </div>
    </section>
  )
}
