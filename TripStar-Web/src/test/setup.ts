import { cleanup } from '@testing-library/react'
import { afterEach } from 'vitest'

/**
 * Node 26 暴露了需要 --localstorage-file 的全局 localStorage（默认 undefined），
 * 会覆盖 jsdom 的实现。这里在测试环境补一个内存版，保证历史记录用例可跑。
 */
class MemoryStorage implements Storage {
  private data = new Map<string, string>()

  get length(): number {
    return this.data.size
  }

  clear(): void {
    this.data.clear()
  }

  getItem(key: string): string | null {
    return this.data.has(key) ? (this.data.get(key) as string) : null
  }

  key(index: number): string | null {
    return Array.from(this.data.keys())[index] ?? null
  }

  removeItem(key: string): void {
    this.data.delete(key)
  }

  setItem(key: string, value: string): void {
    this.data.set(key, String(value))
  }
}

const ensureStorage = (name: 'localStorage' | 'sessionStorage') => {
  if (typeof window === 'undefined') return
  if (!window[name]) {
    const storage = new MemoryStorage()
    Object.defineProperty(window, name, { value: storage, configurable: true })
    Object.defineProperty(globalThis, name, { value: storage, configurable: true })
  }
}

ensureStorage('localStorage')
ensureStorage('sessionStorage')

// 每个用例结束后卸载 React 树，避免上一个用例的 DOM 影响后续查询。
afterEach(() => cleanup())
