import { beforeEach, describe, expect, it } from 'vitest'
import {
  AI_PLAN_DRAFT_KEY,
  clearAiPlanDraft,
  clearManualDraft,
  consumePendingTransfer,
  MANUAL_DRAFT_KEY,
  PENDING_TRANSFER_KEY,
  peekPendingTransfer,
  readAiPlanDraft,
  readManualDraft,
  saveAiPlanDraft,
  saveManualDraft,
  setPendingTransfer,
} from '@/lib/drafts'

describe('drafts & pending transfer', () => {
  beforeEach(() => {
    window.localStorage.clear()
    window.sessionStorage.clear()
  })

  it('读写并清除手动排程草稿', () => {
    saveManualDraft({
      city: '西安',
      title: '西安二日游',
      startDate: '2027-05-01',
      daysCount: 2,
      targetBudget: '2500',
      transportation: '公共交通',
      activeDay: 1,
      draftDays: [
        { attractionIds: [101, 102], hotelId: 201, restaurantIds: [301] },
        { attractionIds: [103], hotelId: null, restaurantIds: [] },
      ],
    })

    const restored = readManualDraft()
    expect(restored?.city).toBe('西安')
    expect(restored?.activeDay).toBe(1)
    expect(restored?.draftDays[0].restaurantIds).toEqual([301])

    clearManualDraft()
    expect(readManualDraft()).toBeNull()
  })

  it('读写并清除 AI 规划表单草稿', () => {
    saveAiPlanDraft({
      cities: [{ city: '厦门', days: 3 }],
      startDate: '2027-06-10',
      budget: '3000',
      transportation: '打车',
      accommodation: '中端舒适',
      preferences: ['美食', '自然风光'],
      freeText: '想看海边日落',
    })

    const restored = readAiPlanDraft()
    expect(restored?.cities).toEqual([{ city: '厦门', days: 3 }])
    expect(restored?.budget).toBe('3000')
    expect(restored?.freeText).toBe('想看海边日落')

    clearAiPlanDraft()
    expect(readAiPlanDraft()).toBeNull()
  })

  it('想去清单传递载荷按目标过滤且消费后自动清除', () => {
    setPendingTransfer({
      target: 'manual',
      source: 'wishlist',
      items: [{ id: '1', city: '杭州', name: '西湖', category: 'ATTRACTION' }],
      createdAt: 1000,
    })

    expect(peekPendingTransfer('form')).toBeNull()
    expect(peekPendingTransfer('manual')?.items[0].name).toBe('西湖')

    // 非目标消费不会清除
    expect(consumePendingTransfer('form')).toBeNull()
    expect(peekPendingTransfer('manual')).not.toBeNull()

    // 目标消费后即清除
    const consumed = consumePendingTransfer('manual')
    expect(consumed?.items).toHaveLength(1)
    expect(peekPendingTransfer('manual')).toBeNull()
  })

  it('损坏 JSON 存储数据时安全返回 null', () => {
    window.localStorage.setItem(MANUAL_DRAFT_KEY, '{bad-json')
    window.localStorage.setItem(AI_PLAN_DRAFT_KEY, 'not-json')
    window.sessionStorage.setItem(PENDING_TRANSFER_KEY, '[1,2')

    expect(readManualDraft()).toBeNull()
    expect(readAiPlanDraft()).toBeNull()
    expect(peekPendingTransfer()).toBeNull()
  })
})
