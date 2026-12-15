import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { usePlanningJob } from '@/hooks/usePlanningJob'
import type { JobSnapshot } from '@/types/planning'

const apiMocks = vi.hoisted(() => ({
  getPlanningJob: vi.fn(),
  cancelPlanningJob: vi.fn().mockResolvedValue(undefined),
}))

vi.mock('@/lib/api', () => ({
  getPlanningJob: apiMocks.getPlanningJob,
  cancelPlanningJob: apiMocks.cancelPlanningJob,
  planningJobEventsUrl: (jobId: string) => `http://test.local/jobs/${jobId}/events`,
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
    expect(result.current.running).toBe(true)
    expect(FakeEventSource.instances).toHaveLength(1)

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

  it('SSE 断开后仍靠轮询推进进度', async () => {
    apiMocks.getPlanningJob.mockResolvedValue({ ...runningSnapshot('PLANNING', 30), job_id: 'job-3' })
    const { result, unmount } = renderHook(() => usePlanningJob({}))

    act(() => result.current.track('job-3'))
    await waitFor(() => expect(result.current.stage).toBe('PLANNING'))
    const callsBeforeError = apiMocks.getPlanningJob.mock.calls.length

    act(() => {
      FakeEventSource.instances[0].onerror?.()
    })
    expect(FakeEventSource.instances[0].closed).toBe(true)
    expect(result.current.transportMode).toBe('polling')

    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 1800))
    })
    expect(apiMocks.getPlanningJob.mock.calls.length).toBeGreaterThan(callsBeforeError)
    expect(result.current.stage).toBe('PLANNING')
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
})
