# 织途 实施计划总览（详细版）

日期：2026-12-12
状态：**M1、M1.5、M1.6、M2、M3、M4 全部完成**
用途：把 M1~M4 的范围、顺序、任务、验收、风险集中到一份文档，确认后按此执行。

---

## 1. 当前进度与证据

### 1.1 M1（ai-free 自由编排）

已完成：

- AI 自由起草：每天景点、顺序、主题、安排说明、酒店、午晚餐。
- 程序护栏：非法 ID 丢弃、避开过滤、同城酒店归一、餐食补齐、骨架兜底。
- 择优：AI 路线硬约束通过且分数不低于骨架 3 分才采纳。
- 备选点：每天展示 1~2 个同城未使用备选。
- 前端徽标：`AI 编排` / `AI 编排 · 算法兜底`。
- 真实任务验证：`ai-free+repair+repair`，每天 2 个景点、故宫在、环球不在、同城同酒店、有备选点。

当前基线：

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 90 个通过（AI 3 + planning 80 + app 7） |
| 前端 `npm test` | 43 个通过 |
| 前端 `npm run build` | 通过 |
| 真实 API 任务 | 通过（`77a14ba8a07f`，结构验收） |
| Playwright E2E | 2 个通过 |

M1 已完成；下一阶段 M1.5 待启动。

### 1.1.1 M1.5（地图找点）

已完成：

- 计划页第四 Tab「地图找点」：景点 / 美食 / 住宿 / 收藏四分类。
- 视口查询：moveend/zoomend 防抖 400ms、缓存 5 分钟、每类 50 点、旧请求取消、8 秒超时兜底。
- 标记聚合与点位卡：名称、评分、地址、距地图中心、收藏、高德导航。
- 收藏存 localStorage（`tripstar.map.favorites.v1`），收藏层即时同步，空态有独立文案。
- 移除收藏后收藏层立即消失；拖动/缩放后按新视野重查。
- 推荐收敛：评分门槛（景点 4.2 / 美食 4.0 / 住宿 4.2）+ 连锁去重 + 每类上限（18/18/12），避免一屏几十个标记。
- 待计划池（2026-12-13 追加）：点位卡可加入待计划，新增「待计划」图层（`tripstar.map.planned.v1`，上限 100）；本增量只收集，不直接改正式行程。
- 待计划加入行程（2026-12-13 追加）：点位卡可选某一天调用 `add_poi`（仅景点），成功后从池中移除并同步会话与本地历史；行程调整统一保留标题与参考来源。
- 地图标记重做（2026-12-13 追加）：去掉「N 个地点」聚合，彩色图标 + 名称独立展示；视野 + 左右分块查询，30 米去重，标签按评分优先避让。

验证结果：

| 检查 | 结果 |
| --- | --- |
| 前端 `npm test` | 43 个通过；截至 2026-12-13 当前 69 个通过 |
| 前端 `npm run build` | 通过 |
| Playwright E2E | 2 个通过 |
| 浏览器手工验收 | 四分类各 50 点、点位卡、收藏/取消、拖动重查、收藏空态均通过；待计划加入/图层/移除/刷新持久化、加入第 2 天并在结果页确认均通过，无运行时报错 |

### 1.1.2 M1.6（AI 交互增强）

已完成：

- 判官三段式：审核问题输出原因 / 影响 / 建议；审核卡按严重度分组，high 默认展开，medium / low 折叠；旧数据回退到 detail。
- 对话选项卡片：缺字段时返回 `quick_options`；单组单选即发，多组或单组多选先选择再统一确认，避免点一项就结束对话；需求卡同步更新。
- 路线原型：ready 后先返回 2~4 个 `route_options`，用户点选或说「按推荐来」后建 job；直接继续输入时按推荐方案继续。
- 每站时间：`Attraction.start_time/end_time`；AI 可选输出 `visit_times`，非法或重叠自动丢弃并按默认作息补齐。
- 自动命名与来源：`TripPlan.title/sources`；标题优先 AI 命名，为空回退「城市 · N 天」；结果页参考来源可折叠。

验证结果：

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 通过 |
| 前端 `npm test` | 45 个通过；截至 2026-12-13 当前 66 个通过 |
| 前端 `npm run build` | 通过 |
| Playwright E2E | 2 个通过 |
| 真实任务 `f6c4faaf86a4` | `ai-free` 完成；标题/来源/时间区间/三段式审核均通过 |
| 浏览器验收 | 选项卡片、路线方案卡片、审核分组折叠、参考来源展开均通过 |

