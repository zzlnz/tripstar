import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { usePlanningJob } from '@/hooks/usePlanningJob'
import type { JobSnapshot } from '@/types/planning'

const apiMocks = vi.hoisted(() => ({
  getPlanningJob: vi.fn(),
  cancelPlanningJob: vi.fn().mockResolvedValue(undefined),
  issuePlanningEventsTicket: vi.fn(),
}))

vi.mock('@/lib/api', () => ({
  getPlanningJob: apiMocks.getPlanningJob,
  cancelPlanningJob: apiMocks.cancelPlanningJob,
  issuePlanningEventsTicket: apiMocks.issuePlanningEventsTicket,
  planningJobEventsUrl: (jobId: string, ticket?: string, lastEventId?: number) => {
    const params = new URLSearchParams()
    if (ticket) params.set('ticket', ticket)
    if (typeof lastEventId === 'number' && lastEventId > 0) params.set('lastEventId', String(lastEventId))
    const qs = params.toString()
    return qs
      ? `http://test.local/jobs/${jobId}/events?${qs}`
      : `http://test.local/jobs/${jobId}/events`
  },
}))

vi.mock('@/lib/session', () => ({
  saveJobId: vi.fn(),
}))

class FakeEventSource {
  static instances: FakeEventSource[] = []
  url: string
  closed = false
  onerror: (() => void) | null = null
  private listeners = new Map<string, (event: MessageEvent) => void>()

  constructor(url: string) {
    this.url = url
    FakeEventSource.instances.push(this)
  }

  addEventListener(type: string, listener: (event: MessageEvent) => void) {
    this.listeners.set(type, listener)
  }

  emit(type: string, payload: unknown) {
    this.listeners.get(type)?.({ data: JSON.stringify(payload) } as MessageEvent)
  }

  close() {
    this.closed = true
  }
}

const runningSnapshot = (stage: JobSnapshot['stage'], progress: number): JobSnapshot => ({
  job_id: 'job-1',
  session_id: 'session-1',
  stage,
  status: 'running',
  progress,
  message: '进行中',
  plan: null,
  plan_id: null,
  review: null,
  strategy_used: '',
  risk_notes: [],
  trace: [],
  error: null,
})

const completedSnapshot = (): JobSnapshot => ({
  ...runningSnapshot('COMPLETED', 100),
  status: 'completed',
  message: '行程已生成',
  plan: { city: '北京', days: [] } as unknown as JobSnapshot['plan'],
  plan_id: 'plan-1',
})

