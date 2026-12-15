import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import HistoryList from '@/components/plan/HistoryList'
import TripStickyBar from '@/components/result/TripStickyBar'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { TechDisclosure } from '@/components/ui/tech-disclosure'
import type { LocalHistoryEntry } from '@/lib/history'
import type { TripPlan } from '@/types/trip'

const samplePlan: TripPlan = {
  city: '杭州',
  cities: ['杭州'],
  start_date: '2027-03-01',
  end_date: '2027-03-02',
  days: [
    { date: '2027-03-01', day_index: 0, description: '', transportation: '', accommodation: '', attractions: [], meals: [] },
  ],
  weather_info: [],
  overall_suggestions: '',
}

describe('UI 交互与辅助组件', () => {
  it('ConfirmDialog 支持确认和取消操作', async () => {
    const onConfirm = vi.fn()
    const onOpenChange = vi.fn()

    const { rerender } = render(
      <ConfirmDialog
        open={true}
        onOpenChange={onOpenChange}
        title="确认删除行程？"
        description="删除后无法恢复"
        confirmText="确认删除"
        tone="danger"
        onConfirm={onConfirm}
      />
    )

    expect(screen.getByText('确认删除行程？')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: '取消' }))
    expect(onConfirm).not.toHaveBeenCalled()
    expect(onOpenChange).toHaveBeenCalledWith(false)

    rerender(
      <ConfirmDialog
        open={true}
        onOpenChange={onOpenChange}
        title="确认删除行程？"
        confirmText="确认删除"
        tone="danger"
        onConfirm={onConfirm}
      />
    )

    fireEvent.click(screen.getByRole('button', { name: '确认删除' }))
    await waitFor(() => expect(onConfirm).toHaveBeenCalledTimes(1))
  })

  it('TechDisclosure 默认折叠展示技术摘要与明细项', () => {
    const { container } = render(<TechDisclosure label="技术实现" items={['MySQL 持久化', 'Redis 缓存']} />)
    const details = container.querySelector('details')
    expect(details).toBeTruthy()
    expect(details?.hasAttribute('open')).toBe(false)
    expect(screen.getByText('技术实现')).toBeTruthy()
    expect(screen.getByText('MySQL 持久化')).toBeTruthy()
    expect(screen.getByText('Redis 缓存')).toBeTruthy()
  })

  it('TripStickyBar 通过「导出与分享」下拉菜单触发导出和复制回调', () => {
    const onExport = vi.fn()
    const onExportMarkdown = vi.fn()
    const onCopyMarkdown = vi.fn()

    render(
      <TripStickyBar
        plan={samplePlan}
        targetBudget={null}
        planModeLabel="AI 智能规划"
        strategyUsed="ai-free"
        editMode={false}
        adjusting={false}
        onBack={() => undefined}
        onStartEdit={() => undefined}
        onSave={() => undefined}
        onCancel={() => undefined}
        onExport={onExport}
        onExportMarkdown={onExportMarkdown}
        onCopyMarkdown={onCopyMarkdown}
        onShowBudget={() => undefined}
      />
    )

    fireEvent.click(screen.getByRole('button', { name: /导出与分享/ }))
    expect(screen.getByRole('menuitem', { name: /复制分享文本/ })).toBeTruthy()
    expect(screen.getByRole('menuitem', { name: /导出攻略 \(\.md\)/ })).toBeTruthy()
    expect(screen.getByRole('menuitem', { name: /导出 JSON 数据/ })).toBeTruthy()

    fireEvent.click(screen.getByRole('menuitem', { name: /导出攻略 \(\.md\)/ }))
    expect(onExportMarkdown).toHaveBeenCalledTimes(1)
  })

  it('HistoryList 支持单条删除与带确认弹窗的一键清空', async () => {
    const onOpen = vi.fn()
    const onRemove = vi.fn()
    const onClear = vi.fn()
    const entries: LocalHistoryEntry[] = [
      {
        plan_id: 'p-1',
        city: '杭州',
        cities: ['杭州'],
        start_date: '2027-03-01',
        end_date: '2027-03-02',
        travel_days: 2,
        updated_at: '2027-02-01T10:00:00.000Z',
        plan: samplePlan,
        plan_message: 'AI 智能规划',
        target_budget: 2000,
        mode: 'autonomous',
      },
    ]

    render(<HistoryList entries={entries} onOpen={onOpen} onRemove={onRemove} onClear={onClear} />)

    fireEvent.click(screen.getByRole('button', { name: '移除 杭州 历史记录' }))
    expect(onRemove).toHaveBeenCalledWith('p-1')
    expect(onOpen).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: '清空记录' }))
    expect(screen.getByText('清空本地规划历史？')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: '确认清空' }))
    await waitFor(() => expect(onClear).toHaveBeenCalledTimes(1))
  })
})