### 1.1.3 M2（POI 父子景区合并）

已完成：

- 新增纯函数合并器 `PoiParentChildMerger`：名称归一化包含 + 类型族 + 2km + 必去保护。
- 候选池在评分/距离过滤后、排序截断前合并父子景点。
- 选择顺序：必去 > 评分高 > 名称短 > 字典序；泛称（公园/景区等）不作为父名。
- 城市维度由调用方分批保证，跨城同名景区不合并。

验证结果：

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 通过（新增 11 个合并用例 + 候选池集成用例） |
| 真实任务 `be844eedab0a` | 日志 `父子景区合并 city=北京 before=10 after=9`；行程无父子名称对 |
| Playwright E2E | 2 个通过 |

### 1.1.4 M3（时间轴判官）

已完成：

- 新增 `TimelineJudge`：按 09:00 出发、路程 + 游览 + 10 分钟缓冲、午/晚餐与回酒店仿真一天。
- 四类缺陷：`OPEN_TIME_CONFLICT`（high）、`DAY_OVERRUN`、`MEAL_WINDOW_MISS`、`WALKING_LOAD_HIGH`（medium），均带原因/影响/建议。
- 开放时间只在 `openTimeKnown=true` 且可解析时判定；未知不报。
- 站点优先使用 AI 起止时间，缺失按类型估算（博物馆 120 / 公园 90 / 风景名胜 150 / 其他 90）。
- 已并入 `PlanConsistencyChecker`，VALIDATING 阶段写 `TIMELINE CODE×N` trace。
- 确定性缺陷会并入最终审核报告（时间轴按 code+天去重），AI 审核 day_index 统一归一化为 0 基。
- 发生合并时写 `REVIEW_MERGE 并入确定性缺陷 N 项`，便于排查。

验证结果：

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 通过（时间轴 12 个用例，含跨夜、边界、全角冒号、合并去重、day_index 归一化） |
| 真实任务 `28fbbd443632` | `TIMELINE WALKING_LOAD_HIGH×1` → 最终 `×2 + MEAL_WINDOW_MISS×1`；`REVIEW_MERGE 3 项` |
| 真实任务 `f445f08e222f` | 去重后 8 条问题无重复，day 语义正确 |
| Playwright E2E | 2 个通过 |

### 1.1.5 M4（真实路网耗时）

已完成：

- 新增 `RouteTimeService`：自驾查高德驾车路径，公交继续估算；LRU 1000 / TTL 7 天。
- 失败回退 `GeoUtils`，连续 2 次失败熔断 5 分钟，绝不阻塞规划。
- `LEG_TOO_LONG` 与时间轴站点/回酒店路段使用真实耗时；每天最多 5 段，餐食段仍估算。
- 真实任务日志可见高德驾车耗时，QPS 限流后自动重试成功。

验证结果：

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 通过（缓存、降级、熔断、transit 不请求、真实耗时改变判定、每天 ≤5 段） |
| 真实自驾任务 `588442a99364` | 自驾完成，审核 84 分；真实路程 8~45 分钟参与判定 |
| Playwright E2E | 2 个通过 |

### 1.1.6 2026-12-13 未做清单补齐

本轮把「未做清单」中可落地的能力补齐，并明确剩余边界：

| 模块 | 本轮补齐 |
| --- | --- |
| M4 真实路网 | 公交走真实路径；缓存落盘 `~/.tripstar/route-time-cache.json`；`precomputeCrossDay` 预热当天相邻段与相邻天站点两两组合（24 段上限） |
| M3 时间轴 | `MEAL_CLOSED` 校验餐厅营业时间；`CrossDayRebalancer` 把当天末站移到相邻天，只接受缺陷分数下降 |
| M2 POI 合并 | 字符二元组余弦语义相似度；跨类型同名 ≤30 米去重 |
| M1.6 交互 | 路线原型「对比方案」表；并发生成 2 个完整方案并逐项对比选定；参考来源收敛为高德 + AI 编排两条 |
| 待计划池 | 与收藏互转、批量移出、拖拽排序、JSON 导入导出、同步码跨设备同步 |
| 加入行程 | 批量加入、撤销、加入后自动重跑 AI 审核与确定性时间轴 |