describe('usePlanningJob', () => {
  beforeEach(() => {
    apiMocks.getPlanningJob.mockReset()
    apiMocks.cancelPlanningJob.mockClear()
    apiMocks.issuePlanningEventsTicket.mockReset()
    apiMocks.issuePlanningEventsTicket.mockResolvedValue({
      ticket: 'tkt-once-1',
      expires_in_seconds: 30,
    })
    FakeEventSource.instances = []
    vi.stubGlobal('EventSource', FakeEventSource)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('合并 SSE 阶段事件并在完成后触发 onCompleted', async () => {
    apiMocks.getPlanningJob.mockResolvedValue(runningSnapshot('PLANNING', 30))
    const onCompleted = vi.fn()
    const { result, unmount } = renderHook(() => usePlanningJob({ onCompleted }))

    act(() => result.current.track('job-1'))
    await waitFor(() => expect(result.current.stage).toBe('PLANNING'))
    await waitFor(() => expect(FakeEventSource.instances).toHaveLength(1))
    expect(result.current.running).toBe(true)
    expect(apiMocks.issuePlanningEventsTicket).toHaveBeenCalledWith('job-1')
    expect(FakeEventSource.instances[0].url).toBe('http://test.local/jobs/job-1/events?ticket=tkt-once-1')

    act(() => {
      FakeEventSource.instances[0].emit('stage', {
        jobId: 'job-1',
        seq: 2,
        stage: 'REVIEWING',
        status: 'running',
        message: 'AI 正在审核路线',
        progress: 62,
        elapsed_ms: 1200,
        detail: {},
      })
      // 重复 seq 事件应被自动去重
      FakeEventSource.instances[0].emit('stage', {
        jobId: 'job-1',
        seq: 2,
        stage: 'REVIEWING',
        status: 'running',
        message: '重复推送不应入队',
        progress: 62,
        elapsed_ms: 1200,
        detail: {},
      })
    })
    expect(result.current.transportMode).toBe('sse')
    expect(result.current.stage).toBe('REVIEWING')
    expect(result.current.progress).toBe(62)
    expect(result.current.events).toHaveLength(1)

    // 收到 SSE done 终态事件应立刻拉取最终快照并触发 onCompleted
    apiMocks.getPlanningJob.mockResolvedValue(completedSnapshot())
    act(() => {
      FakeEventSource.instances[0].emit('done', {
        jobId: 'job-1',
        stage: 'COMPLETED',
        status: 'completed',
      })
    })

    await waitFor(() => expect(onCompleted).toHaveBeenCalledTimes(1))
    expect(result.current.running).toBe(false)
    expect(result.current.transportMode).toBe('idle')
    expect(result.current.snapshot?.plan_id).toBe('plan-1')
    expect(FakeEventSource.instances[0].closed).toBe(true)
    unmount()
  })

  it('失败任务触发 onFailed 并暴露可读错误', async () => {
    apiMocks.getPlanningJob.mockResolvedValue({
      ...runningSnapshot('FAILED', 100),
      job_id: 'job-2',
      status: 'failed',
      error: '城市定位失败',
      message: '城市定位失败',
    } satisfies JobSnapshot)
    const onFailed = vi.fn()
    const { result, unmount } = renderHook(() => usePlanningJob({ onFailed }))

    act(() => result.current.track('job-2'))
    await waitFor(() => expect(onFailed).toHaveBeenCalledTimes(1))

    expect(result.current.running).toBe(false)
    expect(result.current.error).toContain('城市定位失败')
    unmount()
  })

  it('SSE 断开后先切轮询兜底，并重新领票携带 lastEventId 断点续连', async () => {
    apiMocks.issuePlanningEventsTicket
      .mockResolvedValueOnce({ ticket: 'tkt-1', expires_in_seconds: 30 })
      .mockResolvedValueOnce({ ticket: 'tkt-2', expires_in_seconds: 30 })
    apiMocks.getPlanningJob.mockResolvedValue({ ...runningSnapshot('PLANNING', 30), job_id: 'job-3' })
    const { result, unmount } = renderHook(() => usePlanningJob({}))

    act(() => result.current.track('job-3'))
    await waitFor(() => expect(result.current.stage).toBe('PLANNING'))
    await waitFor(() => expect(FakeEventSource.instances).toHaveLength(1))
    const callsBeforeError = apiMocks.getPlanningJob.mock.calls.length

    act(() => {
      FakeEventSource.instances[0].emit('stage', {
        jobId: 'job-3',
        seq: 2,
        stage: 'PLANNING',
        status: 'running',
        message: '阶段 2',
        progress: 40,
        elapsed_ms: 500,
        detail: {},
      })
      FakeEventSource.instances[0].onerror?.()
    })
    expect(FakeEventSource.instances[0].closed).toBe(true)
    expect(result.current.transportMode).toBe('polling')

    await waitFor(() => expect(FakeEventSource.instances).toHaveLength(2), { timeout: 2500 })
    expect(apiMocks.issuePlanningEventsTicket).toHaveBeenCalledTimes(2)
    expect(FakeEventSource.instances[1].url).toBe(
      'http://test.local/jobs/job-3/events?ticket=tkt-2&lastEventId=2'
    )

    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 1000))
    })
    expect(apiMocks.getPlanningJob.mock.calls.length).toBeGreaterThanOrEqual(callsBeforeError)
    unmount()
  })

  it('reset 时清空状态并取消进行中的后台任务', async () => {
    apiMocks.getPlanningJob.mockResolvedValue({ ...runningSnapshot('RESEARCHING', 8), job_id: 'job-cancel' })
    const { result, unmount } = renderHook(() => usePlanningJob({}))

    act(() => result.current.track('job-cancel'))
    await waitFor(() => expect(result.current.stage).toBe('RESEARCHING'))
    expect(result.current.running).toBe(true)

    act(() => result.current.reset())
    expect(result.current.running).toBe(false)
    expect(result.current.jobId).toBe('')
    expect(result.current.progress).toBe(0)
    expect(result.current.snapshot).toBeNull()
    expect(apiMocks.cancelPlanningJob).toHaveBeenCalledWith('job-cancel')
    unmount()
  })

  it('签发 SSE ticket 失败时不建立无凭证 EventSource 并降级为轮询', async () => {
    apiMocks.issuePlanningEventsTicket.mockRejectedValue(new Error('请先登录'))
    apiMocks.getPlanningJob.mockResolvedValue({ ...runningSnapshot('PLANNING', 25), job_id: 'job-no-ticket' })
    const { result, unmount } = renderHook(() => usePlanningJob({}))

    act(() => result.current.track('job-no-ticket'))
    await waitFor(() => expect(result.current.transportMode).toBe('polling'))
    expect(FakeEventSource.instances).toHaveLength(0)
    unmount()
  })
})
