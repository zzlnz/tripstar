import { cn } from '@/lib/utils'

/** 基础骨架块，遵循 prefers-reduced-motion 降级静态展示。 */
export function Skeleton({ className }: { className?: string }) {
  return <div aria-hidden="true" className={cn('tj-skeleton rounded-md bg-surface-soft', className)} />
}

/** 卡片网格骨架屏（适用于 POI 浏览与我的行程列表）。 */
export function CardGridSkeleton({ count = 6, columns = 3 }: { count?: number; columns?: 2 | 3 }) {
  return (
    <div
      role="status"
      aria-label="正在加载列表"
      className={cn(
        'grid grid-cols-1 gap-4',
        columns === 2 ? 'md:grid-cols-2' : 'md:grid-cols-2 lg:grid-cols-3'
      )}
    >
      {Array.from({ length: count }).map((_, idx) => (
        <div key={idx} className="apple-card overflow-hidden p-4">
          <Skeleton className="mb-3 h-32 w-full rounded-lg" />
          <div className="flex items-center gap-2">
            <Skeleton className="h-5 w-14 rounded-pill" />
            <Skeleton className="h-5 w-12 rounded-pill" />
          </div>
          <Skeleton className="mt-2.5 h-5 w-3/4" />
          <Skeleton className="mt-2 h-3.5 w-1/2" />
          <Skeleton className="mt-3 h-4 w-full" />
          <div className="mt-4 flex items-center justify-between border-t border-line pt-3">
            <Skeleton className="h-5 w-16" />
            <div className="flex gap-2">
              <Skeleton className="h-8 w-16 rounded-md" />
              <Skeleton className="h-8 w-14 rounded-md" />
            </div>
          </div>
        </div>
      ))}
    </div>
  )
}

/** 订单列表骨架屏。 */
export function OrderListSkeleton({ count = 3 }: { count?: number }) {
  return (
    <div role="status" aria-label="正在加载订单" className="space-y-4">
      {Array.from({ length: count }).map((_, idx) => (
        <div key={idx} className="apple-card p-5">
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-line pb-3">
            <div className="flex items-center gap-2">
              <Skeleton className="h-4 w-36" />
              <Skeleton className="h-5 w-24 rounded-pill" />
            </div>
            <Skeleton className="h-3.5 w-40" />
          </div>
          <div className="mt-3 space-y-2.5">
            <div className="flex items-center justify-between">
              <Skeleton className="h-4 w-56" />
              <Skeleton className="h-4 w-20" />
            </div>
            <div className="flex items-center justify-between">
              <Skeleton className="h-4 w-48" />
              <Skeleton className="h-4 w-16" />
            </div>
          </div>
          <div className="mt-4 flex items-center justify-between border-t border-line pt-3">
            <Skeleton className="h-3.5 w-44" />
            <Skeleton className="h-8 w-28" />
          </div>
        </div>
      ))}
    </div>
  )
}

/** 结果页首屏双栏骨架。 */
export function ResultPageSkeleton() {
  return (
    <div role="status" aria-label="正在加载行程结果" className="mx-auto max-w-[1380px] px-6 py-5">
      <div className="apple-card mb-5 flex flex-wrap items-center justify-between gap-3 px-5 py-3.5">
        <div className="space-y-2">
          <Skeleton className="h-6 w-56" />
          <Skeleton className="h-4 w-40" />
        </div>
        <div className="flex gap-2">
          <Skeleton className="h-8 w-24 rounded-md" />
          <Skeleton className="h-8 w-24 rounded-md" />
          <Skeleton className="h-8 w-20 rounded-md" />
        </div>
      </div>

      <div className="grid gap-5 lg:grid-cols-[minmax(0,1.35fr)_minmax(360px,1fr)]">
        <div className="space-y-4">
          <div className="flex gap-2">
            <Skeleton className="h-12 w-28 rounded-lg" />
            <Skeleton className="h-12 w-28 rounded-lg" />
          </div>
          <div className="apple-card p-4">
            <Skeleton className="h-5 w-48" />
            <Skeleton className="mt-2 h-4 w-full" />
          </div>
          {[0, 1, 2].map((i) => (
            <div key={i} className="apple-card p-4">
              <Skeleton className="h-5 w-40" />
              <Skeleton className="mt-2 h-4 w-5/6" />
              <Skeleton className="mt-3 h-7 w-48" />
            </div>
          ))}
        </div>
        <div className="apple-card p-4">
          <div className="mb-3 flex gap-2">
            <Skeleton className="h-8 flex-1 rounded-md" />
            <Skeleton className="h-8 flex-1 rounded-md" />
            <Skeleton className="h-8 flex-1 rounded-md" />
          </div>
          <Skeleton className="h-[420px] w-full rounded-lg" />
        </div>
      </div>
    </div>
  )
}
