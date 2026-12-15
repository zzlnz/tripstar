import { useEffect, useRef, useState, type KeyboardEvent } from 'react'
import { Input } from '@/components/ui/form'

interface DayCountInputProps {
  value: number
  onChange: (value: number) => void
  min?: number
  max?: number
  id?: string
  className?: string
  ariaLabel?: string
}

/**
 * 天数输入框：内部维护一份可清空的字符串草稿，失焦时才归一化。
 *
 * 之所以不用受控的 `type="number"` + `Number(x) || 1`：
 * 删掉最后一位时值为空字符串，`Number('') || 1` 会立刻回填 1，
 * 导致“7 删不干净、永远留个 1”，无法直接改成 10。
 */
export default function DayCountInput({
  value,
  onChange,
  min = 1,
  max = 15,
  id,
  className,
  ariaLabel,
}: DayCountInputProps) {
  const [text, setText] = useState(() => String(value))
  const focusedRef = useRef(false)

  // 外部值变化（切换草稿、从想去清单带入城市等）才同步显示，输入过程中不打断
  useEffect(() => {
    if (!focusedRef.current) setText(String(value))
  }, [value])

  const clamp = (num: number) => Math.min(max, Math.max(min, num))
  const maxDigits = String(max).length

  const handleChange = (raw: string) => {
    const digits = raw.replace(/\D/g, '').slice(0, maxDigits)
    setText(digits)
    // 清空是合法中间态：只更新显示，不写回状态，等用户继续输入
    if (!digits) return
    const next = clamp(Number(digits))
    if (next !== value) onChange(next)
  }

  const handleBlur = () => {
    focusedRef.current = false
    if (!text) {
      // 清空后直接离开：还原上一个合法天数，避免出现 0 天或空值
      setText(String(value))
      return
    }
    const next = clamp(Number(text))
    setText(String(next))
    if (next !== value) onChange(next)
  }

  // 保留数字输入框原有的 ↑/↓ 步进手感
  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return
    event.preventDefault()
    const base = Number(text) || value
    const next = clamp(base + (event.key === 'ArrowUp' ? 1 : -1))
    setText(String(next))
    if (next !== value) onChange(next)
  }

  return (
    <Input
      id={id}
      type="text"
      inputMode="numeric"
      autoComplete="off"
      value={text}
      onFocus={() => {
        focusedRef.current = true
      }}
      onChange={(event) => handleChange(event.target.value)}
      onBlur={handleBlur}
      onKeyDown={handleKeyDown}
      aria-label={ariaLabel}
      className={className}
    />
  )
}