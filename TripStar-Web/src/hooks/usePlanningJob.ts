import { useCallback, useEffect, useRef, useState } from 'react'
import { cancelPlanningJob, getPlanningJob, planningJobEventsUrl } from '@/lib/api'
import { saveJobId } from '@/lib/session'
import type { JobSnapshot, PlanningEvent, PlanningStage } from '@/types/planning'

interface UsePlanningJobOptions {
  onCompleted?: (snapshot: JobSnapshot) => void
  onFailed?: (message: string, snapshot: JobSnapshot | null) => void
}

export type PlanningTransportMode = 'idle' | 'sse' | 'polling'

const SSE_HEALTH_POLL_MS = 5000
const FALLBACK_POLL_MS = 1500

/**
 * v2 任务跟踪：SSE 实时流为主通道 + GET 快照自适应轮询兜底。
 *
 * - SSE 建连后监听 `stage`（按 seq 去重）、`ping`（心跳保活）与 `done`（终态即时拉取最终快照）；
 * - SSE 正常在线时，轮询自动降频至 5000ms 仅作健康兜底；
 * - 若代理不支持或 SSE 断线，立即降级至 1500ms 高频轮询，保证任务永不卡死。
 */
export const usePlanningJob = (options: UsePlanningJobOptions = {}) => {
  const optionsRef = useRef(options)
  optionsRef.current = options

  const [jobId, setJobId] = useState('')
  const [snapshot, setSnapshot] = useState<JobSnapshot | null>(null)
  const [stage, setStage] = useState<PlanningStage>('QUEUED')
  const [progress, setProgress] = useState(0)
  const [message, setMessage] = useState('任务已创建')
  const [events, setEvents] = useState<PlanningEvent[]>([])
  const [running, setRunning] = useState(false)
  const [error, setError] = useState('')
  const [transportMode, setTransportMode] = useState<PlanningTransportMode>('idle')

  const activeJobRef = useRef('')
  const finishedRef = useRef('')
  const mountedRef = useRef(true)
  const pollTimerRef = useRef<number | null>(null)
  const pollBusyRef = useRef(false)
  const esRef = useRef<EventSource | null>(null)
  const lastSeqRef = useRef(0)

  const clearPollTimer = useCallback(() => {
    if (pollTimerRef.current != null) {
      window.clearInterval(pollTimerRef.current)
      pollTimerRef.current = null
    }
    pollBusyRef.current = false
  }, [])

  const stopAll = useCallback(() => {
    clearPollTimer()
    if (esRef.current) {
      esRef.current.close()
      esRef.current = null
    }
  }, [clearPollTimer])

  const applySnapshot = useCallback(
    (snap: JobSnapshot) => {
      if (!mountedRef.current || snap.job_id !== activeJobRef.current) return
      setSnapshot(snap)
      setStage(snap.stage)
      setProgress(snap.progress)
      setMessage(snap.message || '')

      const terminal = snap.status === 'completed' || snap.stage === 'COMPLETED'
      const failed = snap.status === 'failed' || snap.stage === 'FAILED'

      if (terminal) {
        if (finishedRef.current === snap.job_id) return
        finishedRef.current = snap.job_id
        stopAll()
        setRunning(false)
        setTransportMode('idle')
        optionsRef.current.onCompleted?.(snap)
        return
      }
      if (failed) {
        if (finishedRef.current === snap.job_id) return
        finishedRef.current = snap.job_id
        stopAll()
        setRunning(false)
        setTransportMode('idle')
        const reason = snap.error || snap.message || '规划失败，请稍后重试'
        setError(reason)
        optionsRef.current.onFailed?.(reason, snap)
      }
    },
    [stopAll]
  )

  const refresh = useCallback(
    async (id: string) => {
      try {
        const snap = await getPlanningJob(id)
        applySnapshot(snap)
        return snap
      } catch (err: any) {
        if (mountedRef.current && id === activeJobRef.current) {
          setError(err?.message || '查询任务失败')
        }
        return null
      }
    },
    [applySnapshot]
  )

  const startPolling = useCallback(
    (id: string, intervalMs: number) => {
      clearPollTimer()
      pollTimerRef.current = window.setInterval(async () => {
        if (pollBusyRef.current) return
        pollBusyRef.current = true
        try {
          if (activeJobRef.current !== id) return
          const snap = await getPlanningJob(id)
          applySnapshot(snap)
        } catch (err: any) {
          if (mountedRef.current && activeJobRef.current === id) {
            setError(err?.message || '查询任务失败')
          }
        } finally {
          pollBusyRef.current = false
        }
      }, intervalMs)
    },
    [applySnapshot, clearPollTimer]
  )

  const beginStream = useCallback(
    (id: string): boolean => {
      if (typeof window === 'undefined' || typeof EventSource === 'undefined') return false
      try {
        const es = new EventSource(planningJobEventsUrl(id))
        esRef.current = es
        setTransportMode('sse')
        es.onopen = () => {
          if (activeJobRef.current === id && mountedRef.current) {
            setTransportMode('sse')
          }
        }
        es.addEventListener('stage', (event: MessageEvent) => {
          try {
            const data = JSON.parse(event.data) as PlanningEvent
            if (activeJobRef.current !== id || !mountedRef.current) return
            if (typeof data.seq === 'number' && data.seq <= lastSeqRef.current) return
            if (typeof data.seq === 'number') {
              lastSeqRef.current = data.seq
            }
            setTransportMode('sse')
            setStage(data.stage)
            setProgress(data.progress)
            setMessage(data.message)
            setEvents((prev) => [...prev.slice(-19), data])
          } catch {
            // 单条事件解析失败不影响轮询兜底。
          }
        })
        es.addEventListener('ping', () => {
          if (activeJobRef.current === id && mountedRef.current) {
            setTransportMode('sse')
          }
        })
        es.addEventListener('done', () => {
          if (activeJobRef.current !== id || !mountedRef.current) return
          es.close()
          if (esRef.current === es) esRef.current = null
          void refresh(id)
        })
        es.onerror = () => {
          // 代理不支持 SSE 或断线时立即切回高频轮询兜底。
          es.close()
          if (esRef.current === es) esRef.current = null
          if (activeJobRef.current === id && finishedRef.current !== id && mountedRef.current) {
            setTransportMode('polling')
            startPolling(id, FALLBACK_POLL_MS)
          }
        }
        return true
      } catch {
        return false
      }
    },
    [refresh, startPolling]
  )

  const track = useCallback(
    (id: string) => {
      if (!id) return
      stopAll()
      activeJobRef.current = id
      finishedRef.current = ''
      lastSeqRef.current = 0
      setJobId(id)
      setSnapshot(null)
      setStage('QUEUED')
      setProgress(0)
      setMessage('任务已创建')
      setEvents([])
      setError('')
      setRunning(true)
      saveJobId(id)

      const sseStarted = beginStream(id)
      if (!sseStarted) {
        setTransportMode('polling')
      }
      startPolling(id, sseStarted ? SSE_HEALTH_POLL_MS : FALLBACK_POLL_MS)
      void refresh(id)
    },
    [beginStream, refresh, startPolling, stopAll]
  )

  const reset = useCallback(() => {
    const prevId = activeJobRef.current
    const wasActive = Boolean(prevId && finishedRef.current !== prevId)
    stopAll()
    activeJobRef.current = ''
    finishedRef.current = ''
    lastSeqRef.current = 0
    setJobId('')
    setSnapshot(null)
    setStage('QUEUED')
    setProgress(0)
    setMessage('')
    setEvents([])
    setRunning(false)
    setError('')
    setTransportMode('idle')
    saveJobId('')
    if (wasActive && typeof cancelPlanningJob === 'function') {
      void cancelPlanningJob(prevId)
    }
  }, [stopAll])

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      stopAll()
    }
  }, [stopAll])

  return {
    jobId,
    snapshot,
    stage,
    progress,
    message,
    events,
    running,
    error,
    transportMode,
    track,
    refresh,
    reset,
  }
}