验证：

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 161 个通过（planning 139 + trip 5 + app 11 + ai 6） |
| 前端 `npm test` | 79 个通过（7 个文件） |
| 前端 `npm run build` | 通过 |
| 接口级 `add_poi` | 已有一站 09:30-11:30，新增站自动补为 11:50-13:50，`timeline_warnings` 为空 |
| 接口级并行方案 | 广州 2 天会话并发生成 2 个任务，约 80 秒后均完成：2 天行程、预算 1420、审核 38/34，两份景点序列不同 |
| 接口级问满需求 | 云南 5 天先追问日期/预算/同行人；补大理2+丽江3后仍只问预算/同行人且不下发方案；补情侣+人均4000后才返回 3 个路线方案 |
| 接口级选定 | `POST /conversations/{id}/variants/{jobId}/select` 返回该任务快照；会话 `job_id` 指向选中任务，`route_options` 与并行引用清空 |
| 浏览器：并行入口 | 对话出现路线方案后点「并发生成前 2 个完整方案对比」→ 面板出现两张进度卡与「正在并发生成…」 |
| 浏览器：对比选定 | 北京 3 天两方案完成（审核 41/41，预算 ¥2170/¥2110），点第一个「选择此方案」→ `/result` 展示 3 天行程 |
| 浏览器：同步码拉取 | 空池输入 `sync-e2e-1` 点「拉取」→ toast「已拉取并合并 2 个地点」，面板出现沙面岛/上下九步行街 |
| 浏览器：同步码上传 | 点「上传」→ toast「已同步 2 个地点」；`GET /api/map/planned-pool/sync-e2e-2` 返回 2 条，落盘 `sync-e2e-2.json` |
| 组件级：拖拽加入 | `dragStart` 池内条目 + `drop` 到「第 2 天」→ `onDragAdd(item, 1)` 被调用 |

### 1.2 进行中 / 尚未开工

- 路线图 M1~M4 与未做清单中的可落地项均已完成（含并行多方案生成与对比）。
- 仍明确不做的边界：账号级跨设备同步（当前用同步码）、时间轴独立重跑接口（当前在 `adjust` 内确定性重排并随响应返回提示）、并行方案超过 2 份（避免高德与模型调用成倍放大）。

---

## 2. 总体顺序与依赖

```
M1（已完成）
   │
   ▼
M1.5 地图找点（独立，视觉收益最快）
   │
   ▼
M1.6 交互增强（判官三段式 / 选项卡片 / 路线原型 / 每站时间 / 来源 / 自动命名）
   │
   ├── M2 POI 父子合并（独立，可随时插入）
   │
   ├── M3 时间轴判官（依赖 M1.6 每站时间）
   │
   └── M4 真实路网（依赖高德路径 API 配额）
```

依赖说明：

| 里程碑 | 依赖 | 原因 |
| --- | --- | --- |
| M1.5 | 高德 JS Key | 地图与 POI 搜索 |
| M1.6 判官 | 无 | 复用现有审核问题结构 |
| M1.6 每站时间 | 无 | 为 M3 提供时间轴数据 |
| M3 | M1.6 每站时间 | 没有起止时间无法做时间轴仿真 |
| M4 | 高德路径规划 API | 需要真实耗时 |
| M2 | 无 | 纯候选池算法 |

---

## 3. M1 收尾（已完成）

### 3.1 目标
把 ai-free 改造后的 Playwright E2E 跑通，确认没有回归。

### 3.2 结果
- E2E 首跑发现 `skeleton-fallback+repair` 徽标未匹配（代码只判断了等值），已改为 `startsWith`。
- 修复后前端 23 个单测、构建、2 个 E2E 全部通过。
- 真实任务 `77a14ba8a07f`：`ai-free+repair+repair`，每天 2 个景点、故宫在、环球不在、同城同酒店、每天 2 餐、每天 2 个备选点、trace 含 `AI_FREE_ACCEPT`。

---

## 4. M1.5：计划页「地图找点」

### 4.1 产品决策

