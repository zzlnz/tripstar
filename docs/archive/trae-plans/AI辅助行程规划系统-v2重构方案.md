# AI 辅助行程规划系统 v2 重构方案（React 前端）

> 目标：把现有「表单/单次 AI 建议 → 一次性生成 → 结果页手动体检」的链路，重写为「多轮对话获取需求 → Java 结构化提取 → 选择规划策略生成路线 → 独立 AI 审核 → 自动修复重排（≤2 次）→ 输出」的 v2 流水线；前端全量迁移到 React。代码按层拆分、每阶段可追踪。

---

## 1. 范围与验收标准

### 1.1 本次范围（已与用户确认）

| 决策项 | 结论 |
| --- | --- |
| 重构策略 | 全量重写 v2：新入口 + 新 pipeline + React 新前端；旧 Vue 前端只读保留 |
| 入口形态 | 对话 + 表单双入口，另保留小红书笔记入口，三条路汇聚到同一套需求模型 |
| 对话/提取结果存储 | 后端会话（内存 Map + TTL，接口抽象，后续可换 Redis/DB） |
| 审核不通过 | 自动修复重排，最多 2 次；仍不通过则标注风险并输出 |
| 前端技术栈 | React 19 + TypeScript + Vite + Tailwind CSS + shadcn/ui |
| 前端迁移范围 | 全量：规划工作台、结果页（地图/时间轴/预算/AI 交互）、历史与导出 |
| 旧 Vue 前端 | 保留只读，生产挂 `/legacy`，开发继续用 5173；React 开发端口 5174 |
| 保留能力 | 小红书笔记模式、历史与导出、结果页 AI 交互（聊天改行程/一句话调整/AI 体检） |
| 不保留能力 | 结果页工具集（整理三方案、预算优化与改价、知识图谱）——v2 不迁移，后端实现保留给 legacy |
| 需求澄清 | 用户所指「TDD」实为需求引导/需求获取（Requirements Elicitation），本方案按此设计对话层 |

### 1.2 验收标准

1. 对话入口：3~5 轮内收集城市/天数/出发日期/预算/同行人/偏好/节奏，缺关键信息会追问，已说过的不重复问。
2. 信息齐全后自动生成初始路线，且 `requirements` 快照与用户表述一致（Java 归一化可验证）。
3. 路线生成后必过独立 AI 审核，报告含 `可行性 / 合理性 / 时间匹配 / 预算 / 适配性` 五维评分与问题清单。
4. 审核不通过会回喂缺陷并重排，最多 2 轮；轮次与结果记录在 trace 中。
5. 全链路事件按固定阶段推进：`COLLECTING → EXTRACTING → RESEARCHING → PLANNING → VALIDATING → REVIEWING → REPAIRING → ASSEMBLING → COMPLETED/FAILED`。
6. 边界场景全覆盖（见 §8.3），无流程断点、无静默降级。
7. React 结果页完整保留地图路线、时间轴、编辑、AI 聊天/调整/体检、历史与导出；旧 Vue 页面在 `/legacy` 可用。
8. 小红书笔记模式在新前端可用（复用现有后端接口）。

---

## 2. 现状分析（证据）

### 2.1 现有链路

