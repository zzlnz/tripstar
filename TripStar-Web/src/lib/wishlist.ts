import { useCallback, useEffect, useState } from 'react'
import type { PoiCategory, PoiSummary } from '@/types/ssm'

export interface WishlistItem {
  id: string
  city: string
  name: string
  category: PoiCategory
  address?: string
  minPrice?: number
  imageUrl?: string
  isIndoor?: number
}

const STORAGE_KEY = 'tripstar.wishlist.v1'
const WISHLIST_EVENT = 'tripstar:wishlist-changed'

export const readWishlist = (): WishlistItem[] => {
  if (typeof window === 'undefined') return []
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY)
    if (!raw) return []
    const parsed = JSON.parse(raw)
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return []
  }
}

const writeWishlist = (items: WishlistItem[]) => {
  if (typeof window === 'undefined') return
  window.localStorage.setItem(STORAGE_KEY, JSON.stringify(items.slice(0, 30)))
  window.dispatchEvent(new CustomEvent(WISHLIST_EVENT))
}

export const useWishlist = () => {
  const [items, setItems] = useState<WishlistItem[]>(() => readWishlist())

  useEffect(() => {
    const sync = () => setItems(readWishlist())
    window.addEventListener(WISHLIST_EVENT, sync)
    return () => window.removeEventListener(WISHLIST_EVENT, sync)
  }, [])

  const has = useCallback((id: number | string) => items.some((i) => String(i.id) === String(id)), [items])

  const toggle = useCallback((poi: PoiSummary) => {
    const curr = readWishlist()
    const key = String(poi.id)
    const exists = curr.some((i) => String(i.id) === key)
    const next = exists
      ? curr.filter((i) => String(i.id) !== key)
      : [
          ...curr,
          {
            id: key,
            city: poi.city,
            name: poi.name,
            category: poi.category,
            address: poi.address,
            minPrice: poi.minPrice ?? poi.refPrice ?? undefined,
            imageUrl: poi.imageUrl,
            isIndoor: poi.isIndoor,
          },
        ]
    writeWishlist(next)
    setItems(next)
    return !exists
  }, [])

  const addMany = useCallback((list: WishlistItem[]) => {
    const curr = readWishlist()
    const seen = new Set(curr.map((i) => `${i.city}|${i.name}`))
    const merged = [...curr]
    for (const item of list) {
      const k = `${item.city}|${item.name}`
      if (!seen.has(k)) {
        seen.add(k)
        merged.push(item)
      }
    }
    writeWishlist(merged)
    setItems(merged)
  }, [])

  const remove = useCallback((id: string) => {
    const next = readWishlist().filter((i) => String(i.id) !== String(id))
    writeWishlist(next)
    setItems(next)
  }, [])

  const clear = useCallback(() => {
    writeWishlist([])
    setItems([])
  }, [])

  return { items, has, toggle, addMany, remove, clear }
}
