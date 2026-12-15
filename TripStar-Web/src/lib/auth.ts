import { useCallback, useEffect, useState } from 'react'
import { AUTH_TOKEN_STORAGE_KEY, getAuthToken } from './http'
import { fetchCurrentUser, logoutApi } from './ssmApi'
import type { AuthResponse, UserProfile } from '@/types/ssm'

const USER_STORAGE_KEY = 'tripstar.auth.user'
const AUTH_CHANGED_EVENT = 'tripstar:auth-changed'

export const readStoredUser = (): UserProfile | null => {
  if (typeof window === 'undefined') return null
  const raw = window.localStorage.getItem(USER_STORAGE_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as UserProfile
  } catch {
    return null
  }
}

export const saveAuthSession = (auth: AuthResponse) => {
  window.localStorage.setItem(AUTH_TOKEN_STORAGE_KEY, auth.tokenValue)
  window.localStorage.setItem(USER_STORAGE_KEY, JSON.stringify(auth.user))
  window.dispatchEvent(new CustomEvent(AUTH_CHANGED_EVENT))
}

export const clearAuthSession = () => {
  window.localStorage.removeItem(AUTH_TOKEN_STORAGE_KEY)
  window.localStorage.removeItem(USER_STORAGE_KEY)
  window.dispatchEvent(new CustomEvent(AUTH_CHANGED_EVENT))
}

export const useAuth = () => {
  const [user, setUser] = useState<UserProfile | null>(() => (getAuthToken() ? readStoredUser() : null))
  const [loading, setLoading] = useState<boolean>(() => Boolean(getAuthToken()))

  const syncFromServer = useCallback(async () => {
    const token = getAuthToken()
    if (!token) {
      setUser(null)
      setLoading(false)
      return
    }
    try {
      const profile = await fetchCurrentUser()
      if (profile) {
        window.localStorage.setItem(USER_STORAGE_KEY, JSON.stringify(profile))
        setUser(profile)
      } else {
        clearAuthSession()
        setUser(null)
      }
    } catch {
      // 网络失败时先保留本地快照，避免误登出
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    syncFromServer()
    const handleChanged = () => {
      setUser(getAuthToken() ? readStoredUser() : null)
    }
    window.addEventListener(AUTH_CHANGED_EVENT, handleChanged)
    return () => window.removeEventListener(AUTH_CHANGED_EVENT, handleChanged)
  }, [syncFromServer])

  const logout = useCallback(async () => {
    try {
      await logoutApi()
    } catch {
      // ignore
    } finally {
      clearAuthSession()
      setUser(null)
    }
  }, [])

  return {
    user,
    loading,
    isAuthenticated: Boolean(user),
    isAdmin: Boolean(user && (user.role === 'ADMIN' || user.roles?.includes('ADMIN'))),
    refreshUser: syncFromServer,
    logout,
  }
}
