import { describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen } from '@testing-library/react'
import QualityReviewCard from '@/components/result/QualityReviewCard'
import type { QualityReview } from '@/types/planning'

const sampleReview: QualityReview = {
  score: 86,
  dimensions: {
    feasibility: 88,
    reasonableness: 80,
    time_fit: 86,
    budget_fit: 95,
    adaptation: 86,
  },
  issues: [
    {
      code: 'SEASON_WEATHER_NOTE',
      severity: 'low',
      dayIndex: 0,
      target: '西湖风景名胜区',
      detail: '12 月气温较低，户外游览注意保暖',
      advice: '优先白天游览户外湖景',
    },
  ],
  verdict: 'pass',
  summary: '整体可行、预算充裕（77%）、必去已覆盖。',
  riskNotes: ['热门博物馆需提前预约'],
  status: 'ai',
}

describe('QualityReviewCard', () => {
  it('renders 5-dimension radar, progress bars, and toggles issues list', () => {
    const onToggle = vi.fn()
    const onOpenReact = vi.fn()

    render(
      <QualityReviewCard
        review={sampleReview}
        expanded={true}
        onToggleExpanded={onToggle}
        onOpenReact={onOpenReact}
      />
    )

    expect(screen.getByText('行程五维质量评估')).toBeTruthy()
    expect(screen.getByText(/综合 86 分 · 审核通过/)).toBeTruthy()
    expect(screen.getByLabelText('可行性得分').getAttribute('value')).toBe('88')
    expect(screen.getByLabelText('合理性得分').getAttribute('value')).toBe('80')
    expect(screen.getByLabelText('时间匹配得分').getAttribute('value')).toBe('86')
    expect(screen.getByLabelText('预算匹配得分').getAttribute('value')).toBe('95')
    expect(screen.getByLabelText('适配性得分').getAttribute('value')).toBe('86')
    expect(screen.getByRole('img', { name: /五维评分雷达图/ })).toBeTruthy()

    // 展开审核建议明细
    fireEvent.click(screen.getByRole('button', { name: /审核建议 1 项/ }))
    expect(screen.getByText(/12 月气温较低/)).toBeTruthy()
    expect(screen.getByText(/优先白天游览户外湖景/)).toBeTruthy()
    expect(screen.getByText(/热门博物馆需提前预约/)).toBeTruthy()

    // 触发 ReAct 一键优化
    fireEvent.click(screen.getByRole('button', { name: /ReAct 一键优化/ }))
    expect(onOpenReact).toHaveBeenCalledTimes(1)
  })

  it('renders live score delta and dispatches per-issue & all optimization callbacks', () => {
    const previousReview: QualityReview = {
      ...sampleReview,
      score: 74,
      dimensions: {
        feasibility: 68,
        reasonableness: 72,
        time_fit: 80,
        budget_fit: 88,
        adaptation: 70,
      },
    }
    const onOptimizeAll = vi.fn()
    const onOptimizeIssue = vi.fn()

    render(
      <QualityReviewCard
        review={sampleReview}
        previousReview={previousReview}
        expanded={true}
        onToggleExpanded={vi.fn()}
        onOpenReact={vi.fn()}
        onOptimizeAll={onOptimizeAll}
        onOptimizeIssue={onOptimizeIssue}
      />
    )

    expect(screen.getByText(/74 → 86（\+12 分）/)).toBeTruthy()
    expect(screen.getByText('+20')).toBeTruthy()
    expect(screen.getByText('+16')).toBeTruthy()

    fireEvent.click(screen.getByRole('button', { name: /审核建议 1 项/ }))
    fireEvent.click(screen.getByRole('button', { name: /交给 ReAct 修复/ }))
    expect(onOptimizeIssue).toHaveBeenCalledWith(sampleReview.issues[0])

    fireEvent.click(screen.getByRole('button', { name: /ReAct 一键优化/ }))
    expect(onOptimizeAll).toHaveBeenCalledTimes(1)
  })
})
