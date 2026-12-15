import { useEffect, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Input, Label } from '@/components/ui/form'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle, Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/overlay'
import { TechDisclosure } from '@/components/ui/tech-disclosure'
import { getBackendRuntimeSettingsWithSources, saveRuntimeSettings } from '@/lib/api'
import { getRuntimeAmapSecurityJsCode, getRuntimeApiBaseUrl, getRuntimeMapJsKey } from '@/lib/http'
import { useTheme, type ThemePreference } from '@/lib/theme'
import { cn } from '@/lib/utils'
import type { DataSourceStatus, RuntimeSettings } from '@/types/trip'

interface SettingsDialogProps {
  open: boolean
  onOpenChange: (open: boolean) => void
}

/** 全局模型预设：默认千问4 Max；仍允许在输入框手填其他模型 ID。 */
const MODEL_PRESETS = ['qwen4-max', 'qwen3.8-flash', 'qwen-plus']

const THEME_OPTIONS: Array<{ value: ThemePreference; label: string; icon: string }> = [
  { value: 'system', label: '跟随系统', icon: 'ri-computer-line' },
  { value: 'light', label: '浅色模式', icon: 'ri-sun-line' },
  { value: 'dark', label: '深色模式', icon: 'ri-moon-line' },
]

const ARCHITECTURE_SECTIONS = [
  {
    label: '智能规划与实时进度引擎',
    items: [
      'SSM 业务闭环 + AI 动态规划',
      'Java 虚拟线程并发融合真实数据',
      '确定性时间轴校验与五维质量审核',
      'SSE 实时进度推送',
    ],
  },
  {
    label: '活水 POI 知识库与数据架构',
    items: [
      'MySQL + MyBatis-Plus 持久化',
      'Redis 热点缓存加速',
      '高德 v5 实时回源沉淀',
      '纯 SSM 手动排程零 AI 闭环',
    ],
  },
  {
    label: '行程隔离、订单事务与认证安全',
    items: [
      'Sa-Token 用户级行程隔离',
      '乐观锁防超卖 + Spring 事务一致性',
      '15 分钟超时自动关单与库存回补',
      'PBKDF2 加盐哈希 + RBAC 角色鉴权',
    ],
  },
]

const emptySettings = (): RuntimeSettings => ({
  api_base_url: getRuntimeApiBaseUrl(),
  vite_amap_web_key: '',
  vite_amap_web_js_key: getRuntimeMapJsKey(),
  vite_amap_security_js_code: getRuntimeAmapSecurityJsCode(),
  google_maps_api_key: '',
  google_maps_proxy: '',
  openai_api_key: '',
  openai_base_url: '',
  openai_model: '',
  qweather_api_key: '',
  qweather_api_host: 'https://devapi.qweather.com',
  live_web_enrich_enabled: 'true',
})