| 决策 | 内容 |
| --- | --- |
| 位置 | 规划工作台「计划」页的第四个 Tab「地图找点」 |
| 分类 | 景点 / 美食 / 住宿 / 收藏 / 待计划 |
| 收藏 | localStorage，不依赖登录 |
| 地图 | 高德 JS API，2D 模式 |
| 点位卡 | 名称、评分、地址、距离、导航、收藏、待计划、加入行程 |
| 不做 | 饮品、购物、餐饮/住宿写入行程、后端 POI 代理 |

### 4.2 页面结构

```
┌─────────────────────────────┐
│ 城市 + 天气        [搜索]   │
│ [收藏][待计划][景点][美食][住宿] │  ← chip 图层开关
│                             │
│        地图 + 标记           │  ← 占主要高度
│                             │
│  ┌───────────────────────┐  │
│  │ 点位卡（点标记后出现） │  │
│  └───────────────────────┘  │
└─────────────────────────────┘
```

交互：
- chip 单选：当前只看一个类别；收藏是独立图层。
- 地图移动/缩放结束 → 重新查询当前视野。
- 标记常显名称；同坐标多点聚合为一个标记，显示数量。
- 点标记 → 底部点位卡；点地图空白 → 收起卡片。
- 收藏后，收藏图层立即出现该点。
- 待计划点可加入当前行程某一天（仅景点）；成功后从待计划池移除，并给出「查看行程」入口。
- 标记不做数量聚合；密集区域标签重叠时只隐藏文字，图标全部保留。

### 4.3 分类映射

| 分类 | 高德类型码 | 图标 |
| --- | --- | --- |
| 景点 | `110000` | 树/山 |
| 美食 | `050000` | 刀叉 |
| 住宿 | `100000` | 床 |
| 收藏 | 本地数据 | 星标 |

### 4.4 数据契约（建议）

```ts
type PoiCategory = 'attraction' | 'food' | 'hotel' | 'favorite'

interface MapPoiLite {
  id: string
  name: string
  category: PoiCategory
  address?: string
  rating?: string
  location: { longitude: number; latitude: number }
}

interface FavoritePoi extends MapPoiLite {
  category: 'favorite'
  sourceCategory: 'attraction' | 'food' | 'hotel'
  createdAt: number
}
```

收藏存储：
- key：`tripstar.map.favorites.v1`
- value：`FavoritePoi[]`
- 去重：`id + name + location` 相同视为同一个点。

待计划存储：
- key：`tripstar.map.planned.v1`
- value：`PlannedPoi[]`，上限 100
- 去重：优先 id；无 id 时用「名称 + 坐标四位小数」。

### 4.5 查询策略

- 地图 `moveend` / `zoomend` 触发，防抖 400ms。
- 取当前 bounds 与 center，半径取 bounds 对角线的一半，上限 5km。
- `AMap.PlaceSearch` 按类型 `searchNearBy`，`pageSize=50`。
- 结果按 bounds 二次过滤，去掉地图外点。
- 每次查询带 generation 计数，旧请求返回时直接丢弃。
- 缓存 key：`category|bbox 四位小数|zoomBucket`，TTL 5 分钟。

### 4.6 任务拆解

#### T1 分类与收藏数据层
- 文件：`src/lib/poiCategories.ts`、`src/lib/favorites.ts`、`src/__tests__/mapDiscovery.test.ts`
- 步骤：
  1. 定义分类枚举、标签、图标、高德类型码。
  2. 实现收藏的读取、写入、删除、判重。
  3. 单测覆盖：新增、重复收藏、删除、损坏 JSON 容错。
- 验收：`npm test` 通过。

#### T2 地图发现 Hook
- 文件：`src/hooks/useAmapExplore.ts`
- 步骤：
  1. 加载高德 JS API（复用现有 key 获取逻辑）。
  2. 初始化地图、绑定 `moveend/zoomend`。
  3. 实现查询、过滤、防抖、取消、缓存。
  4. 暴露 `pois`、`favorites`、`loading`、`error`、`selectCategory`、`toggleFavorite`。
- 验收：`npm run build`；手工移动地图标记更新。

#### T3 计划页「地图找点」Tab
- 文件：`src/pages/PlanWorkspace.tsx`、`src/components/plan/PlanMapExplore.tsx`
- 步骤：
  1. TabsList 增加「地图找点」。
  2. 渲染地图容器、四个 chip、加载/空态。
  3. 标记常显名称；同坐标聚合。
- 验收：`npm test && npm run build`；手工切换 chip。