- 入口：[TripController.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/app/src/main/java/com/zkry/api/trip/TripController.java) 提供 `/plan`、`/plan/xhs-notes`、`/plan/{id}/adjust|review|budget-optimize|tidy`、`/plan/advice`。
- 异步：[TripTaskService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripTaskService.java#L195-L240) 阶段为 `INITIALIZING → TRAVEL_RESEARCH → PLANNING → GRAPH_BUILDING → COMPLETED`，通过 WebSocket 推送。
- 研究：[TripResearchService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripResearchService.java#L160-L199) 并发采集高德景点/酒店/餐厅/天气；底层 [AmapMapContextService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/map/src/main/java/com/zkry/map/service/AmapMapContextService.java) 负责缓存与限流。
- 规划：[TripAiPlannerService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripAiPlannerService.java#L91-L147) 优先 AI 选点，超时/失败降级 [DeterministicTripPlannerService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/DeterministicTripPlannerService.java)；AI 输出按 `CandidateCatalog` 的 ID 契约回填真实 POI。
- 审核：[TripPlanReviewService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripPlanReviewService.java#L46-L107) 只有结果页手动触发（`/review`），**不在生成链路中**，也没有自动修复回路。
- 对话：刚新增的 [TripPlanAdviceService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripPlanAdviceService.java) 是单次、无状态建议接口，不保存会话、不做多轮需求累积。
- 前端：Vue 3 应用 `TripStar-Frontend`，[main.ts](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Frontend/src/main.ts#L14-L28) 只有 `/` 与 `/result` 两个路由；Landing 表单 + AI 顾问弹窗，Result 承担全部工具（整理/预算/图谱/AI）。

### 2.2 结构问题（重构动因）

1. 生成与审核割裂：审核只在结果页手动触发，生成阶段的问题（空天、每天超载）不会被拦截。
2. 无需求模型：表单字段直接进入 `TripRequest`，自然语言只作为 `free_text`，无法累积/纠正/追踪。
3. 规划算法选择隐式：AI 失败静默降级规则引擎，前端无标记；结果质量不可归因。
4. `TripTaskService` 同时承担任务状态、阶段编排、小红书/自主两条流程，类过大且难测试。
5. 质量规则散落：餐食锚定、远郊聚合、排序在 `ItineraryTidyService`（用户手动整理才执行）里，生成阶段不复用。
6. 数据可信问题：门票按预算反推、早餐为占位文本、餐厅按数组下标轮取。
7. 前端单一 Result 页承担太多能力，入口与工具混杂，移动端信息密度高。
8. 全局无任何测试（`**/src/test/**/*.java` 为空），核心链路不可回归。
9. WebSocket + 内存任务的实现与业务耦合，事件结构只服务于旧阶段。
10. `modules/trip` 已同时承载 DTO、研究、规划、审核、调整、整理、图谱，边界模糊。

---

## 3. 目标架构

### 3.1 分层

```
┌ React 应用 TripStar-Web（新）
│   pages: PlanWorkspace / Result
│   components/plan：对话、需求卡、阶段时间线、审核卡
│   components/result：地图、时间轴、预算、AI 聊天/调整/体检
│   hooks：usePlanConversation / usePlanningJob / useTripPlan / useAmapDayRoute
├ app: com.zkry.api.planning ─────────────── HTTP/SSE 适配层（薄）
│   PlanningController
├ modules/planning（新模块）
│   orchestration  PlanningOrchestrator / PlanningEventPublisher / 阶段状态机
│   conversation   ConversationService（多轮对话、追问）
│   extraction     RequirementExtractionService（LLM delta）+ RequirementsMerger（Java 归一化）
│   planning       CandidatePoolBuilder / PlanningStrategy(AI|Rule) / Selector / RoutePostProcessor / PlanAssembler
│   validation     PlanConsistencyChecker（确定性硬校验）
│   review         PlanQualityReviewService（独立 AI 审核）/ ReviewGate / PlanRepairService
│   session        PlanningSessionStore（内存 + TTL）
│   domain         需求/会话/任务/路线/缺陷/审核 等领域模型
└ 依赖：core、ai（结构化输出+Prompt）、map（高德数据）、content（小红书）、trip（TripPlan 等对外 DTO）
```

- **为什么新增后端模块**：transport 契约（`TripPlan` 等）继续留在 `modules/trip`，v2 只依赖其 DTO，不反向依赖；避免 `trip` 继续膨胀，规划流水线可独立测试与演进。
- **为什么复用 `TripPlan` DTO**：结果页、历史、导出、结果页 AI 接口都基于它；v2 重写的是「怎么产出」，不是「产出的形状」。
- **为什么 React 全量迁移**：新流水线需要新的多阶段交互（对话、阶段时间线、审核卡）；统一到一个技术栈，避免 Vue/React 双栈。旧 Vue 仅作只读回滚。

### 3.2 端到端流程

```
用户（对话/表单/笔记）
  → ConversationService 每轮一次结构化调用 {reply, delta, ready}
  → RequirementsMerger 合并/纠正/归一化 → TripRequirements（含 missing_fields）
  → ready=true 时自动创建 PlanningJob
  → TripResearchService(MapPlanningContext) 采集真实候选
  → PlanningStrategySelector 选择 ai-led / rule-based
  → Strategy 产出 PlannedRoute（选点 + 顺序 + 餐食锚点 + 酒店）
  → RoutePostProcessor（2-opt / 远郊日聚合 / 餐食重锚 / 酒店按质心）
  → PlanConsistencyChecker（确定性硬校验，产出 defects）
  → PlanQualityReviewService（独立 AI 审核：五维 + verdict + issues）
  → ReviewGate：pass → 组装；否则 PlanRepairService 回喂 defects（≤2 轮）→ 重校验 + 重审
  → PlanAssembler（真实 POI、预算、天气、门票标注、理由）→ TripPlan + review + trace
```

---

## 4. 领域模型与接口契约

### 4.1 需求模型（v2 核心）

`TripRequirements`（不可变快照，存于会话）：

```java
record TripRequirements(
  List<CityStay> cities,            // 复用 trip dto，城市+天数
  String start_date,                // yyyy-MM-dd
  Integer budget,                   // 可空
  String transportation,            // 公共交通 | 自驾
  String accommodation,             // 经济型|舒适型|豪华|民宿
  Companions companions,            // 类型 + 人数（独自/情侣/朋友/家庭/带娃/带老人）
  String pace,                      // relaxed | normal | intense
  List<String> preferences,         // 白名单：历史文化/自然风光/美食/亲子/艺术/购物/休闲
  List<String> must_see,            // 用户点名要去
  List<String> avoid,               // 用户明确不去/不做
  String notes,                     // 其他约束（少走路、住地铁口…）
  double confidence                 // 0~1，用于决定是否值得追问
)
```

`RequirementDelta`（LLM 单轮输出，只含本轮新增/修改）：

```java
record RequirementDelta(
  List<CityStay> cities, String start_date, Integer budget,
  String transportation, String accommodation,
  String companion_type, Integer companion_count,
  String pace, List<String> preferences,
  List<String> must_see, List<String> avoid, String notes
)
```

`ConversationTurnAnswer`（一次调用同时产出回复与结构化增量，避免双倍延迟）：

```java
record ConversationTurnAnswer(
  String reply,
  RequirementDelta delta,
  Boolean ready,
  List<String> questions        // 本轮追问（≤2 条），ready=true 时为空
)
```

### 4.2 规划与审核模型

```java
record PlannedStop(String poiId) {}                  // 引用候选目录，不伪造坐标
record PlannedDay(int dayIndex, List<PlannedStop> stops,
                  List<String> mealPoiIds, String hotelPoiId, String theme) {}
record PlannedRoute(List<PlannedDay> days, String strategyId) {}

record PlanDefect(String code, String severity, int dayIndex, String target,
                  String detail) {}                  // 确定性校验与 AI 审核统一成同一结构

record QualityReview(int score, Map<String,Integer> dimensions, // feasibility/reasonableness/time_fit/budget_fit/adaptation
                     List<PlanDefect> issues, String verdict, String summary,
                     List<String> riskNotes) {}
```

### 4.3 v2 HTTP / SSE 契约

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v2/planning/conversations` | 创建会话；body `{message?, form?, source?}`；返回 `{session_id, messages, requirements, missing_fields, ready, job_id?}` |
| POST | `/api/v2/planning/conversations/{id}/messages` | 追加用户消息；`ready=true` 时自动创建 job 并返回 `job_id` |
| GET | `/api/v2/planning/conversations/{id}` | 刷新恢复：会话消息 + 需求快照 + 当前 job 摘要 |
| POST | `/api/v2/planning/jobs` | 表单入口直接建 job；body `{requirements 或 form}` |
| GET | `/api/v2/planning/jobs/{jobId}` | 快照：stage/progress/plan/review/trace/strategy_used/risk_notes |
| GET | `/api/v2/planning/jobs/{jobId}/events` | SSE：阶段事件流（失败可回退轮询上面的 GET） |

事件结构：

```json
{ "stage": "REVIEWING", "status": "running", "message": "AI 正在审核路线",
  "progress": 72, "elapsed_ms": 3210,
  "detail": { "review_round": 1, "defects": 2 } }
```

`PlanningTrace` 记录每阶段开始/结束、策略选择原因、缺陷数、审核分数、修复轮次，供 `/jobs/{id}` 返回并在结果页展示（如「AI 选点 · 审核 86 分 · 修复 1 轮」）。

---

## 5. 核心流程设计

### 5.1 对话与需求获取（Requirements Elicitation）

- **每轮一次结构化调用**：`conversation-system.md` 要求模型同时输出 `reply + delta + ready + questions`；一次请求完成「回复 + 提取」，延迟约 3~6 秒。
- **追问策略**（写入 prompt，Java 兜底）：
  1. 每轮最多 2 个问题，优先问关键缺口（城市 → 天数/日期 → 预算 → 同行人/节奏 → 偏好）；
  2. 已收集字段不再重复问；用户纠正时以最新值为准（delta 覆盖）；
  3. 信息足够时 `ready=true`，不再追问。
- **Java 合并与归一化**（`RequirementsMerger`，纯函数、可单测）：
  - 城市去重合并、天数 1~15、总天数 = 各城市之和；
  - 出发日期缺省 = 明天；预算范围 300~100000；
  - 同伴含老人/婴儿 → `pace` 强制 `relaxed`；亲子 → 每天景点上限 3；
  - 偏好只保留白名单；`avoid` 与候选池取差集；
  - `missing_fields` 只认关键字段（城市、天数），其余用默认值并标注。
- **自动生成**：`ready=true` 的同一轮响应里创建 job；若用户继续发消息修改需求，前端提示「按新需求重新生成」并允许重建 job。
- **表单入口**：跳过对话，直接把表单映射为 `TripRequirements`，创建 job。
- **小红书入口**：前端调用既有 `/api/trip/plan/xhs-notes`（legacy 链路），完成后写入同一结果页 session；不经过 v2 对话。

### 5.2 候选池与算法选择

- `CandidatePoolBuilder`（新，确定性）：
  - 高德 POI 过滤：类型黑名单（公司/园区/售楼/采摘等）、同名与连锁品牌去重、离城市中心 > 60km 剔除；
  - 评分：≥4.3 优先；4.0~4.3 仅在候选不足时按降权纳入；无评分不直接淘汰但排后；
  - 每城取 12~16 个，其中评分 Top5 标记 `star`，作为 AI 的“必看优先”提示；
  - 保留 `rating/type/address/distance/open_time` 供 prompt 与后续校验。
- `PlanningStrategySelector`（可追踪）：
  - `AI 可用 && 候选数 ≥ 6/城` → `AiRoutePlanningStrategy`；
  - 否则 → `RuleRoutePlanningStrategy`（确定性，保证能出结果）；
  - AI 调用失败一次即降级并在 trace 写明原因，前端展示 `strategy_used`。
- `AiRoutePlanningStrategy`：只做「选点 + 分天」，输入候选 ID 目录 + 需求约束；硬约束写进 prompt（每天 2~4、不得空天、星级优先、同片区、远郊最多 1 个/天、`must_see` 必含、`avoid` 不含）；输出理由。
- `RuleRoutePlanningStrategy`：按「评分 × 距离衰减」排序取点，再按就近贪心分天；作为 AI 不可用的质量下限。
- `RoutePostProcessor`（两策略共用，复用现有经验但重写进 v2）：日内最近邻 + 2-opt（含回酒店）、远郊日聚合、午餐贴首站/晚餐贴酒店、同品牌餐厅去重、酒店按当天质心选择。
- **门票与早餐**：门票走「城市+景点」真实价表（新增静态资源 `ticket-prices.json`），未命中用 AI 估值并标 `price_source=reference`；早餐固定锚定酒店并标记 `included_guess`，不再伪装成餐厅。

### 5.3 确定性硬校验（AI 之前先跑）

`PlanConsistencyChecker` 输出 `List<PlanDefect>`，至少覆盖：

| code | 判定 |
| --- | --- |
| `EMPTY_DAY` | 某天无景点 |
| `TOO_MANY_STOPS` | 单日 >4 个（亲子/老人 >3） |
| `DUPLICATE_STOP` | 同一景点跨天重复 |
| `MUST_SEE_MISSING` | `must_see` 未出现在行程 |
| `AVOID_INCLUDED` | 命中 `avoid` |
| `LEG_TOO_LONG` | 单程 >120 分钟（公交）/90（自驾） |
| `REMOTE_DAY_OVERFLOW` | 远郊日 >1 |
| `MEAL_MISSING` | 缺午餐或晚餐 |
| `DATE_MISMATCH` | 天数/日期与需求不一致 |
| `BUDGET_OVERRUN` | 预算超 15% |

### 5.4 独立 AI 审核

- 输入：`TripRequirements` + `TripPlanPromptContext`（现有可复用）+ 通勤摘要（真实/估算标记）+ 候选池信息。
- 输出 `QualityReview`：`feasibility`（开放时间/通勤是否可行）、`reasonableness`（动线是否绕、节奏是否合理）、`time_fit`（每天可用时间 vs 景点数/通勤）、`budget_fit`、`adaptation`（同行人/偏好/avoid）。
- **通过条件**：`verdict=pass` 且无 `high` 缺陷且 `score ≥ 80`；否则进入修复。
- AI 审核不可用时：只用确定性校验结果，`review.status=degraded` 并在结果页提示「本次未完成 AI 审核」。

### 5.5 修复回路

- 最多 2 轮（`review-round-1`、`review-round-2`）。
- 修复输入：上一版 `PlannedRoute` + 缺陷清单（只含可修的缺陷，带 day/target）+ 用户硬约束；强制「只重排受影响的天，不改用户约束」。
- 每轮修复后重跑 §5.3 + §5.4；仍不过 → 输出最终版本，`riskNotes` 列出未修复项，前端用醒目但不阻断的方式提示。

### 5.6 组装与返回

`PlanAssembler`：PlannedRoute → 真实 POI 回填（坐标/评分/图片/地址）→ 餐食/酒店 → `TripPlanValidator.calculateBudget` → `buildExactWeatherInfos` → `TripPlan` + `plan_id` + `QualityReview` + `PlanningTrace`。返回体与现有结果页兼容：`plan`、`plan_id`、`budget`、`weather_info` 形状不变。

### 5.7 小红书模式

- 现有 `/api/trip/plan/xhs-notes`、`XhsNoteResearchService`、`TripAiPlannerService.planFromXhsNotes` 保持不动（legacy），React 新前端直接复用；`PlanningStrategy` 预留 `source` 字段，后续可迁移。

---

## 6. 前端改造（React 全量迁移）

### 6.1 技术栈与工程

- 新建 `TripStar-Web/`：React 19 + TypeScript + Vite 6。
- Tailwind CSS 3.4 + shadcn/ui（Radix primitives）+ lucide-react。
- 路由 `react-router-dom` v7；数据请求 `@tanstack/react-query` v5 + axios。
- 表单 `react-hook-form` + `zod`；通知 `sonner`。
- 地图沿用 `@amap/amap-jsapi-loader`，封装为 React hook + 受控容器组件。
- SSE 用原生 `EventSource`；断线或代理不支持时回退 `GET /jobs/{id}` 轮询。
- 开发端口 5174（Vue legacy 继续 5173）；构建脚本 `tsc -b && vite build`；单测 `vitest`；冒烟 E2E `@playwright/test`。

### 6.2 路由与页面

| 路由 | 页面 | 说明 |
| --- | --- | --- |
| `/` | `pages/PlanWorkspace.tsx`（新） | 三个 Tab：`和 AI 聊` / `直接填表` / `笔记转行程` |
| `/result` | `pages/Result.tsx`（新） | 结果页：地图、时间轴、预算、审核、AI 交互、导出 |
| `/legacy` | 旧 Vue 应用（不改） | 只读保留；开发用 5173，生产由反向代理/静态目录挂载 |

`main.tsx` 使用 `createBrowserRouter`；未知路由回退 `/`。历史记录 item 打开 `/result`（与旧 sessionStorage key 对齐，旧数据可直接读）。

### 6.3 组件清单

**规划工作台**
- `components/plan/ConversationPanel.tsx`：消息流、追问、快捷开场白、发送/错误/重试。
- `components/plan/RequirementSummary.tsx`：需求卡（城市天数/日期/预算/同行人/节奏/偏好/必去/避开），支持「改一项」回到对话。
- `components/plan/PlanForm.tsx`：复用现有字段（城市行/天数/日期/预算/交通/住宿/兴趣/补充），zod 校验。
- `components/plan/XhsNoteForm.tsx`：链接/正文 + 生成，调用 legacy 接口。
- `components/plan/PlanningStageTimeline.tsx`：9 阶段进度、耗时、当前阶段说明。
- `components/plan/QualityReviewCard.tsx`：五维评分、缺陷列表、修复轮次、风险提示。

**结果页（对齐现有 Vue 版信息架构）**
- `components/result/TripStickyBar.tsx`：返回、编辑/保存/取消、导出、审核徽标。
- `components/result/DayPills.tsx`、`DaySummaryCard.tsx`。
- `components/result/TripTimeline.tsx` + `SpotCard.tsx`、`MealCard.tsx`、`HotelCard.tsx`。
- `components/result/MapPanel.tsx`：整天路线（酒店→餐食→景点→回酒店）、模式切换、路线指引列表。
- `components/result/BudgetPanel.tsx`：只读展示 + 按天小计。
- `components/result/AiChat.tsx`（浮窗）、`AiCopilotBar.tsx`（一句话调整）、`AiReviewPanel.tsx`（AI 体检 + 一键修复）。
- **不迁移**：`TidyPlanModal`、`GraphPanel`、预算优化/改价入口。

### 6.4 状态与数据层

- `hooks/usePlanConversation.ts`：会话创建/发消息/恢复；`sessionId` 存 sessionStorage。
- `hooks/usePlanningJob.ts`：提交 job、SSE 订阅、阶段归并、完成后写入计划 session。
- `hooks/useTripPlan.ts`：读取/持久化行程、编辑模式、move/remove/swap/add/replace hotel；与旧版行为一致。
- `hooks/useAmapDayRoute.ts`：地图初始化（StrictMode 防重复）、标记、整天路线、模式切换、`fitView`。
- `lib/api.ts`：按域拆分 v2 planning / legacy xhs / result adjust|review|chat / settings；统一错误归一化。
- `lib/session.ts`：与旧版同 key 的 sessionStorage 读写（见 §6.6）。

### 6.5 交互与视觉

- 沿用现有视觉 token（主色 `#0f766e`、surface/border/文本层级）转换成 Tailwind theme + CSS variables；shadcn 组件做二次封装。
- 时间轴/卡片布局与 Vue 版一致，保证迁移不改变信息架构；移动端默认时间轴，地图与预算折叠。
- 审核不通过时顶部风险条（可展开未修复项），不阻断查看与导出。

### 6.6 兼容

- sessionStorage key 与 Vue 版保持一致（`tripPlan`/`graphData`/`planId`/`planMessage`/`targetBudget`/`mode`），旧历史在新结果页可直接打开。
- 设置项（Amap JS key / AI key）继续读 `/api/settings` + localStorage，key 名保持一致。
- 小红书模式复用既有接口与任务状态查询；不新增后端接口。
- 分享/刷新：`/result` 无 session 时显示空态并引导回 `/`。

---

## 7. 文件清单（新增/修改）

### 7.1 后端（新增）

```
modules/pom.xml（追加 planning）
modules/planning/pom.xml（依赖 core/ai/map/content/trip + starter-test）
modules/planning/src/main/java/com/zkry/planning/
  domain/{TripRequirements,RequirementDelta,ConversationTurnAnswer,PlanningSession,PlanningJob,
          PlanningStage,PlanningEvent,PlanningTraceEntry,PlannedRoute,PlannedDay,PlannedStop,
          PlanDefect,QualityReview,PlanningSnapshot}.java
  session/{PlanningSessionStore,InMemoryPlanningSessionStore}.java
  conversation/ConversationService.java
  extraction/{RequirementExtractionService,RequirementsMerger}.java
  planning/{CandidatePoolBuilder,PlanningStrategy,AiRoutePlanningStrategy,RuleRoutePlanningStrategy,
            PlanningStrategySelector,RoutePostProcessor,PlanAssembler,PlanningContext}.java
  validation/PlanConsistencyChecker.java
  review/{PlanQualityReviewService,ReviewGate,PlanRepairService}.java
  orchestration/{PlanningOrchestrator,PlanningEventPublisher}.java
modules/planning/src/main/resources/prompts/planning/
  conversation-system.md  requirements-extract-user.md  route-select-system.md  route-select-user.md
  quality-review-system.md  quality-review-user.md  route-repair-system.md  route-repair-user.md
modules/planning/src/main/resources/ticket-prices.json
app/src/main/java/com/zkry/api/planning/PlanningController.java
```

### 7.2 后端（修改）

- `modules/ai/.../TripstarAgent.java`：新增 `TRIP_REQUIREMENT_AGENT`、`TRIP_ROUTE_PLANNER_V2`、`TRIP_QUALITY_REVIEW_V2`、`TRIP_ROUTE_REPAIR`。
- `modules/ai/.../TripstarPrompt.java`：登记 §7.1 的 prompt 路径。
- `app/pom.xml`：增加 `planning` 依赖。
- `app/src/main/resources/application*.yml`：CORS/静态代理如需支持 5174；SSE 超时配置。
- `modules/trip/.../TripController.java`：旧 `/plan`、`/plan/advice` 标 `@Deprecated`（保留可用）。
- `TripPlanValidator`：确认 `calculateBudget/buildExactWeatherInfos` 可复用（已 public）。

### 7.3 前端（新增 React 应用 `TripStar-Web/`）

```
package.json  vite.config.ts  tailwind.config.ts  postcss.config.js  tsconfig*.json  components.json  index.html
src/main.tsx  src/App.tsx  src/router.tsx
src/styles/{index.css, tokens.css}
src/lib/{api.ts, http.ts, session.ts, utils.ts}
src/types/{trip.ts, planning.ts}
src/components/ui/*                        # shadcn 基础组件
src/components/plan/{ConversationPanel,RequirementSummary,PlanForm,XhsNoteForm,PlanningStageTimeline,QualityReviewCard}.tsx
src/components/result/{TripStickyBar,DayPills,DaySummaryCard,TripTimeline,SpotCard,MealCard,HotelCard,MapPanel,BudgetPanel,AiChat,AiCopilotBar,AiReviewPanel}.tsx
src/hooks/{usePlanConversation,usePlanningJob,useTripPlan,useAmapDayRoute}.ts
src/pages/{PlanWorkspace,Result}.tsx
src/__tests__/{requirements,planningJob,planSession}.test.ts(x)
e2e/{planning-flow,result-ai}.spec.ts
```

### 7.4 前端（旧 Vue）

- `TripStar-Frontend/` 不改动，继续 5173 运行；生产映射 `/legacy`（部署层配置，不在本仓库改代码）。

### 7.5 测试（新增）

```
modules/planning/src/test/java/com/zkry/planning/
  extraction/RequirementsMergerTest.java
  extraction/RequirementExtractionServiceTest.java      // mock AiStructuredOutputService
  planning/CandidatePoolBuilderTest.java
  planning/PlanningStrategySelectorTest.java
  planning/RoutePostProcessorTest.java
  validation/PlanConsistencyCheckerTest.java
  review/ReviewGateTest.java
  review/PlanRepairServiceTest.java                     // 0/1/2 轮、仍失败
  orchestration/PlanningOrchestratorTest.java           // 阶段顺序、失败、降级
app/src/test/java/com/zkry/api/planning/PlanningFlowIntegrationTest.java  // MockMvc + @MockBean
app/src/test/java/com/zkry/api/planning/PlanningBoundaryTest.java
```

---

## 8. 验证方案

### 8.1 自动化测试

1. **后端单元测试**（纯逻辑，无网络）：需求合并/归一化、候选池过滤、策略选择、后处理、硬校验、审核门控、修复轮次控制、编排阶段顺序。
2. **后端集成测试**（`@SpringBootTest` + MockMvc，`@MockBean` AI 与高德）：
   - 正常：3 轮对话 → ready → job → 审核 pass → completed；
   - 修复：首轮 review 返回 high 缺陷 → 修复 1 轮 → pass；
   - 失败降级：两轮仍不过 → completed 且 risk_notes 非空；
   - AI 不可用 → 规则策略 + review.degraded；
   - 缺信息 → 不创建 job，返回 questions；
   - 候选池为空 → job FAILED 且提示可读原因。
3. **前端单元测试**（Vitest + Testing Library）：需求卡渲染、SSE 阶段归并、sessionStorage 读写兼容、审核门控展示。
4. **前端构建**：`npm ci && npm run build`（含 `tsc -b`）。
5. **E2E 冒烟**（Playwright，两个 spec）：对话→自动规划→审核→结果页；结果页 AI 调整 + 导出。

### 8.2 端到端手工/脚本验证

1. 后端启动后，用临时 Node 脚本（%TEMP%，不入库）跑：创建会话 → 3 轮消息 → 自动 job → SSE 收阶段 → 断言阶段顺序、审核字段、plan 天数/景点数。
2. 浏览器（React 5174）：
   - 对话入口：「3 天北京，带爸妈，不想太赶」→ 追问预算 → 自动生成 → 阶段时间线 → 审核卡 → 结果页；
   - 表单入口：直接填表 → 生成 → 审核；
   - 笔记入口：贴正文 → 生成（legacy 接口）；
   - 结果页：地图整天路线、时间轴、AI 聊天改行程、AI 体检、历史、导出均可用；整理/图谱/预算优化入口不存在；
   - 移动端宽度下布局可用。
3. 旧版回归：http://localhost:5173 仍可打开并为只读回滚路径。
4. 数据兼容：旧 Vue 生成的历史行程，在 React `/result` 能打开并正常渲染。

### 8.3 边界场景清单（必须逐条覆盖）

- 只给城市 / 只给天数 / 只说「随便」；天数 >15、预算过低、日期早于今天；
- 多城市天数之和与总天数不一致；跨城日无景点；
- 带老人/婴儿/亲子 → 节奏与每日景点数被下调；
- 用户点名必去 + 明确避开；对话中途改口（城市/天数/预算）；
- AI 超时/不可用/输出不可解析；审核服务不可用；
- 小城市候选不足；城市地理编码失败；同日景点坐标缺失；
- 审核连续 2 轮不通过；修复后引入新缺陷；
- 刷新页面恢复会话；SSE 断线回退轮询；任务 TTL 过期；
- React StrictMode 下地图重复初始化；无 session 直接打开 `/result`。

---

## 9. 实施顺序

1. **后端脚手架与领域模型**：新建 `modules/planning`、pom、包结构、领域 DTO、`PlanningSessionStore`（含 TTL）、事件/阶段枚举；`mvn -pl modules/planning -am compile` 通过。
2. **需求获取**：prompt + `RequirementExtractionService` + `RequirementsMerger` + 单测（先测合并/归一化，再测解析失败回退）。
3. **规划策略**：`CandidatePoolBuilder`（先单测过滤/去重/评分）→ `RuleRoutePlanningStrategy`（保证可出结果）→ `AiRoutePlanningStrategy` → `RoutePostProcessor` → `PlanAssembler`（门票表/早餐/酒店/预算）。
4. **校验与审核**：`PlanConsistencyChecker` + 单测 → `PlanQualityReviewService`（prompt + 降级）→ `ReviewGate` + `PlanRepairService`（轮次控制单测）。
5. **编排与 API**：`PlanningOrchestrator`（阶段事件 + trace）→ `PlanningController`（REST + SSE）→ 集成测试（Mock AI/Amap）。
6. **React 工程与数据层**：`TripStar-Web` 初始化（Vite/TS/Tailwind/shadcn/Query/Router）→ `lib/api.ts`、`types`、`session` → `usePlanConversation` / `usePlanningJob`。
7. **React 规划工作台**：对话/表单/笔记三个 Tab + 阶段时间线 + 需求卡 + 审核卡。
8. **React 结果页**：地图、时间轴、预算、AI 聊天/调整/体检、导出；与 legacy session 兼容。
9. **裁剪与切换**：旧 Vue 挂 `/legacy`；新前端成为默认入口；隐藏未迁移工具。
10. **全链路验证**：§8 全部测试与边界清单逐条勾选；更新启动说明（两个前端端口）。

---

## 10. 决策与假设

1. **React 全量迁移**：新应用 `TripStar-Web` 承担规划工作台、结果页、历史与导出；不复用 Vue 组件，只复用后端契约与视觉 token。
2. **UI 栈**：Tailwind CSS 3.4 + shadcn/ui，组件按需生成；不引入重型 UI 框架。
3. **旧 Vue 前端保留**：`/legacy` 只读回滚，不再开发新功能。
4. **后端旧入口只读**：`Landing.vue` 对应 `/api/trip/plan` 与 `/plan/advice` 标 `@Deprecated` 但保留可用。
5. **会话内存存储**：`ConcurrentHashMap` + 2 小时 TTL + 最大会话数，接口抽象 `PlanningSessionStore`，后续可换 Redis/DB。
6. **SSE 而非 WebSocket**：v2 事件用 SSE，`GET /jobs/{id}` 轮询兜底；旧 WebSocket 不动（小红书模式继续用）。
7. **一次 LLM 调用完成回复+提取**：降低延迟并保证回复与结构化结果一致。
8. **AI 审核为生成链路的一环**，不是结果页手动操作；结果页 `AiReviewPanel` 继续保留（二次体检）。
9. **审核不通过自动修复 ≤2 轮**；仍不过则输出并标注风险，不阻断。
10. **不引入数据库**；不新增外部服务依赖；门票用静态表 + 估值标注。
11. **不迁移结果页工具集**（整理/预算优化/图谱）；后端实现保留给 legacy。
12. **小红书模式**保持现有链路，React 新前端复用其接口。
13. **i18n**：v2 React 先只做中文，英文资源暂不迁移（后续按需补）。
14. **测试策略**：核心域逻辑单测优先；后端集成打桩 AI/高德；前端 Vitest + Playwright 冒烟；用户已澄清不要求全量 TDD 流程。

---

## 11. 风险与回滚

| 风险 | 应对 |
| --- | --- |
| React 重写遗漏 Vue 结果页能力 | §6.3 组件清单逐项对齐；§8.2 手工对照检查表 |
| 地图在 React StrictMode 下重复初始化 | hook 内 `initialized` 守卫 + `useEffect` 清理 `destroy()` |
| SSE 被代理缓冲 | `GET /jobs/{id}` 轮询兜底；事件带递增序号 |
| Tailwind/shadcn 版本不兼容 | 锁定 Tailwind 3.4 + shadcn 当前 stable；`components.json` 固化别名 |
| 需求提取误判 | Java 归一化 + `missing_fields` 追问 + 需求卡片可回改 |
| 修复回路死循环 | 固定 2 轮上限 + 缺陷只修可修项 + trace 记录 |
| 旧历史/旧数据兼容 | 复用同名 sessionStorage key；旧 Vue 仍可打开 |
| 双前端端口混乱 | 文档固定：React 5174、Vue legacy 5173；生产 `/` 与 `/legacy` |
| 新后端模块影响现有构建 | 仅新增依赖，不改 `modules/trip` 对外 DTO；分阶段编译验证 |