/** 运行设置与系统架构中心：外观三态切换、高德/AI/气象配置，以及统一收纳的系统架构亮点面板。 */
export default function SettingsDialog({ open, onOpenChange }: SettingsDialogProps) {
  const [activeTab, setActiveTab] = useState<'runtime' | 'architecture'>('runtime')
  const [form, setForm] = useState<RuntimeSettings>(emptySettings)
  const [dataSources, setDataSources] = useState<DataSourceStatus[]>([])
  const [loading, setLoading] = useState(false)
  const [saving, setSaving] = useState(false)
  const { preference, systemTheme, setPreference } = useTheme()

  useEffect(() => {
    if (!open) return
    setLoading(true)
    void getBackendRuntimeSettingsWithSources()
      .then(({ settings, dataSources: sources }) => {
        setDataSources(sources)
        setForm((prev) => ({
          ...emptySettings(),
          ...settings,
          api_base_url: prev.api_base_url,
          vite_amap_web_js_key: prev.vite_amap_web_js_key || settings.vite_amap_web_js_key,
          vite_amap_security_js_code:
            prev.vite_amap_security_js_code || settings.vite_amap_security_js_code,
          qweather_api_key: settings.qweather_api_key ?? '',
          qweather_api_host: settings.qweather_api_host || 'https://devapi.qweather.com',
          live_web_enrich_enabled: settings.live_web_enrich_enabled ?? 'true',
        }))
      })
      .catch(() => toast.error('读取后端配置失败，可先填写本地设置'))
      .finally(() => setLoading(false))
  }, [open])

  const update = (key: keyof RuntimeSettings, value: string) => {
    setForm((prev) => ({ ...prev, [key]: value }))
  }

  const handleSave = async () => {
    setSaving(true)
    try {
      await saveRuntimeSettings(form)
      toast.success('设置已保存，刷新页面后地图生效')
      onOpenChange(false)
    } catch (err: any) {
      toast.error(err?.message || '保存失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="tj-modal-scroll max-h-[86vh] max-w-xl overflow-y-auto">
        <DialogTitle>偏好与运行设置</DialogTitle>
        <DialogDescription>自定义外观主题、高德地图与多源数据配置，或查看系统技术架构。</DialogDescription>

        <Tabs value={activeTab} onValueChange={(v) => setActiveTab(v as 'runtime' | 'architecture')} className="mt-4">
          <TabsList className="grid w-full grid-cols-2">
            <TabsTrigger value="runtime">
              <AppIcon name="ri-equalizer-line" size="sm" />
              外观与运行配置
            </TabsTrigger>
            <TabsTrigger value="architecture">
              <AppIcon name="ri-stack-line" size="sm" />
              系统架构与技术栈
            </TabsTrigger>
          </TabsList>

          <TabsContent value="runtime" className="mt-4 space-y-4">
            {/* 外观模式三态选择 */}
            <div className="apple-group p-3.5">
              <div className="mb-2.5 flex items-center justify-between">
                <span className="text-base font-semibold text-ink">外观模式</span>
                <span className="text-xs text-ink-muted">
                  当前系统：{systemTheme === 'dark' ? '深色' : '浅色'}
                </span>
              </div>
              <div className="grid grid-cols-3 gap-1.5 rounded-[11px] bg-surface-soft/90 p-1" role="radiogroup" aria-label="外观模式选择">
                {THEME_OPTIONS.map((opt) => {
                  const active = preference === opt.value
                  return (
                    <button
                      key={opt.value}
                      type="button"
                      role="radio"
                      aria-checked={active}
                      onClick={() => setPreference(opt.value)}
                      className={cn(
                        'apple-press flex items-center justify-center gap-1.5 rounded-[8px] py-1.5 text-sm font-semibold',
                        active
                          ? 'bg-surface text-primary shadow-sm'
                          : 'text-ink-secondary hover:text-ink'
                      )}
                    >
                      <AppIcon name={opt.icon} size="sm" />
                      <span>{opt.label}</span>
                    </button>
                  )
                })}
              </div>
            </div>

            {/* 核心服务与地图配置 */}
            <div className="apple-group space-y-3 p-4">
              <div>
                <Label>后端地址</Label>
                <Input
                  value={form.api_base_url}
                  onChange={(event) => update('api_base_url', event.target.value)}
                  placeholder="http://localhost:8081"
                />
              </div>
              <div className="grid gap-3 sm:grid-cols-2">
                <div>
                  <Label htmlFor="settings-amap-js-key">高德前端 JS Key</Label>
                  <Input
                    id="settings-amap-js-key"
                    type="password"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    value={form.vite_amap_web_js_key}
                    onChange={(event) => update('vite_amap_web_js_key', event.target.value)}
                    placeholder="AMap JS API Key"
                  />
                </div>
                <div>
                  <Label htmlFor="settings-amap-security-code">高德安全密钥</Label>
                  <Input
                    id="settings-amap-security-code"
                    type="password"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    value={form.vite_amap_security_js_code}
                    onChange={(event) => update('vite_amap_security_js_code', event.target.value)}
                    placeholder="securityJsCode"
                  />
                </div>
              </div>
              <div className="grid gap-3 sm:grid-cols-2">
                <div>
                  <Label>AI 模型</Label>
                  <select
                    className="tj-input mb-2"
                    value={MODEL_PRESETS.includes(form.openai_model) ? form.openai_model : ''}
                    onChange={(event) => {
                      if (event.target.value) update('openai_model', event.target.value)
                    }}
                  >
                    <option value="">选择预设（也可直接手填）</option>
                    {MODEL_PRESETS.map((model) => (
                      <option key={model} value={model}>
                        {model}
                        {model === 'qwen4-max' ? '（千问4 Max，推荐）' : ''}
                      </option>
                    ))}
                  </select>
                  <Input
                    value={form.openai_model}
                    onChange={(event) => update('openai_model', event.target.value)}
                    placeholder="qwen4-max"
                  />
                </div>
                <div>
                  <Label>AI Base URL</Label>
                  <Input
                    value={form.openai_base_url}
                    onChange={(event) => update('openai_base_url', event.target.value)}
                    placeholder="https://api.openai.com/v1"
                  />
                </div>
              </div>
              <div>
                <Label htmlFor="settings-openai-key">AI API Key</Label>
                <Input
                  id="settings-openai-key"
                  type="password"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  value={form.openai_api_key}
                  onChange={(event) => update('openai_api_key', event.target.value)}
                  placeholder="sk-..."
                />
              </div>
            </div>

            {/* 多源数据与实时核验 */}
            <fieldset className="apple-group space-y-3 p-4">
              <legend className="px-1 text-xs font-semibold uppercase tracking-wider text-ink-muted">
                多源数据与实时核验（气象 / 票价 / 交通）
              </legend>

              {dataSources.length > 0 && (
                <ul className="grid gap-2 sm:grid-cols-2">
                  {dataSources.map((src) => (
                    <li
                      key={src.id}
                      className="flex items-center justify-between gap-2 rounded-[10px] bg-surface-soft/75 px-3 py-2 text-xs"
                    >
                      <span className="inline-flex min-w-0 items-center gap-1.5 text-ink">
                        <AppIcon
                          name={src.active ? 'ri-checkbox-circle-fill' : 'ri-loader-line'}
                          size="sm"
                          className={src.active ? 'text-[var(--apple-success-text)]' : 'text-ink-muted'}
                        />
                        <span className="truncate font-medium">{src.name}</span>
                      </span>
                      <span
                        className={
                          src.active
                            ? 'shrink-0 rounded-pill bg-[var(--apple-green-soft)] px-2 py-0.5 text-[10px] font-semibold text-[var(--apple-success-text)]'
                            : 'shrink-0 rounded-pill bg-surface px-2 py-0.5 text-[10px] text-ink-muted'
                        }
                      >
                        {src.mode}
                      </span>
                    </li>
                  ))}
                </ul>
              )}

              <label
                htmlFor="settings-live-web-enrich"
                className="flex cursor-pointer items-start gap-2.5 rounded-[12px] bg-surface-soft/65 p-3 text-xs leading-relaxed text-ink"
              >
                <input
                  id="settings-live-web-enrich"
                  type="checkbox"
                  checked={(form.live_web_enrich_enabled ?? 'true').toLowerCase() !== 'false'}
                  onChange={(event) => update('live_web_enrich_enabled', event.target.checked ? 'true' : 'false')}
                  className="mt-0.5 h-4 w-4 cursor-pointer accent-primary"
                />
                <span>
                  <span className="font-semibold">启用千问联网实时核价与闭馆/大交通核验</span>
                  <span className="mt-0.5 block text-ink-muted">
                    自动核实精选景点最新成人门票、预约提示、周一闭馆及跨城高铁/航班参考，并缓存 7 天。
                  </span>
                </span>
              </label>

              <div className="grid gap-3 sm:grid-cols-2">
                <div>
                  <Label htmlFor="settings-qweather-key">和风天气 API Key（可选）</Label>
                  <Input
                    id="settings-qweather-key"
                    type="password"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    value={form.qweather_api_key ?? ''}
                    onChange={(event) => update('qweather_api_key', event.target.value)}
                    placeholder="留空自动使用免费 Open-Meteo 16天"
                  />
                </div>
                <div>
                  <Label htmlFor="settings-qweather-host">和风天气 API Host</Label>
                  <Input
                    id="settings-qweather-host"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    value={form.qweather_api_host ?? ''}
                    onChange={(event) => update('qweather_api_host', event.target.value)}
                    placeholder="https://devapi.qweather.com"
                  />
                </div>
              </div>
            </fieldset>

            <div className="flex justify-end gap-2.5 pt-1">
              <Button variant="secondary" onClick={() => onOpenChange(false)}>
                取消
              </Button>
              <Button onClick={handleSave} disabled={saving || loading}>
                {saving ? '保存中…' : '保存设置'}
              </Button>
            </div>
          </TabsContent>

          <TabsContent value="architecture" className="mt-4 space-y-3">
            <div className="apple-group p-4">
              <div className="flex items-center gap-3">
                <span className="flex h-11 w-11 items-center justify-center rounded-[14px] bg-gradient-to-br from-[#007AFF] to-[#5856D6] text-white shadow-sm">
                  <AppIcon name="ri-sparkling-2-fill" size="xl" />
                </span>
                <div>
                  <h3 className="text-lg font-bold text-ink">织途 TripStar · 智能行程规划系统</h3>
                  <p className="text-xs text-ink-secondary">
                    React 19 + TypeScript + Spring Boot 3 + MyBatis-Plus + Redis + 高德多源融合
                  </p>
                </div>
              </div>
            </div>

            <div className="apple-group divide-y divide-line overflow-hidden p-1.5">
              {ARCHITECTURE_SECTIONS.map((sec) => (
                <div key={sec.label} className="py-1">
                  <TechDisclosure label={sec.label} items={sec.items} />
                </div>
              ))}
            </div>

            <div className="flex justify-end pt-1">
              <Button variant="secondary" onClick={() => onOpenChange(false)}>
                关闭
              </Button>
            </div>
          </TabsContent>
        </Tabs>
      </DialogContent>
    </Dialog>
  )
}