#### T4 点位卡与收藏
- 文件：`src/components/plan/PlanPoiCard.tsx`
- 步骤：
  1. 点位卡展示名称、分类、评分、地址、距离。
  2. 操作：收藏/取消收藏、高德导航。
  3. 收藏后刷新页面仍存在。
- 验收：收藏持久化；单测覆盖收藏逻辑。

#### T5 性能、空态与兜底
- 步骤：
  1. 每类 50 点上限、缓存 5 分钟。
  2. 快速拖动取消旧请求，避免闪烁。
  3. 空态：“这个范围还没有找到地点，试试放大或移动地图”。
  4. 无 Key：“未配置高德 JS Key，请在设置中填写”。
- 验收：手工快速拖动、断网、清空 Key。

#### T6 全量验证（已完成）
- `npm test` 43 通过、`npm run build` 通过、E2E 2 个通过。
- 手工验收脚本见 4.7，已全部走通。
- 验收中修正：收藏层计数改为「已收藏 N 个地点」，空态改为「还没有收藏的地点，在景点/美食/住宿里点标记后收藏」。

### 4.7 手工验收脚本

1. 打开 5174 → 计划 → 地图找点。
2. 默认「景点」，地图出现带名称的标记。
3. 切「美食」「住宿」，标记替换且不叠影。
4. 拖动地图到新区域，标记更新；快速拖动无旧结果闪回。
5. 点标记，出现点位卡；点收藏，收藏图层可见。
6. 刷新页面，收藏仍在。
7. 缩到很小的缩放级别，标记聚合为数量点。
8. 移到海上/无结果区域，出现空态文案。
9. 控制台无报错。
10. 点位卡点「待计划」→ 按钮变「已加入」，chip 显示「待计划 1」。
11. 切「待计划」图层 → 标记带「待」前缀、计数正确；图层内移除后标记与计数消失。
12. 刷新页面 → 待计划仍在。
13. 有行程时，待计划点位卡出现「加入行程」；单天直接显示「加入第 1 天」。
14. 多天行程选择「第 2 天 · 城市 · 日期」→ toast 提示，待计划池移除该点，出现「查看行程」。
15. 打开结果页 → 对应天出现该景点，标题与参考来源保留。

### 4.8 风险

| 风险 | 处理 |
| --- | --- |
| 高德 Key 未配置/配额不足 | 空态提示；后续加后端代理 |
| POI 搜索误差 | bounds 二次过滤；必要时提高 zoom 门槛 |
| 标记过多卡顿 | 50 点上限 + 聚合 + 缓存 |
| 收藏数据损坏 | 读取时 try/catch，损坏则重置 |

### 4.9 待计划加入行程（2026-12-13 追加）

- 入口：待计划点位卡「加入行程」；单天直接加入，多天展开日期列表。
- 接口：`POST /api/trip/plan/{planId}/adjust`，`action=add_poi`，`day_index` + `poi`。
- 成功：从待计划池移除、toast 提示、地图下方「已加入第 N 天 · 查看行程」。
- 失败：保留待计划状态并提示后端原因（如「已在当天行程中」）。
- 限制：仅景点可加入；餐饮/住宿暂留池中，避免误标为景点。
- 修复：所有调整动作统一保留行程 `title` / `sources`，避免调整后丢失标题与来源。
- 证据：[2026-12-13-planned-to-trip.md](staging/plans/2026-12-13-planned-to-trip.md)。

### 4.10 地图标记密度与样式（2026-12-13 追加）

- 去掉「N 个地点」聚合，每个 POI 独立显示为彩色圆形图标 + 名称。
- 查询：整个视野 + 左右两块，串行 400ms 间隔，单块超时 8 秒，总预算 15 秒。
- 展示上限：景点 24、美食 18、住宿 14；30 米内重复坐标只保留一个。
- 标签避让：按评分优先保留名称，重叠时只隐藏文字、保留图标。
- 证据：[2026-12-13-map-marker-density.md](staging/plans/2026-12-13-map-marker-density.md)。

---

## 5. M1.6：AI 交互增强（已完成）

实施计划与验证证据：[staging/plans/2026-12-13-m1.6-interaction.md](staging/plans/2026-12-13-m1.6-interaction.md)。

### 5.1 判官三段式

目标：审核问题从“一句话”变成“原因 / 影响 / 建议”，并按严重度分组。

