import { useCallback, useEffect, useMemo, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { toast } from 'sonner'
import NavBar from '@/components/layout/NavBar'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Badge, Input } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { CardGridSkeleton } from '@/components/ui/skeleton'
import { useAuth } from '@/lib/auth'
import { persistPlanToSession } from '@/lib/session'
import { deleteSavedTripApi, fetchMyTrips, fetchSavedTripDetail } from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import type { SavedTripSummary } from '@/types/ssm'
import { TRIP_PLANNING_MODES } from '@/types/trip'

const SOURCE_BADGE: Record<string, { label: string; tone: 'success' | 'primary' | 'warning' }> = {
  MANUAL: { label: '手动排程', tone: 'success' },
  AI_FREE: { label: 'AI 智能规划', tone: 'primary' },
  RULE_FALLBACK: { label: '规则引擎兜底', tone: 'warning' },
}

export default function MyTripsPage() {
  const navigate = useNavigate()
  const { isAuthenticated, loading: authLoading } = useAuth()

  const [trips, setTrips] = useState<SavedTripSummary[]>([])
  const [total, setTotal] = useState(0)
  const [pageNum, setPageNum] = useState(1)
  const [loading, setLoading] = useState(false)
  const [openingId, setOpeningId] = useState<string>('')
  const [deleteTarget, setDeleteTarget] = useState<SavedTripSummary | null>(null)
  const [sourceFilter, setSourceFilter] = useState<'ALL' | 'AI' | 'MANUAL'>('ALL')
  const [keyword, setKeyword] = useState('')
  const pageSize = 10

  const loadTrips = useCallback(async () => {
    if (!isAuthenticated) return
    setLoading(true)
    try {
      const res = await fetchMyTrips(pageNum, pageSize)
      setTrips(res.records)
      setTotal(res.total)
    } catch (err: any) {
      toast.error(err?.message || '加载行程列表失败')
    } finally {
      setLoading(false)
    }
  }, [isAuthenticated, pageNum])

  useEffect(() => {
    loadTrips()
  }, [loadTrips])

  const filteredTrips = useMemo(() => {
    const kw = keyword.trim().toLowerCase()
    return trips.filter((item) => {
      if (sourceFilter === 'MANUAL' && item.sourceMode !== 'MANUAL') return false
      if (sourceFilter === 'AI' && item.sourceMode === 'MANUAL') return false
      if (!kw) return true
      return (
        item.title.toLowerCase().includes(kw) ||
        item.city.toLowerCase().includes(kw) ||
        String(item.id).includes(kw)
      )
    })
  }, [keyword, sourceFilter, trips])

  const handleOpen = async (item: SavedTripSummary) => {
    if (openingId) return
    setOpeningId(String(item.id))
    try {
      const detail = await fetchSavedTripDetail(item.id)
      persistPlanToSession(
        {
          success: true,
          message: detail.sourceMode === 'MANUAL' ? '手动规划行程' : 'AI 智能规划行程',
          plan_id: detail.planUid,
          data: detail.plan,
        },
        TRIP_PLANNING_MODES.AUTONOMOUS,
        detail.targetBudget ?? null,
        detail.review ?? null,
        0,
        detail.strategyUsed || detail.sourceMode
      )
      navigate(`/result?plan_id=${encodeURIComponent(detail.planUid)}&db_id=${detail.id}`)
    } catch (err: any) {
      toast.error(err?.message || '打开行程失败')
    } finally {
      setOpeningId('')
    }
  }

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    try {
      await deleteSavedTripApi(deleteTarget.id)
      toast.success(`已删除「${deleteTarget.title}」`)
      setDeleteTarget(null)
      await loadTrips()
    } catch (err: any) {
      toast.error(err?.message || '删除失败')
    }
  }

  const totalPages = Math.max(1, Math.ceil(total / pageSize))

  return (
    <div className="tj-page-in min-h-screen bg-bg pb-12">
      <NavBar />
      <main className="mx-auto max-w-[1220px] px-4 py-8 sm:px-6">
        <div className="mb-6 flex flex-wrap items-end justify-between gap-4">
          <div>
            <h1 className="text-3xl font-bold tracking-tight text-ink">我的行程</h1>
            <p className="mt-1.5 text-md text-ink-secondary">
              保存的手动排程与 AI 生成行程均已同步至云端，可随时查看路线、微调或一键预订。
            </p>
          </div>
          <Button size="md" onClick={() => navigate('/')}>
            <AppIcon name="ri-add-line" size="sm" />
            创建新行程
          </Button>
        </div>

        {isAuthenticated && !authLoading && (
          <div className="apple-group mb-5 flex flex-wrap items-center justify-between gap-3 p-3">
            <div className="inline-flex rounded-[12px] bg-surface-soft/90 p-1" role="radiogroup" aria-label="行程来源筛选">
              {[
                { value: 'ALL' as const, label: '全部来源' },
                { value: 'AI' as const, label: 'AI 智能规划' },
                { value: 'MANUAL' as const, label: '手动排程' },
              ].map((opt) => {
                const active = sourceFilter === opt.value
                return (
                  <button
                    key={opt.value}
                    type="button"
                    role="radio"
                    aria-checked={active}
                    onClick={() => setSourceFilter(opt.value)}
                    className={cn(
                      'apple-press rounded-[9px] px-3.5 py-1.5 text-xs font-semibold',
                      active ? 'bg-surface text-primary shadow-sm' : 'text-ink-secondary hover:text-ink'
                    )}
                  >
                    {opt.label}
                  </button>
                )
              })}
            </div>

            <div className="relative w-full sm:w-64">
              <AppIcon
                name="ri-search-line"
                size="sm"
                className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-ink-muted"
              />
              <Input
                type="search"
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
                placeholder="筛选标题或城市…"
                aria-label="筛选我的行程"
                className="h-9 pl-9 text-sm"
              />
            </div>
          </div>
        )}

        {authLoading ? (
          <CardGridSkeleton count={4} columns={2} />
        ) : !isAuthenticated ? (
          <div className="apple-card p-12 text-center">
            <span className="mx-auto mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-primary-soft text-primary">
              <AppIcon name="ri-login-circle-fill" size="xl" />
            </span>
            <h2 className="text-xl font-bold text-ink">请先登录查看您的云端行程</h2>
            <p className="mt-1.5 text-sm text-ink-secondary">
              登录后可跨设备保存、修改与一键预订个人专属行程。
            </p>
            <Button className="mt-5" size="lg" onClick={() => navigate('/login', { state: { from: '/trips' } })}>
              前往登录（可用演示账号 demo / 123456）
            </Button>
          </div>
        ) : loading ? (
          <CardGridSkeleton count={4} columns={2} />
        ) : trips.length === 0 ? (
          <div className="apple-card p-12 text-center">
            <span className="mx-auto mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-surface-soft text-ink-muted">
              <AppIcon name="ri-compass-3-line" size="xl" />
            </span>
            <h2 className="text-xl font-bold text-ink">还没有保存的行程</h2>
            <p className="mt-1.5 text-sm text-ink-secondary">
              你可以先尝试「AI 智能规划」或「手动排程」创建第一份行程。
            </p>
            <Button className="mt-5" size="lg" onClick={() => navigate('/')}>
              <AppIcon name="ri-sparkling-2-fill" size="sm" />
              立即去规划
            </Button>
          </div>
        ) : filteredTrips.length === 0 ? (
          <div className="apple-card p-10 text-center">
            <p className="text-lg font-bold text-ink">当前筛选条件下没有匹配的行程</p>
            <Button
              variant="secondary"
              size="sm"
              className="mt-4"
              onClick={() => {
                setSourceFilter('ALL')
                setKeyword('')
              }}
            >
              清空筛选
            </Button>
          </div>
        ) : (
          <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
            {filteredTrips.map((item) => {
              const badge = SOURCE_BADGE[item.sourceMode] || { label: item.sourceMode, tone: 'primary' as const }
              const opening = openingId === String(item.id)
              return (
                <article
                  key={item.id}
                  className="apple-card flex flex-col justify-between p-5 transition-all duration-200 ease-apple hover:-translate-y-0.5 hover:border-primary/40 hover:shadow-md"
                >
                  <div>
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <Badge tone={badge.tone}>
                        {item.sourceMode === 'AI_FREE' && <AppIcon name="ri-sparkling-2-fill" size="xs" />}
                        {badge.label}
                      </Badge>
                      {item.reviewScore != null && (
                        <Badge tone={item.reviewScore >= 80 ? 'success' : 'warning'} className="tabular-nums">
                          五维体检 {item.reviewScore} 分
                        </Badge>
                      )}
                    </div>
                    <h2 className="mt-3 text-xl font-bold text-ink">{item.title}</h2>
                    <div className="mt-2.5 flex flex-wrap gap-x-4 gap-y-1.5 text-sm text-ink-secondary">
                      <span className="inline-flex items-center gap-1.5">
                        <AppIcon name="ri-map-pin-2-line" size="sm" className="text-primary" />
                        {item.city} · {item.totalDays} 天
                      </span>
                      <span className="inline-flex items-center gap-1.5 tabular-nums">
                        <AppIcon name="ri-calendar-event-line" size="sm" className="text-primary" />
                        {item.startDate} ~ {item.endDate}
                      </span>
                      <span className="inline-flex items-center gap-1.5 tabular-nums">
                        <AppIcon name="ri-wallet-3-line" size="sm" className="text-primary" />
                        预估 ¥{Number(item.estimatedCost || 0).toFixed(0)}
                        {item.targetBudget ? ` / 预算 ¥${Number(item.targetBudget).toFixed(0)}` : ''}
                      </span>
                    </div>
                  </div>

                  <div className="mt-5 flex items-center justify-between border-t border-line pt-3.5">
                    <span className="text-xs text-ink-muted tabular-nums">行程编号 #{item.id}</span>
                    <div className="flex gap-2">
                      <Button
                        size="sm"
                        variant="primary"
                        disabled={Boolean(openingId)}
                        onClick={() => handleOpen(item)}
                      >
                        <AppIcon name={opening ? 'ri-loader-4-line' : 'ri-eye-line'} size="xs" spin={opening} />
                        {opening ? '正在打开…' : '查看行程 / 预订'}
                      </Button>
                      <Button
                        size="sm"
                        variant="ghost"
                        aria-label={`删除行程 ${item.title}`}
                        className="text-[var(--apple-danger-text)] hover:bg-[var(--apple-red-soft)]"
                        onClick={() => setDeleteTarget(item)}
                      >
                        <AppIcon name="ri-delete-bin-line" size="xs" />
                      </Button>
                    </div>
                  </div>
                </article>
              )
            })}
          </div>
        )}

        {total > pageSize && (
          <div className="apple-group mt-6 flex items-center justify-between px-4 py-3 text-sm">
            <span className="text-ink-muted tabular-nums">
              共 {total} 份行程 · 第 {pageNum} / {totalPages} 页
            </span>
            <div className="flex gap-2">
              <Button size="sm" variant="secondary" disabled={pageNum <= 1} onClick={() => setPageNum((p) => p - 1)}>
                上一页
              </Button>
              <Button size="sm" variant="secondary" disabled={pageNum >= totalPages} onClick={() => setPageNum((p) => p + 1)}>
                下一页
              </Button>
            </div>
          </div>
        )}
      </main>

      <ConfirmDialog
        open={deleteTarget !== null}
        onOpenChange={(open) => {
          if (!open) setDeleteTarget(null)
        }}
        title={`删除行程「${deleteTarget?.title}」？`}
        description="删除后将从云端行程库永久移除，确定继续吗？"
        confirmText="确认删除"
        tone="danger"
        onConfirm={handleConfirmDelete}
      />
    </div>
  )
}
