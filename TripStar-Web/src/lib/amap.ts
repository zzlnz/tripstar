import AMapLoader from '@amap/amap-jsapi-loader'
import { getBackendRuntimeSettings } from '@/lib/api'
import { getRuntimeAmapSecurityJsCode, getRuntimeMapJsKey } from '@/lib/http'

/**
 * 高德 JS API 统一加载器：路线图与地图找点共用，避免重复注入脚本。
 */
export const AMAP_PLUGINS = [
  'AMap.Driving',
  'AMap.Walking',
  'AMap.Transfer',
  'AMap.PlaceSearch',
  'AMap.DistrictSearch',
]

let amapPromise: Promise<any> | null = null

export const ensureAmapLoaded = async (): Promise<{ amap: any | null; error: string }> => {
  if (amapPromise) {
    try {
      return { amap: await amapPromise, error: '' }
    } catch (err: any) {
      return { amap: null, error: `地图加载失败：${err?.message || '请检查高德 JS Key'}` }
    }
  }
  let jsKey = getRuntimeMapJsKey()
  let secCode = getRuntimeAmapSecurityJsCode()
  if (!jsKey) {
    try {
      const settings = await getBackendRuntimeSettings()
      jsKey = settings.vite_amap_web_js_key || ''
      secCode = settings.vite_amap_security_js_code || ''
    } catch {
      // 忽略配置读取失败，下面统一提示。
    }
  }
  if (!jsKey) {
    return { amap: null, error: '未配置高德前端 JS Key，请在右上角设置中填写。' }
  }
  if (secCode) {
    ;(window as any)._AMapSecurityConfig = { securityJsCode: secCode }
  }
  amapPromise = AMapLoader.load({
    key: jsKey,
    version: '2.0',
    plugins: AMAP_PLUGINS,
  })
  try {
    return { amap: await amapPromise, error: '' }
  } catch (err: any) {
    amapPromise = null
    return { amap: null, error: `地图加载失败：${err?.message || '请检查高德 JS Key'}` }
  }
}
