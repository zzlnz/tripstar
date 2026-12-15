import type { Location } from '@/types/trip'

/** 站外跳转：小红书搜索与高德导航，统一处理编码与缺参兜底。 */

export const openXhsSearch = (name: string, city?: string): void => {
  const kw = [city, name, '攻略'].filter(Boolean).join(' ').trim()
  const url = `https://www.xiaohongshu.com/search_result?keyword=${encodeURIComponent(kw)}&source=web_search_result_notes`
  window.open(url, '_blank', 'noopener,noreferrer')
}

export const openAmapNav = (
  name: string,
  location?: Location | null,
  address?: string,
  fallbackSearchKeyword?: string
): void => {
  const lng = location?.longitude
  const lat = location?.latitude
  if (typeof lng === 'number' && typeof lat === 'number' && Number.isFinite(lng) && Number.isFinite(lat)) {
    const safeName = (name || address || '目的地').trim()
    const url = `https://uri.amap.com/navigation?to=${lng},${lat},${encodeURIComponent(safeName)}&mode=car&policy=1&src=tripstar&coordinate=gaode&callnative=1`
    window.open(url, '_blank', 'noopener,noreferrer')
    return
  }
  const keyword = fallbackSearchKeyword
    ? fallbackSearchKeyword
    : `${(name || address || '目的地').trim()}${address ? ` ${address}` : ''}`
  const url = `https://uri.amap.com/search?keyword=${encodeURIComponent(keyword.trim())}&src=tripstar`
  window.open(url, '_blank', 'noopener,noreferrer')
}
