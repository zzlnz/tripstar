import { useEffect, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import {
  Compass,
  Heart,
  LogIn,
  LogOut,
  MapPin,
  Moon,
  ReceiptText,
  Route,
  Settings,
  ShieldCheck,
  Sparkles,
  Sun,
  User,
} from 'lucide-react'
import { toast } from 'sonner'
import SettingsDialog from './SettingsDialog'
import WishlistDrawer from './WishlistDrawer'
import { useAuth } from '@/lib/auth'
import { useTheme } from '@/lib/theme'
import { useWishlist } from '@/lib/wishlist'
import { cn } from '@/lib/utils'

interface NavBarProps {
  right?: React.ReactNode
  /** 当页面 Large Title 滚出视口后，在顶栏柔和显现的页面短标题 */
  scrolledTitle?: string
}

const NAV_ITEMS = [
  { to: '/', label: '行程规划', shortLabel: '规划', Icon: Compass },
  { to: '/pois', label: '探索与 POI', shortLabel: '探索', Icon: MapPin },
  { to: '/trips', label: '我的行程', shortLabel: '行程', Icon: Route },
  { to: '/orders', label: '我的订单', shortLabel: '订单', Icon: ReceiptText },
] as const

const SPRING_PILL = { type: 'spring', stiffness: 460, damping: 36, mass: 0.75 } as const

export default function NavBar({ right, scrolledTitle }: NavBarProps) {
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [wishlistOpen, setWishlistOpen] = useState(false)
  const [scrolled, setScrolled] = useState(false)
  const location = useLocation()
  const navigate = useNavigate()
  const { user, isAdmin, logout } = useAuth()
  const wishlist = useWishlist()
  const { isDark, toggle } = useTheme()

  useEffect(() => {
    const handleOpenWishlist = () => setWishlistOpen(true)
    window.addEventListener('tripstar:open-wishlist', handleOpenWishlist)
    return () => window.removeEventListener('tripstar:open-wishlist', handleOpenWishlist)
  }, [])

  useEffect(() => {
    const onScroll = () => {
      setScrolled(window.scrollY > 56)
    }
    onScroll()
    window.addEventListener('scroll', onScroll, { passive: true })
    return () => window.removeEventListener('scroll', onScroll)
  }, [])

  const handleLogout = async () => {
    await logout()
    toast.success('已退出登录')
    navigate('/login')
  }

  const currentLocationTarget = location.pathname + location.search

  return (
    <>
      <header
        className={cn(
          'sticky top-0 z-30 h-12 w-full transition-colors duration-300',
          scrolled
            ? 'apple-glass-strong border-b border-[var(--apple-glass-border)]'
            : 'apple-glass border-b border-transparent'
        )}
      >
        <div className="mx-auto grid h-full max-w-[1260px] grid-cols-[1fr_auto] items-center gap-3 px-4 sm:px-6 md:grid-cols-[1fr_auto_1fr]">
          {/* 左侧：品牌标 + 滚动后浮现的紧凑 Large Title */}
          <div className="flex min-w-0 items-center gap-3">
            <Link
              to="/"
              title="织途 · 把灵感织成顺路好行程"
              className="group flex shrink-0 items-center gap-2 text-[15px] font-semibold tracking-[-0.02em] text-ink transition-opacity hover:opacity-85"
            >
              <span className="flex h-[26px] w-[26px] items-center justify-center rounded-[8px] bg-gradient-to-b from-[#0A84FF] to-[#0066D6] text-white shadow-[0_1px_4px_rgba(0,122,255,0.32)] transition-transform duration-200 ease-spring group-hover:scale-105">
                <Sparkles className="h-3.5 w-3.5" strokeWidth={2.2} />
              </span>
              <span>织途</span>
            </Link>

            <AnimatePresence>
              {scrolled && scrolledTitle && (
                <motion.div
                  initial={{ opacity: 0, y: 4 }}
                  animate={{ opacity: 1, y: 0 }}
                  exit={{ opacity: 0, y: 4 }}
                  transition={{ duration: 0.2, ease: [0.25, 0.1, 0.25, 1] }}
                  className="hidden items-center gap-2.5 lg:flex"
                >
                  <span className="h-3.5 w-px bg-line-strong" aria-hidden="true" />
                  <span className="truncate text-[13px] font-semibold tracking-[-0.01em] text-ink-secondary">
                    {scrolledTitle}
                  </span>
                </motion.div>
              )}
            </AnimatePresence>
          </div>

          {/* 正中：Apple 官网极简居中导航（桌面端） */}
          <nav aria-label="主导航" className="hidden items-center gap-0.5 md:flex">
            {NAV_ITEMS.map(({ to, label }) => {
              const active = to === '/' ? location.pathname === '/' : location.pathname.startsWith(to)
              return (
                <Link
                  key={to}
                  to={to}
                  aria-current={active ? 'page' : undefined}
                  className={cn(
                    'relative rounded-pill px-3.5 py-1.5 text-[13px] font-medium tracking-[-0.01em] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40',
                    active ? 'text-ink font-semibold' : 'text-ink-secondary hover:text-ink'
                  )}
                >
                  {active && (
                    <motion.span
                      layoutId="apple-nav-pill"
                      transition={SPRING_PILL}
                      className="absolute inset-0 -z-10 rounded-pill bg-ink/[0.06] dark:bg-white/[0.11]"
                    />
                  )}
                  <span>{label}</span>
                </Link>
              )
            })}
          </nav>

          {/* 右侧：轻盈功能工具组（想去清单 / 外观切换 / 账号 / 角落设置） */}
          <div className="flex items-center justify-end gap-1.5">
            {right}

            <button
              type="button"
              onClick={() => setWishlistOpen(true)}
              className={cn(
                'apple-press inline-flex h-8 items-center gap-1.5 rounded-pill px-2.5 text-[12px] font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40',
                wishlist.items.length > 0
                  ? 'bg-[var(--apple-pink-soft)] text-apple-pink'
                  : 'text-ink-secondary hover:bg-ink/[0.05] hover:text-ink dark:hover:bg-white/[0.08]'
              )}
              aria-label={`打开想去清单，共 ${wishlist.items.length} 个地点`}
            >
              <Heart
                className="h-3.5 w-3.5"
                strokeWidth={2}
                fill={wishlist.items.length > 0 ? 'currentColor' : 'none'}
              />
              <span className="hidden sm:inline">想去清单</span>
              {wishlist.items.length > 0 && (
                <span className="rounded-pill bg-apple-pink px-1.5 text-[10px] font-bold leading-4 text-white tabular-nums">
                  {wishlist.items.length}
                </span>
              )}
            </button>

            <button
              type="button"
              onClick={toggle}
              className="apple-press flex h-8 w-8 items-center justify-center rounded-full text-ink-secondary transition-colors hover:bg-ink/[0.05] hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40 dark:hover:bg-white/[0.08]"
              title={isDark ? '切换为浅色外观' : '切换为深色外观'}
              aria-label={isDark ? '切换为浅色外观' : '切换为深色外观'}
            >
              {isDark ? <Sun className="h-4 w-4" strokeWidth={1.85} /> : <Moon className="h-4 w-4" strokeWidth={1.85} />}
            </button>

            {user ? (
              <div className="flex h-8 items-center gap-1.5 rounded-pill border border-line bg-surface/70 pl-1.5 pr-1 text-[12px]">
                <span
                  className={cn(
                    'flex h-5 w-5 items-center justify-center rounded-full text-white',
                    isAdmin ? 'bg-apple-orange' : 'bg-primary'
                  )}
                >
                  {isAdmin ? (
                    <ShieldCheck className="h-3 w-3" strokeWidth={2.2} />
                  ) : (
                    <User className="h-3 w-3" strokeWidth={2.2} />
                  )}
                </span>
                <span className="max-w-[78px] truncate font-medium text-ink sm:max-w-[100px]">
                  {user.nickname}
                </span>
                {isAdmin && (
                  <span className="hidden rounded-pill bg-[var(--apple-orange-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--apple-warning-text)] sm:inline">
                    管理员
                  </span>
                )}
                <button
                  type="button"
                  onClick={handleLogout}
                  className="apple-press flex h-6 w-6 items-center justify-center rounded-full text-ink-muted hover:bg-surface-soft hover:text-apple-red"
                  title="退出登录"
                  aria-label="退出登录"
                >
                  <LogOut className="h-3.5 w-3.5" strokeWidth={1.9} />
                </button>
              </div>
            ) : (
              <Link
                to="/login"
                state={{ from: currentLocationTarget }}
                className="apple-press inline-flex h-7 items-center gap-1 rounded-pill bg-primary px-3 text-[12px] font-medium text-white shadow-[0_1px_3px_rgba(0,122,255,0.28)] hover:bg-primary-hover hover:text-white"
              >
                <LogIn className="h-3.5 w-3.5" strokeWidth={2} />
                <span>登录</span>
              </Link>
            )}

            <button
              type="button"
              onClick={() => setSettingsOpen(true)}
              className="apple-press flex h-8 w-8 items-center justify-center rounded-full text-ink-secondary transition-colors hover:bg-ink/[0.05] hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40 dark:hover:bg-white/[0.08]"
              title="设置与系统架构"
              aria-label="运行与 API 设置"
            >
              <Settings className="h-4 w-4" strokeWidth={1.85} />
            </button>
          </div>
        </div>
      </header>

      {/* 移动端：iOS 原生底部毛玻璃 TabBar */}
      <nav
        aria-label="移动端底部导航"
        className="apple-glass-strong fixed inset-x-0 bottom-0 z-30 border-t border-[var(--apple-glass-border)] pb-[env(safe-area-inset-bottom)] md:hidden"
      >
        <div className="mx-auto grid h-[56px] max-w-md grid-cols-4 items-center px-2">
          {NAV_ITEMS.map(({ to, shortLabel, Icon }) => {
            const active = to === '/' ? location.pathname === '/' : location.pathname.startsWith(to)
            return (
              <Link
                key={to}
                to={to}
                aria-current={active ? 'page' : undefined}
                className={cn(
                  'apple-press flex flex-col items-center justify-center gap-0.5 py-1 text-[10px] font-medium transition-colors',
                  active ? 'text-primary font-semibold' : 'text-ink-muted hover:text-ink-secondary'
                )}
              >
                <Icon className="h-[20px] w-[20px]" strokeWidth={active ? 2.2 : 1.75} />
                <span>{shortLabel}</span>
              </Link>
            )
          })}
        </div>
      </nav>

      <WishlistDrawer open={wishlistOpen} onOpenChange={setWishlistOpen} />
      <SettingsDialog open={settingsOpen} onOpenChange={setSettingsOpen} />
    </>
  )
}
