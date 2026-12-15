import { useState } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { toast } from 'sonner'
import NavBar from '@/components/layout/NavBar'
import { Button } from '@/components/ui/button'
import { Input, Label } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/overlay'
import { saveAuthSession } from '@/lib/auth'
import { loginApi, registerApi } from '@/lib/ssmApi'

export default function LoginPage() {
  const navigate = useNavigate()
  const location = useLocation()
  const redirectTo = (location.state as { from?: string } | null)?.from || '/'

  const [tab, setTab] = useState<'login' | 'register'>('login')
  const [username, setUsername] = useState('demo')
  const [password, setPassword] = useState('123456')
  const [nickname, setNickname] = useState('')
  const [phone, setPhone] = useState('')
  const [showPassword, setShowPassword] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [errorMsg, setErrorMsg] = useState('')

  const handleTabChange = (next: string) => {
    const nextTab = next as 'login' | 'register'
    setTab(nextTab)
    setErrorMsg('')
    if (nextTab === 'register' && (username === 'demo' || username === 'admin')) {
      setUsername('')
      setPassword('')
    }
  }

  const handleLogin = async (e: React.FormEvent) => {
    e.preventDefault()
    setErrorMsg('')
    setSubmitting(true)
    try {
      const auth = await loginApi(username.trim(), password)
      saveAuthSession(auth)
      toast.success(`欢迎回来，${auth.user.nickname}（${auth.user.role === 'ADMIN' ? '管理员' : '游客'}）`)
      navigate(redirectTo, { replace: true })
    } catch (err: any) {
      setErrorMsg(err?.message || '登录失败')
    } finally {
      setSubmitting(false)
    }
  }

  const handleRegister = async (e: React.FormEvent) => {
    e.preventDefault()
    setErrorMsg('')
    setSubmitting(true)
    try {
      const auth = await registerApi({
        username: username.trim(),
        password,
        nickname: nickname.trim() || undefined,
        phone: phone.trim() || undefined,
      })
      saveAuthSession(auth)
      toast.success('注册成功并已自动登录')
      navigate(redirectTo, { replace: true })
    } catch (err: any) {
      setErrorMsg(err?.message || '注册失败')
    } finally {
      setSubmitting(false)
    }
  }

  const quickFill = (u: string, p: string) => {
    setTab('login')
    setUsername(u)
    setPassword(p)
    setErrorMsg('')
  }

  return (
    <div className="tj-page-in min-h-screen bg-bg pb-12">
      <NavBar />
      <main className="mx-auto flex max-w-[476px] flex-col px-4 py-12">
        <div className="apple-card rounded-2xl p-7 shadow-md">
          <div className="mb-6 flex flex-col items-center text-center">
            <div className="mb-3 flex h-14 w-14 items-center justify-center rounded-[16px] bg-gradient-to-br from-[#007AFF] to-[#5856D6] text-white shadow-md">
              <AppIcon name="ri-sparkling-2-fill" size="xl" />
            </div>
            <h1 className="text-2xl font-bold tracking-tight text-ink">织途账号中心</h1>
            <p className="mt-1 text-sm text-ink-secondary">
              登录后跨设备同步云端行程与预订订单
            </p>
          </div>

          <Tabs value={tab} onValueChange={handleTabChange}>
            <TabsList className="mb-5 grid w-full grid-cols-2">
              <TabsTrigger value="login">账号登录</TabsTrigger>
              <TabsTrigger value="register">注册新账号</TabsTrigger>
            </TabsList>

            <TabsContent value="login">
              <form onSubmit={handleLogin} className="space-y-4">
                <div>
                  <Label htmlFor="login-username">用户名</Label>
                  <Input
                    id="login-username"
                    name="username"
                    value={username}
                    onChange={(e) => setUsername(e.target.value)}
                    autoComplete="username"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    required
                    placeholder="请输入用户名"
                  />
                </div>
                <div>
                  <Label htmlFor="login-password">密码</Label>
                  <div className="relative">
                    <Input
                      id="login-password"
                      name="password"
                      type={showPassword ? 'text' : 'password'}
                      value={password}
                      onChange={(e) => setPassword(e.target.value)}
                      autoComplete="current-password"
                      required
                      className="pr-10"
                      placeholder="请输入密码"
                    />
                    <button
                      type="button"
                      aria-pressed={showPassword}
                      aria-label={showPassword ? '隐藏密码' : '显示密码'}
                      onClick={() => setShowPassword((prev) => !prev)}
                      className="absolute right-2.5 top-1/2 -translate-y-1/2 rounded-full p-1 text-ink-muted hover:text-ink"
                    >
                      <AppIcon name={showPassword ? 'ri-eye-off-line' : 'ri-eye-line'} size="md" />
                    </button>
                  </div>
                </div>

                {errorMsg && (
                  <p
                    role="alert"
                    className="rounded-[12px] bg-[var(--apple-red-soft)] px-3.5 py-2.5 text-sm font-medium text-[var(--apple-danger-text)]"
                  >
                    {errorMsg}
                  </p>
                )}

                <Button type="submit" disabled={submitting} className="h-11 w-full rounded-[14px]" size="lg">
                  <AppIcon name={submitting ? 'ri-loader-4-line' : 'ri-key-2-line'} size="md" spin={submitting} />
                  {submitting ? '登录中…' : '立即登录'}
                </Button>
              </form>

              {/* 精致 iOS 分组快捷演示账号 */}
              <div className="mt-6 border-t border-line pt-4">
                <p className="mb-2.5 text-xs font-semibold text-ink-muted">快速体验演示账号</p>
                <div className="grid grid-cols-2 gap-2.5">
                  <button
                    type="button"
                    onClick={() => quickFill('demo', '123456')}
                    className="apple-press flex items-center gap-2.5 rounded-[14px] bg-surface-soft/75 px-3 py-2.5 text-left hover:bg-primary-soft"
                  >
                    <span className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-primary text-white">
                      <AppIcon name="ri-user-3-fill" size="sm" />
                    </span>
                    <div className="min-w-0">
                      <span className="block text-sm font-bold text-ink">普通游客</span>
                      <span className="block whitespace-nowrap font-mono text-[11px] text-ink-muted">
                        demo / 123456
                      </span>
                    </div>
                  </button>
                  <button
                    type="button"
                    onClick={() => quickFill('admin', 'admin123')}
                    className="apple-press flex items-center gap-2.5 rounded-[14px] bg-surface-soft/75 px-3 py-2.5 text-left hover:bg-[var(--apple-orange-soft)]"
                  >
                    <span className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-apple-orange text-white">
                      <AppIcon name="ri-shield-star-fill" size="sm" />
                    </span>
                    <div className="min-w-0">
                      <span className="block text-sm font-bold text-ink">管理员</span>
                      <span className="block whitespace-nowrap font-mono text-[11px] text-ink-muted">
                        admin / admin123
                      </span>
                    </div>
                  </button>
                </div>
              </div>
            </TabsContent>

            <TabsContent value="register">
              <form onSubmit={handleRegister} className="space-y-3.5">
                <div>
                  <Label htmlFor="reg-username">用户名（3~32 位）</Label>
                  <Input
                    id="reg-username"
                    name="username"
                    value={username}
                    onChange={(e) => setUsername(e.target.value)}
                    autoComplete="username"
                    autoCorrect="off"
                    autoCapitalize="none"
                    minLength={3}
                    maxLength={32}
                    required
                    placeholder="请设置用户名"
                  />
                </div>
                <div>
                  <Label htmlFor="reg-password">密码（至少 6 位）</Label>
                  <div className="relative">
                    <Input
                      id="reg-password"
                      name="password"
                      type={showPassword ? 'text' : 'password'}
                      value={password}
                      onChange={(e) => setPassword(e.target.value)}
                      autoComplete="new-password"
                      minLength={6}
                      required
                      className="pr-10"
                      placeholder="请设置登录密码"
                    />
                    <button
                      type="button"
                      aria-pressed={showPassword}
                      aria-label={showPassword ? '隐藏密码' : '显示密码'}
                      onClick={() => setShowPassword((prev) => !prev)}
                      className="absolute right-2.5 top-1/2 -translate-y-1/2 rounded-full p-1 text-ink-muted hover:text-ink"
                    >
                      <AppIcon name={showPassword ? 'ri-eye-off-line' : 'ri-eye-line'} size="md" />
                    </button>
                  </div>
                </div>
                <div>
                  <Label htmlFor="reg-nickname">昵称（可选）</Label>
                  <Input
                    id="reg-nickname"
                    name="nickname"
                    value={nickname}
                    onChange={(e) => setNickname(e.target.value)}
                    autoComplete="name"
                    placeholder="默认同用户名"
                  />
                </div>
                <div>
                  <Label htmlFor="reg-phone">手机号（用于预订联系，可选）</Label>
                  <Input
                    id="reg-phone"
                    name="phone"
                    type="tel"
                    inputMode="numeric"
                    value={phone}
                    onChange={(e) => setPhone(e.target.value)}
                    autoComplete="tel"
                    placeholder="13800138000"
                  />
                </div>

                {errorMsg && (
                  <p
                    role="alert"
                    className="rounded-[12px] bg-[var(--apple-red-soft)] px-3.5 py-2.5 text-sm font-medium text-[var(--apple-danger-text)]"
                  >
                    {errorMsg}
                  </p>
                )}

                <Button type="submit" disabled={submitting} className="h-11 w-full rounded-[14px]" size="lg">
                  {submitting ? '注册中…' : '创建账号并登录'}
                </Button>
              </form>
            </TabsContent>
          </Tabs>
        </div>
      </main>
    </div>
  )
}
