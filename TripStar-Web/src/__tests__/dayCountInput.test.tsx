import { useState } from 'react'
import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import DayCountInput from '@/components/plan/DayCountInput'

function Harness({ initial = 7, min = 1, max = 15 }: { initial?: number; min?: number; max?: number }) {
  const [days, setDays] = useState(initial)
  return (
    <div>
      <DayCountInput value={days} min={min} max={max} onChange={setDays} ariaLabel="游玩天数" />
      <output data-testid="days">{days}</output>
    </div>
  )
}

const renderHarness = (props: { initial?: number; min?: number; max?: number } = {}) => {
  render(<Harness {...props} />)
  const input = screen.getByLabelText('游玩天数') as HTMLInputElement
  fireEvent.focus(input)
  return input
}

describe('DayCountInput 天数输入', () => {
  it('删掉最后一位后保持为空，不会立刻回填 1', () => {
    const input = renderHarness()

    fireEvent.change(input, { target: { value: '' } })

    expect(input.value).toBe('')
    // 中间态不写回业务状态，避免“7 删不干净、总留个 1”
    expect(screen.getByTestId('days').textContent).toBe('7')
  })

  it('清空后可以直接输入 10（7 → 10）', () => {
    const input = renderHarness()

    fireEvent.change(input, { target: { value: '' } })
    fireEvent.change(input, { target: { value: '1' } })
    fireEvent.change(input, { target: { value: '10' } })

    expect(input.value).toBe('10')
    expect(screen.getByTestId('days').textContent).toBe('10')
  })

  it('失焦时把越界值收敛到上下限', () => {
    const input = renderHarness()

    fireEvent.change(input, { target: { value: '99' } })
    fireEvent.blur(input)
    expect(input.value).toBe('15')
    expect(screen.getByTestId('days').textContent).toBe('15')

    fireEvent.focus(input)
    fireEvent.change(input, { target: { value: '0' } })
    fireEvent.blur(input)
    expect(input.value).toBe('1')
    expect(screen.getByTestId('days').textContent).toBe('1')
  })

  it('清空后直接失焦会还原上一个合法天数', () => {
    const input = renderHarness()

    fireEvent.change(input, { target: { value: '' } })
    fireEvent.blur(input)

    expect(input.value).toBe('7')
    expect(screen.getByTestId('days').textContent).toBe('7')
  })

  it('过滤非数字字符并按上限截断', () => {
    const input = renderHarness()

    fireEvent.change(input, { target: { value: '1a2' } })
    expect(input.value).toBe('12')

    fireEvent.change(input, { target: { value: '123' } })
    expect(input.value).toBe('12')
  })

  it('支持上下方向键步进并限制在上下限内', () => {
    const input = renderHarness({ initial: 1 })

    fireEvent.keyDown(input, { key: 'ArrowDown' })
    expect(input.value).toBe('1')
    expect(screen.getByTestId('days').textContent).toBe('1')

    fireEvent.keyDown(input, { key: 'ArrowUp' })
    expect(input.value).toBe('2')
    expect(screen.getByTestId('days').textContent).toBe('2')
  })
})