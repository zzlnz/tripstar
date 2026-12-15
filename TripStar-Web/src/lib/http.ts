import axios from 'axios'

/**
 * HTTP 基础层：统一 baseURL、错误文案与运行时设置。
 *
 * 开发环境走 Vite 代理（同源 /api），部署时可配置 VITE_API_BASE_URL
 * 或在设置弹窗里写 localStorage，key 与 Vue 版保持一致。
 */
const ENV_API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? ''
const ENV_AMAP_WEB_JS_KEY = import.meta.env.VITE_AMAP_WEB_JS_KEY ?? ''
const ENV_AMAP_SECURITY_JS_CODE = import.meta.env.VITE_AMAP_SECURITY_JS_CODE ?? ''

const RUNTIME_API_BASE_STORAGE_KEY = 'tripstar.runtime.api_base_url'
const RUNTIME_AMAP_WEB_JS_KEY_STORAGE_KEY = 'tripstar.runtime.amap_web_js_key'
const RUNTIME_AMAP_SECURITY_JS_CODE_STORAGE_KEY = 'tripstar.runtime.amap_security_js_code'

export const RUNTIME_SETTINGS_UPDATED_EVENT = 'tripstar:runtime-settings-updated'

export const normalizeBaseUrl = (value: string | null | undefined): string => {
  const text = String(value ?? '').trim()
  return text.replace(/\/+$/, '')
}

export const normalizeText = (value: unknown): string => String(value ?? '').trim()

/** 示例配置以 your_ 开头，不能当作真实的高德安全密钥使用。 */
export const normalizeAmapSecurityJsCode = (value: unknown): string => {
  const code = normalizeText(value)
  return code.toLowerCase().startsWith('your_') ? '' : code
}

const resolveDefaultApiBaseUrl = (): string => {
  const fromEnv = normalizeBaseUrl(ENV_API_BASE_URL)
  if (fromEnv) return fromEnv
  if (typeof window !== 'undefined' && window.location) {
    return normalizeBaseUrl(window.location.origin) || ''
  }
  return 'http://localhost:8081'
}

const DEFAULT_API_BASE_URL = resolveDefaultApiBaseUrl()
const DEFAULT_AMAP_WEB_JS_KEY = normalizeText(ENV_AMAP_WEB_JS_KEY)
const DEFAULT_AMAP_SECURITY_JS_CODE = normalizeAmapSecurityJsCode(ENV_AMAP_SECURITY_JS_CODE)

export const getRuntimeApiBaseUrl = (): string => {
  if (typeof window === 'undefined') return DEFAULT_API_BASE_URL
  const saved = normalizeBaseUrl(window.localStorage.getItem(RUNTIME_API_BASE_STORAGE_KEY))
  return saved || DEFAULT_API_BASE_URL
}

export const getRuntimeMapJsKey = (): string => {
  if (typeof window === 'undefined') return DEFAULT_AMAP_WEB_JS_KEY
  return normalizeText(window.localStorage.getItem(RUNTIME_AMAP_WEB_JS_KEY_STORAGE_KEY)) || DEFAULT_AMAP_WEB_JS_KEY
}

export const getRuntimeAmapSecurityJsCode = (): string => {
  if (typeof window === 'undefined') return DEFAULT_AMAP_SECURITY_JS_CODE
  const saved = normalizeAmapSecurityJsCode(
    window.localStorage.getItem(RUNTIME_AMAP_SECURITY_JS_CODE_STORAGE_KEY)
  )
  return saved || DEFAULT_AMAP_SECURITY_JS_CODE
}

export const apiErrorMessage = (error: any, fallback: string): string => {
  const data = error?.response?.data
  if (typeof data === 'string' && data.trim()) return data.trim()
  return (
    normalizeText(data?.message) ||
    normalizeText(data?.detail) ||
    normalizeText(data?.error) ||
    normalizeText(error?.message) ||
    fallback
  )
}

export const apiClient = axios.create({
  timeout: 0,
  headers: { 'Content-Type': 'application/json' },
})

export const AUTH_TOKEN_STORAGE_KEY = 'tripstar.auth.token'

export const getAuthToken = (): string => {
  if (typeof window === 'undefined') return ''
  return normalizeText(window.localStorage.getItem(AUTH_TOKEN_STORAGE_KEY))
}

apiClient.interceptors.request.use((config) => {
  config.baseURL = getRuntimeApiBaseUrl()
  const token = getAuthToken()
  if (token) {
    config.headers = config.headers ?? {}
    config.headers['Authorization'] = token
  }
  return config
})

const getWsBaseUrl = () => getRuntimeApiBaseUrl().replace(/^http/i, 'ws').replace(/\/+$/, '')

export const toAbsoluteWsUrl = (raw: string): string => {
  if (!raw) return raw
  return raw.startsWith('ws://') || raw.startsWith('wss://') ? raw : `${getWsBaseUrl()}${raw}`
}
