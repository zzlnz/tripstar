import { useCallback, useEffect, useMemo, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { toast } from 'sonner'
import NavBar from '@/components/layout/NavBar'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Badge } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { OrderListSkeleton } from '@/components/ui/skeleton'
import { useAuth } from '@/lib/auth'
import { cancelOrderApi, fetchMyOrders, payOrderApi } from '@/lib/ssmApi'
import { cn } from '@/lib/utils'
import type { BookingOrder, OrderStatus } from '@/types/ssm'

const STATUS_META: Record<OrderStatus, { label: string; tone: 'warning' | 'success' | 'neutral' | 'danger' }> = {
  PENDING_PAY: { label: '待支付（15 分钟锁定库存）', tone: 'warning' },
  PAID: { label: '已支付 · 出票成功', tone: 'success' },
  CANCELLED: { label: '已取消（库存已回补）', tone: 'neutral' },
  REFUNDED: { label: '已退款（库存已回补）', tone: 'neutral' },
  CLOSED: { label: '超时关闭（库存已回补）', tone: 'danger' },
}

const parseExpireMs = (raw?: string): number | null => {
  if (!raw) return null
  const normalized = raw.includes('T') ? raw : raw.replace(' ', 'T')
  const ms = Date.parse(normalized)
  return Number.isFinite(ms) ? ms : null
}

