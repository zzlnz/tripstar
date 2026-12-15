import { useCallback, useEffect, useState } from 'react'

export type ThemePreference = 'system' | 'light' | 'dark'
export type ResolvedTheme = 'light' | 'dark'

const STORAGE_KEY = 'tripstar-color-scheme'
const THEME_EVENT = 'tripstar:theme-change'

const getSystemTheme = (): ResolvedTheme => {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return 'light'
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'
}

export const getStoredThemePreference = (): ThemePreference => {
  if (typeof window === 'undefined') return 'system'
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY)
    if (raw === 'light' || raw === 'dark') return raw
  } catch {
    // 忽略隐私模式或存储受限错误
  }
  return 'system'
}

export const resolveTheme = (pref: ThemePreference): ResolvedTheme =>
  pref === 'system' ? getSystemTheme() : pref

const syncDomTheme = (pref: ThemePreference): ResolvedTheme => {
  const resolved = resolveTheme(pref)
  if (typeof document !== 'undefined') {
    const meta = document.querySelector('meta[name="color-scheme"]')
    if (meta) {
      meta.setAttribute('content', pref === 'system' ? 'light dark' : pref)
    }
    document.documentElement.setAttribute('data-theme', resolved)
  }
  return resolved
}

export const setThemePreference = (pref: ThemePreference): ResolvedTheme => {
  try {
    if (pref === 'system') {
      window.localStorage.removeItem(STORAGE_KEY)
    } else {
      window.localStorage.setItem(STORAGE_KEY, pref)
    }
  } catch {
    // 存储受限时仍立即应用到页面
  }
  const resolved = syncDomTheme(pref)
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent(THEME_EVENT, { detail: { preference: pref, resolved } }))
  }
  return resolved
}

/**
 * 导航栏快捷二态切换：
 * 目标态 = 当前呈现态的反面；若目标态恰好与系统当前偏好一致，则移除存储覆盖恢复「跟随系统」，
 * 否则显式存储目标态覆盖。
 */
export const toggleQuickTheme = (): ResolvedTheme => {
  const currentPref = getStoredThemePreference()
  const currentRendered = resolveTheme(currentPref)
  const target: ResolvedTheme = currentRendered === 'dark' ? 'light' : 'dark'
  const systemNow = getSystemTheme()
  if (target === systemNow) {
    return setThemePreference('system')
  }
  return setThemePreference(target)
}

export function useTheme() {
  const [preference, setPreferenceState] = useState<ThemePreference>(() => getStoredThemePreference())
  const [resolvedTheme, setResolvedTheme] = useState<ResolvedTheme>(() =>
    resolveTheme(getStoredThemePreference())
  )

  useEffect(() => {
    setResolvedTheme(syncDomTheme(preference))
  }, [preference])

  useEffect(() => {
    if (typeof window === 'undefined') return

    const mql =
      typeof window.matchMedia === 'function'
        ? window.matchMedia('(prefers-color-scheme: dark)')
        : null

    const handleSystemChange = () => {
      const pref = getStoredThemePreference()
      setPreferenceState(pref)
      setResolvedTheme(syncDomTheme(pref))
    }

    const handleStorage = (e: StorageEvent) => {
      if (e.key && e.key !== STORAGE_KEY) return
      const pref = getStoredThemePreference()
      setPreferenceState(pref)
      setResolvedTheme(syncDomTheme(pref))
    }

    const handleCustomEvent = () => {
      const pref = getStoredThemePreference()
      setPreferenceState(pref)
      setResolvedTheme(resolveTheme(pref))
    }

    mql?.addEventListener?.('change', handleSystemChange)
    window.addEventListener('storage', handleStorage)
    window.addEventListener(THEME_EVENT, handleCustomEvent)
    return () => {
      mql?.removeEventListener?.('change', handleSystemChange)
      window.removeEventListener('storage', handleStorage)
      window.removeEventListener(THEME_EVENT, handleCustomEvent)
    }
  }, [])

  const setPreference = useCallback((next: ThemePreference) => {
    const resolved = setThemePreference(next)
    setPreferenceState(next)
    setResolvedTheme(resolved)
  }, [])

  const toggle = useCallback(() => {
    const resolved = toggleQuickTheme()
    setPreferenceState(getStoredThemePreference())
    setResolvedTheme(resolved)
  }, [])

  return {
    preference,
    resolvedTheme,
    systemTheme: getSystemTheme(),
    isDark: resolvedTheme === 'dark',
    setPreference,
    toggle,
  }
}