建议契约：

```ts
interface ReviewInsight {
  code: string
  severity: 'high' | 'medium' | 'low'
  dayIndex: number
  target?: string
  cause: string
  impact: string
  advice: string
}
```

改动：
- 审核/判官提示词要求输出 insights。
- `QualityReview` 增加 `insights`，保留原 `issues` 兼容。
- 前端审核卡按严重度分组，默认只展开 high，其余折叠。

验收：
- 真实任务中至少出现一条三段式 insight。
- 前端可折叠/展开。
- 旧任务无 insights 时仍能正常展示。

### 5.2 对话选项卡片

目标：缺字段时返回可点选项，而不是让用户打字。

建议契约：

```ts
interface QuickOption {
  label: string
  value: string
  description?: string
}
interface QuickOptionGroup {
  id: string
  title: string
  multiple: boolean
  options: QuickOption[]
}
```

改动：
- `ConversationTurnAnswer` / `ConversationResponse` 增加 `quick_options`。
- 前端聊天面板渲染卡片；点选后作为一条消息发送。
- 单选点完即发送；多选需“确认”。

验收：
- 缺日期/节奏/住宿时出现卡片。
- 点选后需求卡更新。
- 纯文本输入不受影响。

### 5.3 路线原型

目标：生成细节前先给 2~4 个高层方案。

建议契约：

```ts
interface RouteArchetype {
  id: string
  title: string
  summary: string
  highlights: string[]
  pace: 'relaxed' | 'normal' | 'intense'
}
```

流程：
1. 需求 ready 后，不立刻建 job。ready 要求：城市与天数、出发日期、预算、同行人都明确；缺任何一项只追问，不给路线方案。
2. AI 返回 archetypes。
3. 用户选一个 → 发送选择 → 建 job。
4. 用户可直接说“按推荐来”，跳过选择。
5. 也可以点「并发生成前 2 个完整方案对比」：每个原型各建一个独立任务并行跑完整流水线。

验收：
- 出现 2~4 个方案。
- 选 A 后生成的行程与 A 的主题一致。
- 不选直接发送文本仍可继续。

### 5.3.1 并行多方案（2026-12-13 补齐）

接口：

```http
POST /api/v2/planning/conversations/{sessionId}/variants
GET  /api/v2/planning/conversations/{sessionId}/variants
POST /api/v2/planning/conversations/{sessionId}/variants/{jobId}/select
```

规则：
- 最多 2 个方案并行，避免高德 POI 与模型调用成倍放大。
- 每个任务使用自己的路线原型偏好；建任务前清掉需求 notes 里旧的「路线方案：」描述，防止偏好叠加。
- 会话保存 `variantJobIds`；方案生成中继续发消息不会自动建单方案任务。
- 全部失败时允许用同一批原型重新并发生成；选定后把任务挂到会话并清空原型与并行引用。
- 前端 `PlanVariantCompare` 展示进度、审核分、预算、景点数、策略与每日安排，最高分标记「推荐」。

验收：
- 两个任务并发执行，先完成后对比，均可独立返回完整行程。
- 选定后结果页直接打开该方案，刷新会话仍以选中任务为准。

### 5.4 每站起止时间

目标：行程可照着走。

建议契约：
- `PlannedStop` 增加 `startMinute` / `endMinute`（相对 00:00，可空）。
- `Attraction` 增加 `start_time` / `end_time`（字符串，可空）。
- AI 自由稿输出 `visit_start` / `visit_end`，可空；程序校验顺序与用餐窗口。

改动：
- 自由稿提示词增加时间字段。
- 校验：
  - 起止顺序递增；
  - 单站时长 30~240 分钟；
  - 午餐落在 11:30~13:30、晚餐 17:30~19:30；
  - 超过 20:00 记 `DAY_OVERRUN`。
- 前端时间轴显示时间区间。

验收：
- 结果页每站显示起止时间。
- 非法时间被修正或提示。
- M3 可直接复用。

### 5.5 参考来源与自动命名

来源：
- `TripPlan` 增加 `sources`（可选），显示小红书笔记/高德 POI 来源。
- 前端结果页显示“参考来源”折叠区。

自动命名：
- 自由稿增加 `title` 字段，优先使用；为空时用“城市+天数”。

验收：
- 结果页标题为 AI 命名。
- 来源可展开。