const formatCountdown = (remainSeconds: number): string => {
  const mins = Math.floor(remainSeconds / 60)
  const secs = remainSeconds % 60
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`
}

export default function OrdersPage() {
  const navigate = useNavigate()
  const { isAuthenticated, loading: authLoading } = useAuth()

  const [statusFilter, setStatusFilter] = useState('')
  const [pageNum, setPageNum] = useState(1)
  const [orders, setOrders] = useState<BookingOrder[]>([])
  const [total, setTotal] = useState(0)
  const [allOrdersTotal, setAllOrdersTotal] = useState<number | null>(null)
  const [loading, setLoading] = useState(false)
  const [actingId, setActingId] = useState<string>('')
  const [cancelTarget, setCancelTarget] = useState<BookingOrder | null>(null)
  const [nowTs, setNowTs] = useState(() => Date.now())

  const pageSize = 10

  const loadOrders = useCallback(async () => {
    if (!isAuthenticated) return
    setLoading(true)
    try {
      const res = await fetchMyOrders({ status: statusFilter || undefined, pageNum, pageSize })
      setOrders(res.records)
      setTotal(res.total)
      if (statusFilter === '') {
        setAllOrdersTotal(res.total)
      }
    } catch (err: any) {
      toast.error(err?.message || '加载订单失败')
    } finally {
      setLoading(false)
    }
  }, [isAuthenticated, pageNum, statusFilter])

  useEffect(() => {
    loadOrders()
  }, [loadOrders])

  const hasPendingPay = useMemo(() => orders.some((o) => o.status === 'PENDING_PAY'), [orders])

  useEffect(() => {
    if (!hasPendingPay) return
    setNowTs(Date.now())
    const timer = window.setInterval(() => setNowTs(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [hasPendingPay])

  const handleStatusChange = (nextStatus: string) => {
    setStatusFilter(nextStatus)
    setPageNum(1)
  }

  const handlePay = async (order: BookingOrder) => {
    setActingId(String(order.id))
    try {
      const updated = await payOrderApi(order.id)
      toast.success(`模拟支付成功！流水号 ${updated.payTradeNo}`)
      await loadOrders()
    } catch (err: any) {
      toast.error(err?.message || '支付失败')
    } finally {
      setActingId('')
    }
  }

  const handleConfirmCancel = async () => {
    if (!cancelTarget) return
    const order = cancelTarget
    const label = order.status === 'PAID' ? '申请退款' : '取消订单'
    setActingId(String(order.id))
    try {
      await cancelOrderApi(order.id, '用户主动取消')
      toast.success(`${label}成功，对应库存已回补！`)
      setCancelTarget(null)
      await loadOrders()
    } catch (err: any) {
      toast.error(err?.message || `${label}失败`)
    } finally {
      setActingId('')
    }
  }

  const totalPages = Math.max(1, Math.ceil(total / pageSize))

  return (
    <div className="tj-page-in min-h-screen bg-bg pb-12">
      <NavBar />
      <main className="mx-auto max-w-[1220px] px-4 py-8 sm:px-6">
        <div className="mb-6 flex flex-wrap items-end justify-between gap-4">
          <div>
            <h1 className="text-3xl font-bold tracking-tight text-ink">我的订单</h1>
            <p className="mt-1.5 text-md text-ink-secondary">
              管理行程预订产生的门票与酒店订单，支持模拟支付、取消或退款并自动释放库存。
            </p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Button variant="secondary" size="sm" onClick={() => void loadOrders()}>
              <AppIcon name="ri-refresh-line" size="xs" /> 刷新状态
            </Button>
            <Button variant="soft" size="sm" onClick={() => navigate('/trips')}>
              <AppIcon name="ri-route-line" size="xs" /> 查看我的行程
            </Button>
          </div>
        </div>

        {/* 状态筛选分段条 */}
        <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
          <div className="inline-flex flex-wrap gap-1 rounded-[12px] bg-surface-soft/90 p-1">
            {[
              { value: '', label: allOrdersTotal !== null ? `全部 (${allOrdersTotal})` : '全部订单' },
              { value: 'PENDING_PAY', label: '待支付' },
              { value: 'PAID', label: '已支付' },
              { value: 'CANCELLED', label: '已取消' },
              { value: 'REFUNDED', label: '已退款' },
              { value: 'CLOSED', label: '已关闭' },
            ].map((opt) => {
              const active = statusFilter === opt.value
              return (
                <button
                  key={opt.value}
                  type="button"
                  onClick={() => handleStatusChange(opt.value)}
                  className={cn(
                    'apple-press rounded-[9px] px-3 py-1.5 text-xs font-semibold tabular-nums',
                    active ? 'bg-surface text-primary shadow-sm' : 'text-ink-secondary hover:text-ink'
                  )}
                >
                  {opt.label}
                </button>
              )
            })}
          </div>
          {isAuthenticated && !loading && (
            <span className="text-xs text-ink-muted tabular-nums">当前结果：{total} 笔订单</span>
          )}
        </div>

        {authLoading ? (
          <OrderListSkeleton count={3} />
        ) : !isAuthenticated ? (
          <div className="apple-card p-12 text-center">
            <span className="mx-auto mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-primary-soft text-primary">
              <AppIcon name="ri-login-circle-fill" size="xl" />
            </span>
            <h2 className="text-xl font-bold text-ink">请先登录查看订单</h2>
            <p className="mt-1.5 text-sm text-ink-secondary">
              登录后可查看个人行程预订记录与完成模拟支付。
            </p>
            <Button className="mt-5" size="lg" onClick={() => navigate('/login', { state: { from: '/orders' } })}>
              前往登录
            </Button>
          </div>
        ) : loading ? (
          <OrderListSkeleton count={3} />
        ) : orders.length === 0 ? (
          <div className="apple-card p-12 text-center">
            <span className="mx-auto mb-3.5 flex h-14 w-14 items-center justify-center rounded-full bg-surface-soft text-ink-muted">
              <AppIcon name="ri-bill-line" size="xl" />
            </span>
            <h2 className="text-xl font-bold text-ink">
              {statusFilter ? '当前状态下暂无订单' : '暂无订单记录'}
            </h2>
            <p className="mt-1.5 text-sm text-ink-secondary">
              {statusFilter
                ? '可以切换其他订单状态，或打开我的行程发起新的预订。'
                : '打开任意一份行程，点击顶部「一键预订」即可创建订单。'}
            </p>
            <div className="mt-5 flex justify-center gap-2.5">
              {statusFilter && (
                <Button variant="secondary" onClick={() => handleStatusChange('')}>
                  查看全部订单
                </Button>
              )}
              <Button onClick={() => navigate('/trips')}>去我的行程下单</Button>
            </div>
          </div>
        ) : (
          <div className="space-y-4">
            {orders.map((order) => {
              const meta = STATUS_META[order.status] || { label: order.status, tone: 'neutral' as const }
              const busy = actingId === String(order.id)
              const expireMs = order.status === 'PENDING_PAY' ? parseExpireMs(order.expireTime) : null
              const remainSeconds = expireMs !== null ? Math.max(0, Math.floor((expireMs - nowTs) / 1000)) : null
              const expired = remainSeconds !== null && remainSeconds <= 0

              return (
                <section key={order.id} className="apple-card p-5">
                  <div className="flex flex-wrap items-center justify-between gap-2 border-b border-line pb-3.5">
                    <div className="flex flex-wrap items-center gap-2.5">
                      <span className="font-mono text-sm font-bold text-ink">{order.orderNo}</span>
                      <Badge tone={meta.tone}>{meta.label}</Badge>
                      {order.tripTitleSnapshot &&
                        (order.tripPlanId ? (
                          <button
                            type="button"
                            onClick={() => navigate(`/result?db_id=${encodeURIComponent(String(order.tripPlanId))}`)}
                            className="apple-press inline-flex items-center gap-1 rounded-pill bg-primary-soft px-2.5 py-0.5 text-xs font-semibold text-primary hover:bg-primary/15"
                            title="点击查看关联行程详情"
                          >
                            关联行程：{order.tripTitleSnapshot}
                            <AppIcon name="ri-external-link-line" size="xs" />
                          </button>
                        ) : (
                          <span className="text-xs text-ink-secondary">关联行程：{order.tripTitleSnapshot}</span>
                        ))}
                    </div>

                    <div className="flex flex-wrap items-center gap-2 text-xs text-ink-muted tabular-nums">
                      <span>下单时间：{order.createTime}</span>
                      {order.status === 'PENDING_PAY' && (
                        <span
                          className={cn(
                            'inline-flex items-center gap-1 rounded-pill px-2.5 py-0.5 font-semibold',
                            expired
                              ? 'bg-[var(--apple-red-soft)] text-[var(--apple-danger-text)]'
                              : 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
                          )}
                        >
                          <AppIcon name="ri-time-line" size="xs" />
                          {remainSeconds === null
                            ? `截止支付：${order.expireTime}`
                            : expired
                              ? '支付已超时，请刷新状态'
                              : `剩余 ${formatCountdown(remainSeconds)}`}
                        </span>
                      )}
                    </div>
                  </div>

                  <div className="mt-2 divide-y divide-line">
                    {(order.items || []).map((it) => (
                      <div key={it.id} className="flex flex-wrap items-center justify-between gap-2 py-3 text-sm">
                        <div className="flex items-center gap-2.5">
                          <span
                            className={cn(
                              'flex h-8 w-8 shrink-0 items-center justify-center rounded-[10px]',
                              it.skuType === 'ROOM'
                                ? 'bg-[var(--apple-indigo-soft)] text-[var(--apple-indigo-text)]'
                                : 'bg-primary-soft text-primary'
                            )}
                          >
                            <AppIcon name={it.skuType === 'ROOM' ? 'ri-hotel-bed-line' : 'ri-ticket-2-line'} size="sm" />
                          </span>
                          <div>
                            <div>
                              <span className="font-semibold text-ink">{it.poiNameSnapshot}</span>
                              <span className="mx-1.5 text-ink-muted">·</span>
                              <span className="text-ink-secondary">{it.skuNameSnapshot}</span>
                            </div>
                            <div className="mt-0.5 text-xs text-ink-muted tabular-nums">使用日期：{it.useDate}</div>
                          </div>
                        </div>
                        <div className="text-right tabular-nums">
                          <span className="text-xs text-ink-muted">
                            ¥{Number(it.unitPrice).toFixed(0)} × {it.quantity} ={' '}
                          </span>
                          <strong className="text-ink">¥{Number(it.subtotalAmount).toFixed(2)}</strong>
                        </div>
                      </div>
                    ))}
                  </div>

                  <div className="mt-3 flex flex-wrap items-center justify-between gap-3 border-t border-line pt-3.5">
                    <div className="text-xs text-ink-muted">
                      联系人：{order.contactName}（{order.contactPhone}）
                      {order.payTradeNo && <span className="ml-3 font-mono">流水号：{order.payTradeNo}</span>}
                    </div>
                    <div className="flex flex-wrap items-center gap-2.5">
                      <div className="text-sm">
                        订单总额：
                        <strong className="text-xl font-bold text-primary tabular-nums">
                          ¥{Number(order.totalAmount).toFixed(2)}
                        </strong>
                      </div>
                      {order.status === 'PENDING_PAY' && (
                        <>
                          <Button size="sm" disabled={busy || expired} onClick={() => handlePay(order)}>
                            <AppIcon name="ri-bank-card-line" size="xs" />
                            模拟支付 ¥{Number(order.totalAmount).toFixed(0)}
                          </Button>
                          <Button
                            size="sm"
                            variant="secondary"
                            disabled={busy}
                            onClick={() => setCancelTarget(order)}
                          >
                            <AppIcon name="ri-close-circle-line" size="xs" />
                            取消并回补库存
                          </Button>
                        </>
                      )}
                      {order.status === 'PAID' && (
                        <Button
                          size="sm"
                          variant="secondary"
                          disabled={busy}
                          onClick={() => setCancelTarget(order)}
                        >
                          <AppIcon name="ri-refund-2-line" size="xs" />
                          申请退款并回补库存
                        </Button>
                      )}
                      {(order.status === 'CANCELLED' || order.status === 'REFUNDED' || order.status === 'CLOSED') && (
                        <span className="inline-flex items-center gap-1 rounded-pill bg-surface-soft px-2.5 py-1 text-xs font-semibold text-ink-muted">
                          <AppIcon name="ri-checkbox-circle-line" size="xs" /> 库存已释放
                        </span>
                      )}
                    </div>
                  </div>
                </section>
              )
            })}
          </div>
        )}

        {total > pageSize && (
          <div className="apple-group mt-6 flex items-center justify-between px-4 py-3 text-sm">
            <span className="text-ink-muted tabular-nums">
              共 {total} 笔订单 · 第 {pageNum} / {totalPages} 页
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
        open={cancelTarget !== null}
        onOpenChange={(open) => {
          if (!open) setCancelTarget(null)
        }}
        title={cancelTarget?.status === 'PAID' ? '确认申请退款？' : '确认取消订单？'}
        description={
          cancelTarget
            ? `确定要对订单 ${cancelTarget.orderNo} ${
                cancelTarget.status === 'PAID' ? '申请退款' : '取消'
              }吗？系统将在同一事务内自动回补对应的门票或房型库存。`
            : undefined
        }
        confirmText={cancelTarget?.status === 'PAID' ? '确认退款' : '确认取消订单'}
        tone="danger"
        loading={Boolean(cancelTarget && actingId === String(cancelTarget.id))}
        onConfirm={handleConfirmCancel}
      />
    </div>
  )
}
