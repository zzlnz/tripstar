// 时间轴时间调控工具：HH:mm 解析、格式化、平移与区间校验。

const CLOCK_PATTERN = /^(\d{1,2}):(\d{2})$/

/** 解析 HH:mm 为当天分钟数；非法或越界返回 null。 */
export const parseClock = (value?: string | null): number | null => {
  if (!value) return null
  const match = value.trim().match(CLOCK_PATTERN)
  if (!match) return null
  const hours = Number(match[1])
  const minutes = Number(match[2])
  if (!Number.isFinite(hours) || !Number.isFinite(minutes)) return null
  if (hours < 0 || hours > 23 || minutes < 0 || minutes > 59) return null
  return hours * 60 + minutes
}

/** 分钟数格式化为 HH:mm，自动收缩到 00:00–23:59。 */
export const formatClock = (totalMinutes: number): string => {
  const safe = Math.max(0, Math.min(23 * 60 + 59, Math.round(totalMinutes)))
  const hours = String(Math.floor(safe / 60)).padStart(2, '0')
  const minutes = String(safe % 60).padStart(2, '0')
  return `${hours}:${minutes}`
}

/** 在 HH:mm 上平移分钟数；越界返回 null，由调用方决定跳过还是截断。 */
export const shiftClock = (value: string, deltaMinutes: number): string | null => {
  const minutes = parseClock(value)
  if (minutes === null) return null
  const next = minutes + deltaMinutes
  if (next < 0 || next > 23 * 60 + 59) return null
  return formatClock(next)
}

/** 把任意时间字符串规范成 HH:mm；无效返回空串。 */
export const safeClock = (value?: string | null): string => {
  const minutes = parseClock(value)
  return minutes === null ? '' : formatClock(minutes)
}

/** 计算起止时间跨度（分钟）；结束不晚于开始视为非法。 */
export const clockDuration = (start: string, end: string): number | null => {
  const startMinutes = parseClock(start)
  const endMinutes = parseClock(end)
  if (startMinutes === null || endMinutes === null) return null
  const diff = endMinutes - startMinutes
  return diff > 0 ? diff : null
}

/** 按开始时间 + 时长推算结束时间。 */
export const endFromDuration = (start: string, durationMinutes: number): string | null => {
  const startMinutes = parseClock(start)
  if (startMinutes === null || !Number.isFinite(durationMinutes) || durationMinutes <= 0) return null
  const endMinutes = startMinutes + durationMinutes
  if (endMinutes > 23 * 60 + 59) return null
  return formatClock(endMinutes)
}

/** 中文时长文案：90 → 1 小时 30 分钟。 */
export const formatDurationCN = (minutes: number | null | undefined): string => {
  if (minutes == null || !Number.isFinite(minutes) || minutes <= 0) return '—'
  const safe = Math.round(minutes)
  const hours = Math.floor(safe / 60)
  const rest = safe % 60
  if (hours <= 0) return `${rest} 分钟`
  if (rest === 0) return `${hours} 小时`
  return `${hours} 小时 ${rest} 分钟`
}

/** 起止时间是否合法：都有值、结束晚于开始且游览时长不少于 15 分钟。 */
export const validateTimeRange = (
  start: string,
  end: string
): { ok: boolean; duration: number | null; message: string } => {
  const startMinutes = parseClock(start)
  const endMinutes = parseClock(end)
  if (startMinutes === null) return { ok: false, duration: null, message: '开始时间格式应为 HH:mm' }
  if (endMinutes === null) return { ok: false, duration: null, message: '结束时间格式应为 HH:mm' }
  if (endMinutes <= startMinutes) {
    return { ok: false, duration: null, message: '结束时间需要晚于开始时间' }
  }
  const duration = endMinutes - startMinutes
  if (duration < 15) {
    return { ok: false, duration, message: '游玩时长建议不少于 15 分钟' }
  }
  return { ok: true, duration, message: '' }
}

/** 单点时间是否为合法 HH:mm。 */
export const isValidClock = (value: string): boolean => parseClock(value) !== null