---

## 6. M2：POI 父子景区合并（已完成）

实施计划与验证证据：[staging/plans/2026-12-13-m2-poi-merge.md](staging/plans/2026-12-13-m2-poi-merge.md)。

### 6.1 规则
- 同城、同类型族、坐标距离 ≤2km。
- 名称存在包含关系（短名是长名前缀/子串），且长度差 ≥2。
- 语义变体：首尾词缀一致、长度差 ≤2 且字符二元组余弦 ≥0.5（如「越秀公园 / 越秀山公园」）。
- 跨类型去重：景点/餐饮/酒店同名且相距 ≤30 米时只保留一个，避免同一地点以不同分类重复出现。
- 合并保留评分更高者；评分相同保留名称更短者。

### 6.2 不变量
- 合并后同城候选不存在互为父子关系的两个景点。
- 「故宫」与「景山公园」不合并。
- 「人民公园」与「人民广场」不合并。
- 两城同名景区不互相合并。

### 6.3 测试
- 西湖 vs 西湖-太子湾 → 只留一个。
- 故宫博物院 vs 故宫 → 只留一个。
- 越秀公园 vs 越秀山公园 → 语义相似合并。
- 人民公园 vs 人民广场 → 不合并。
- 故宫 vs 景山 → 都保留。
- 北京/杭州同名景区 → 不合并。
- 广州塔同时以景点/美食/酒店出现 → 跨类型只留一个。

---

## 7. M3：时间轴判官（已完成）

实施计划与验证证据：[staging/plans/2026-12-13-m3-timeline-judge.md](staging/plans/2026-12-13-m3-timeline-judge.md)。

### 7.1 模型
- 每天 09:00 出发。
- 每站 = 路程 + 游览 + 10 分钟缓冲。
- 午餐 45 分钟、晚餐 60 分钟。
- 最后回酒店。

### 7.2 缺陷码
- `OPEN_TIME_CONFLICT`：到达时间在开放时间外（仅 `openTimeKnown=true`）。
- `DAY_OVERRUN`：结束晚于 20:00。
- `MEAL_WINDOW_MISS`：午餐/晚餐不在合理窗口。
- `MEAL_CLOSED`：到达餐厅时不在其营业时间内（高德返回可解析营业时间时）。
- `WALKING_LOAD_HIGH`：步行/游览总时长超过同行人阈值。

### 7.3 数据
- 开放时间来自高德 `business.opentime_today/week`。
- 游览时长先按类型估算：博物馆 120、公园 90、风景名胜 150、其他 90。

### 7.4 跨天联动
- `CrossDayRebalancer` 在首轮确定性修复后与 AI 修复轮后运行。
- 只尝试把当天最后一站移到后一天（最后一天则移到前一天），最多 3 次。
- 只有时间轴缺陷分数下降才接受；移动后清空原起止时间，交给时间轴重新排班。
- 触发缺陷：`DAY_OVERRUN / WALKING_LOAD_HIGH / MEAL_CLOSED / MEAL_WINDOW_MISS / OPEN_TIME_CONFLICT`。

### 7.5 验收
- 未知开放时间不报冲突。
- 18:30 到故宫（16:30 闭馆）→ 报冲突。
- 午餐 15:00 → 报窗口错过。
- 餐厅 11:00-14:00、14:00 到达午餐 → `MEAL_CLOSED`。
- 两天行程 day0 三站超时、day1 一站 → 自动移动 1 站，trace 记录 `Day 1→Day 2`。
- 正常一天不新增缺陷。

---

## 8. M4：真实路网耗时（已完成）

实施计划与验证证据：[staging/plans/2026-12-13-m4-route-time.md](staging/plans/2026-12-13-m4-route-time.md)。

### 8.1 契约
- 新增 `RouteTimeService`：`minutes(context, from, to)`。
- 失败回退 `GeoUtils.minutes`。
- 缓存 key：`mode|from|to`，TTL 7 天，LRU。

### 8.2 约束
- 校验/时间轴只查相邻点（含酒店→首站、末站→酒店），每天 ≤5 段真实查询。
- 公交、自驾、步行均走真实路径；无路线时回退估算。
- 校验前用 `precomputeCrossDay` 预热当天相邻段与相邻天站点两两组合（最多 24 段）。
- 缓存落盘 `~/.tripstar/route-time-cache.json`，进程重启后仍可命中。
- 外部失败不阻塞规划。

### 8.3 验收
- 固定返回耗时 → 评分/校验使用真实值。
- 异常 → 回退估算。
- 同坐标第二次请求命中缓存。

---

## 9. 测试与验收总则

| 层 | 命令/方式 | 通过标准 |
| --- | --- | --- |
| 后端 | `mvn test` | 全绿，新增测试覆盖新逻辑 |
| 前端 | `npm test` | 全绿 |
| 构建 | `npm run build` | tsc + vite 通过 |
| E2E | `npm run test:e2e` | 2 个用例通过 |
| 真实 API | 创建任务并轮询 | 结构、必去/避开、餐食、酒店、备选、徽标 |
| 手工 | 按各里程碑脚本 | 无控制台报错 |

---

## 10. 明确不做（当前阶段）

- 饮品、购物分类。
- 待计划中的餐饮/住宿写入午晚餐或酒店（当前仅景点可加入行程）。
- 后端 POI 代理与配额治理。
- 海外城市、离线缓存、多人协作。
- 照片翻译、实时汇率、机票查询。
- 时间块（上午/下午/晚上）独立字段；先做每站起止时间。

---

## 11. 风险登记

| 风险 | 影响 | 处理 |
| --- | --- | --- |
| 高德 JS Key/配额 | 地图空 | 空态提示；后续后端代理 |
| POI 数量过多 | 卡顿 | 50 点上限 + 聚合 + 缓存 |
| 开放时间缺失 | M3 误报 | 仅 known=true 判定 |
| 路径 API 成本 | 费用/限流 | 只查相邻点 + 缓存 + 回退 |
| E2E 真实 AI 超时 | 偶发失败 | 放宽超时/轮询兜底 |
| 数据契约变更 | 兼容性 | 新字段全部可空 + 兼容构造器 |

---

## 12. 前序确认项（均已落地）

- [x] 地图找点放在「计划」页第四个 Tab，不加底部导航
- [x] 第一版只做景点/美食/住宿 + 收藏
- [x] “加入计划/待计划池”已补齐（待计划池 + 从待计划加入行程）
- [x] 先收尾 M1 的 E2E，再开 M1.5
- [x] 执行顺序：M1.5 → M1.6 → M2 → M3 → M4
- [x] M1.6 与 M1.5 同批推进并完成
- [x] M2 已按依赖插入并完成
- [x] 数据契约经 M1.5~M4 实际使用验证

以上为开发前确认清单，已全部落地；当前剩余项见第 10 节「明确不做」与各增量计划的「明确不做」。

---

## 13. 计划文件索引

- M1 计划：[staging/plans/2026-12-12-ai-free.md](staging/plans/2026-12-12-ai-free.md)
- M1.5 计划：[staging/plans/2026-12-12-map-discovery.md](staging/plans/2026-12-12-map-discovery.md)
- M1.5 增量（待计划池）：[staging/plans/2026-12-13-map-planned-pool.md](staging/plans/2026-12-13-map-planned-pool.md)
- M1.5 增量（待计划加入行程）：[staging/plans/2026-12-13-planned-to-trip.md](staging/plans/2026-12-13-planned-to-trip.md)
- M1.5 增量（地图标记密度）：[staging/plans/2026-12-13-map-marker-density.md](staging/plans/2026-12-13-map-marker-density.md)
- M1.6 计划：[staging/plans/2026-12-13-m1.6-interaction.md](staging/plans/2026-12-13-m1.6-interaction.md)
- M2 计划：[staging/plans/2026-12-13-m2-poi-merge.md](staging/plans/2026-12-13-m2-poi-merge.md)
- M3 计划：[staging/plans/2026-12-13-m3-timeline-judge.md](staging/plans/2026-12-13-m3-timeline-judge.md)
- M4 计划：[staging/plans/2026-12-13-m4-route-time.md](staging/plans/2026-12-13-m4-route-time.md)
- M1 规格：[staging/specs/2026-12-12-ai-free-itinerary.md](staging/specs/2026-12-12-ai-free-itinerary.md)
- M2~M4 规格：[staging/specs/2026-12-12-route-intelligence.md](staging/specs/2026-12-12-route-intelligence.md)
- 路线图：[ROADMAP.md](ROADMAP.md)
