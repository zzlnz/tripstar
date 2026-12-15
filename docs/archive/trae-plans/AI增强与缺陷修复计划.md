# TripStar 阶段 7：AI 业务增强与缺陷修复计划

## 一、目标与范围

用户已确认只做 P1 + P2，注意算法，并修复天气容错 BUG、顺带审计其他缺陷。

**P1（本阶段必做）**

* A. AI 一句话改行程：结果页输入自然语言，AI 输出结构化操作并落到行程
* B. AI 行程体检：评分 + 问题清单 + 一键修复
* D. AI 预算优化：给定目标预算，输出 3 个省钱方案并可应用
* 天气 Agent 容错：修复小红书 2 天笔记生成失败

**P2（本阶段必做）**

* C. 可执行聊天：聊天回复携带 `actions`，确认后应用到行程；后端恢复多轮上下文
* F. AI 过程可视化：只读展示最近 AI Agent 调用（名称/状态/工具/耗时）

**明确不做（留到 P3）**：偏好记忆、流式生成、行前管家、骨架屏、移动端底部抽屉。

## 二、现状与根因

| 现象               | 证据                                                                                                                                            | 结论             |
| ---------------- | --------------------------------------------------------------------------------------------------------------------------------------------- | -------------- |
| 结果页没有 AI 参与      | `TripPlanAdjustService` 类注释“确定性行程调整服务（零 AI 依赖）”，switch 只有 8 个确定性 action                                                                       | 编辑、预算、换酒店全部规则化 |
| `ai_adjust` 契约空转 | `TripPlanAdjustRequest` 注释声明 `ai_adjust`，`TripPlanAdjustService.adjust` 无该分支，调用会抛“不支持的调整操作”                                                   | 现成的 AI 入口未实现   |
| 聊天是伪多轮、不能执行      | `ChatController` 只读 `message`/`trip_plan`，丢弃 `history`；`TripChatResponse` 只有 reply                                                            | AI 回复无法落到业务    |
| 体检能力被浪费          | `TripAiPlannerService.reviewXhsNotePlan` 只取 `ReviewResult.passed()` 做闸门，问题与建议被丢弃                                                              | 可产品化为 AI 体检    |
| 天气导致任务失败         | `XhsNoteMapResearchService.research` 天气阶段用 `requireMapContext`，缺 `map_context` 或 `realData=false` 直接抛 `BizException`；`validateMapContext` 无降级 | 与“预报未覆盖”设计冲突   |
| 旧计划导致 500        | `TripPlanResponseFactory.createKnowledgeGraph` 直接 `day.day_index() + 1`，为 null 时 NPE（线上已出现）                                                   | 需要空值兜底         |
| AI 异常变 500       | `AiAgentService` 失败抛 `IllegalStateException`，未包装成 BizException                                                                                | 新 AI 接口需统一错误   |
| 地图标记 HTML 注入风险   | `useAmapDayRoute.addMarker` 用模板字符串拼接 `attraction.name` 与 `image_url` 到 marker HTML                                                            | 需要转义           |

## 三、总体设计：AI 建议 → 结构化 ops → 确定性执行

1. 新增统一操作 DTO `AiAdjustOp`，只允许白名单：
   `remove_attraction`、`move_attraction`、`swap_days`、`add_attraction`（keyword 走高德搜索）、`replace_hotel`（keyword 可选）。
2. AI 只负责“翻译意图”，不直接改数据。所有 ops 由现有 `TripPlanAdjustService` 私有方法执行，随后统一 `TripPlanValidator.calculateBudget` 重算预算、`TripPlanResponseFactory` 重建图谱。
3. 防止幻觉：单次最多 8 个 op；天次/索引越界、关键词为空、重复景点一律跳过并计数，返回“已应用 N 处、跳过 M 处”；全部无效时返回原行程并说明原因。
4. 应用策略：
   * AI 改行程 / 体检修复：**直接应用 + 前端快照撤销**
   * 聊天修改 / 预算方案：**先展示建议，用户确认后应用**
5. Prompt 不传完整行程 JSON，新增 `TripPlanPromptContext` 紧凑投影（城市/日期/每天景点与索引/酒店/餐饮/预算），控制 token 与延迟。

## 四、后端改动（TripStar-Java）

### 4.1 天气容错（BUG 修复）

文件：`modules/trip/src/main/java/com/zkry/trip/service/XhsNoteMapResearchService.java`

* 新增 `optionalWeatherContext(taskId, label, Optional<MapAgentResult>)`：
  * 结构化结果为空、`map_context` 为空、`realData=false` 时返回 `MapPlanningContext.empty(TravelDataSource.AMAP, label + "暂不可用，已按预报未覆盖处理：" + safe(message))`，并记 WARN。
* `research()` 第 86-90 行天气阶段改用该方法；酒店餐饮补充仍保留 `requireMapContext` 严格校验（缺酒店应失败）。
* `mergeMapContexts` 的 `realData = !mergedCities.isEmpty()` 已能保证 POI 数据存在时整体仍为真实数据；`TripPlanValidator.buildExactWeatherInfos` 已会把缺失日期标为“预报未覆盖”，无需再改。
* 预期：小红书 2 天笔记不再因天气中断，天气列显示“预报未覆盖”。

### 4.2 `day_index` 空值兜底（BUG 修复）

文件：`modules/trip/src/main/java/com/zkry/trip/service/TripPlanResponseFactory.java`

* `createKnowledgeGraph` 改为带索引循环：`int dayIndex = day.day_index() == null ? i : day.day_index()`，节点 id、文案“第 N 天”、酒店/景点/餐饮 id 全部使用该值。
* 保持 `safe()` 对 null 名称/日期的处理。

### 4.3 新增 DTO

`modules/trip/src/main/java/com/zkry/trip/dto/`：

* `AiAdjustOp.java`：`record AiAdjustOp(String type, Integer day_index, Integer item_index, Integer target_day_index, String keyword)`
* `AiAdjustPlan.java`：`record AiAdjustPlan(String summary, List<AiAdjustOp> ops)`
* `TripReviewIssue.java`：`record TripReviewIssue(String id, String severity, String title, String detail, List<AiAdjustOp> ops)`
* `TripReviewReport.java`：`record TripReviewReport(int score, Map<String, Integer> dimensions, List<TripReviewIssue> issues, String summary)`
* `BudgetOptimizeProposal.java`：`record BudgetOptimizeProposal(String id, String title, String description, Integer estimated_saving, List<AiAdjustOp> ops)`

已有 DTO 变更：

* `TripPlanAdjustRequest` 增加 `List<AiAdjustOp> ops` 字段（Jackson 反序列化兼容；Java 构造点仅测试，如有需补参数）。
* `TripChatResponse` 增加 `List<AiAdjustOp> actions` 字段，构造点 `ChatController` 同步更新。

### 4.4 Agent / Prompt / 变量注册

* `modules/ai/src/main/java/com/zkry/ai/agent/TripstarAgent.java` 增加：
  `TRIP_AI_ADJUST("trip-ai-adjust-agent")`、`TRIP_HEALTH_REVIEW("trip-health-review-agent")`、`TRIP_BUDGET_OPTIMIZER("trip-budget-optimizer-agent")`
* `modules/ai/src/main/java/com/zkry/ai/prompt/TripstarPrompt.java` 增加：
  `AI_ADJUST_SYSTEM/USER`、`HEALTH_REVIEW_SYSTEM/USER`、`BUDGET_OPTIMIZE_SYSTEM/USER`、`CHAT_ACTION_SYSTEM/USER`
* `modules/ai/src/main/java/com/zkry/ai/prompt/TripstarPromptVariable.java` 增加：
  `INSTRUCTION`、`TARGET_BUDGET`、`PLAN_CONTEXT`、`CHAT_HISTORY`
* 新增资源文件（`modules/ai/src/main/resources/prompts/tripstar/`）：
  * `ai-adjust-system.md`：只输出 JSON；白名单 ops；不虚构地点；不改日期/天数/城市；最多 8 个 op；`summary` 用中文一句话。
  * `ai-adjust-user.md`：`{{plan_context}}`、`{{instruction}}`、`{{target_budget}}`、`{{format}}`
  * `health-review-system.md` / `health-review-user.md`：维度 pace/budget/transport/weather/adaptation，各 0-100；问题 severity 为 high/medium/low；每条问题最多 3 个修复 op。
  * `budget-optimize-system.md` / `budget-optimize-user.md`：给 3 个方案，按预计节省降序；方案只能用白名单 ops。
  * `chat-action-system.md` / `chat-action-user.md`：输出 `{reply, actions}`，仅当用户明确要求改行程时给 actions，最多 4 个。

### 4.5 AI 改行程（P1-A）

新增 `modules/trip/src/main/java/com/zkry/trip/service/TripPlanPromptContext.java`

* `static String build(TripPlan plan)`：输出紧凑文本（城市、日期、Day 索引、景点索引+名称+门票、酒店名称+价格、餐饮、预算）。用于 ai\_adjust / review / budget 三个 Prompt。

新增 `modules/trip/src/main/java/com/zkry/trip/service/TripPlanAiAdjustService.java`

* 依赖 `AiStructuredOutputService`、`PromptResourceService`。
* `Optional<AiAdjustPlan> plan(String planId, TripPlan plan, String instruction, Integer targetBudget)`：
  * 渲染 `AI_ADJUST_SYSTEM/USER`，`FORMAT = structuredOutputService.format(AiAdjustPlan.class)`
  * `callForObject(TripstarAgent.TRIP_AI_ADJUST, AiAdjustPlan.class, ...)`
  * 异常包装为 `BizException("AI 调整失败：" + ex.getMessage())`，不返回 500 原始堆栈。

修改 `TripPlanAdjustService`

* 注入 `TripPlanAiAdjustService`。
* `switch` 增加：
  * `ai_adjust`：`instruction` 非空校验 → 调 AI → `applyOps` 应用 → `message = summary + "（已应用 N 处调整）"`；ops 为空时返回原行程，`message` 说明未产生可执行调整。
  * `apply_ops`：`request.ops()` 非空校验 → 直接应用 → `message = "已应用 N 处调整"`。
* 新增私有 `ApplyOutcome applyOps(List<DayPlan> days, List<AiAdjustOp> ops)`：
  * 遍历（上限 8），按 type 调用 `removeAttraction/moveAttraction/swapDays/addAttraction/replaceHotel`
  * 捕获单条 `BizException` 跳过并累计 `skipped`
  * 返回 `applied` / `skipped` 计数
* 预算与图谱逻辑保持原样（`validator.calculateBudget` + `TripPlanResponseFactory.fromPlan`）。

### 4.6 AI 行程体检（P1-B）

新增 `modules/trip/src/main/java/com/zkry/trip/service/TripPlanReviewService.java`

* `TripReviewReport review(String planId, TripPlan plan)`：
  * 渲染 `HEALTH_REVIEW_SYSTEM/USER`（`PLAN_CONTEXT`、`FORMAT`）
  * `callForObject(TripstarAgent.TRIP_HEALTH_REVIEW, TripReviewReport.class, ...)`
  * 结果清洗：score 夹在 0-100；dimensions 缺省补 0；issues 截断到 6 条；每条 ops 截断到 3 个。
  * AI 不可用/解析失败 → `BizException("AI 体检失败：" + reason)`。

修改 `app/src/main/java/com/zkry/api/trip/TripController.java`

* 注入 `TripPlanReviewService`，新增：
  `@PostMapping("/plan/{planId}/review")`，请求体 `TripPlanAdjustRequest`（只取 `plan`），返回 `TripReviewReport`。
* 日志记录 planId、issue 数、score、耗时。

### 4.7 AI 预算优化（P1-D）

新增 `modules/trip/src/main/java/com/zkry/trip/service/TripBudgetOptimizeService.java`

* `List<BudgetOptimizeProposal> optimize(String planId, TripPlan plan, Integer targetBudget)`：
  * 用 `TripPlanValidator.calculateBudget` 计算当前总额；目标为空时按当前总额 -15% 作为默认目标
  * 渲染 `BUDGET_OPTIMIZE_*`，`callForObject(TripstarAgent.TRIP_BUDGET_OPTIMIZER, ...)`
  * 过滤 `estimated_saving <= 0` 的方案，最多 3 条；空结果时 `BizException("AI 没有给出可执行的省钱方案")`
* `TripController` 增加 `POST /plan/{planId}/budget-optimize`，请求体 `{plan, target_budget}`（复用 `TripPlanAdjustRequest` 的 `plan`/`budget` 字段），返回 `Map.of("current_total", ..., "proposals", proposals)`。

### 4.8 可执行聊天（P2-C）

新增 `modules/trip/src/main/java/com/zkry/trip/service/TripChatService.java`

* `TripChatResponse ask(TripChatRequest request)`：
  1. 优先结构化：渲染 `CHAT_ACTION_SYSTEM/USER`（`MESSAGE`、`TRIP_PLAN`、`CHAT_HISTORY`、`FORMAT`），`callForObject(TripstarAgent.TRIP_CHAT, TripChatAnswer.class, ...)`
  2. 解析失败时回退现有纯文本 `TRIP_CHAT` 调用（保持旧行为）
  3. `TripChatAnswer` 内部 record：`(String reply, List<AiAdjustOp> actions)`，actions 截断 4 个
* 修改 `ChatController`：
  * 请求类型改 `TripChatRequest`（Jackson 直接绑定），使用 `history` 拼多轮上下文（最近 6 条）
  * 返回 `TripChatResponse(success, reply, actions)`
  * 保留“AI 未配置”提示

### 4.9 AI 过程可视化（P2-F）

修改 `modules/ai/src/main/java/com/zkry/ai/service/AiPromptTraceService.java`

* 增加内存环形缓冲（最多 50 条）`RecentTrace(agent, threadId, status, tools, elapsedMs, createdAt)`，在 `write()` 成功/失败时追加；不包含提示词与模型输出。

新增 `app/src/main/java/com/zkry/api/ai/AiTraceController.java`

* `GET /api/ai/traces?limit=10`，返回最近调用摘要（agent/threadId/status/tools/elapsedMs/createdAt），按时间倒序。

## 五、前端改动（TripStar-Frontend）

### 5.1 类型与 API

`src/types/index.ts`

* `TripPlanAdjustRequest.action` 联合类型增加 `'ai_adjust' | 'apply_ops'`，增加 `ops?: AiAdjustOp[]`
* 新增 `AiAdjustOp`、`TripReviewIssue`、`TripReviewReport`、`BudgetOptimizeProposal`、`AiTraceItem`
* `ChatMessage` 增加 `actions?: AiAdjustOp[]`、`applied?: boolean`
* `TripChatResponse` 增加 `actions?: AiAdjustOp[]`

`src/services/api.ts`

* 新增：`reviewTripPlan(planId, plan)`、`optimizeTripBudget(planId, plan, targetBudget)`、`listAiTraces(limit)`
* `adjustTripPlan` 签名不变（复用）

### 5.2 结果页 AI 改造

新增 `src/components/result/AiCopilotBar.vue`

* 位置：`Result.vue` 中 `<TripStickyBar>` 与 `<main class="workspace-grid">` 之间，编辑态隐藏
* UI：输入框 + 3 个示例胶囊（“第二天轻松点”“少走路，带老人”“把预算压到 1500”）+ “AI 调整”按钮 + loading
* 逻辑：提交前快照 `props.plan` → `adjustTripPlan(planId, {plan, action:'ai_adjust', instruction})` → `emit('applied', resp)`
* 结果区：显示 `resp.message` + 本地 diff（新增/移除景点、换酒店、互换天次、预算变化）+ “撤销”按钮
* emits：`applied(resp)`、`restore(snapshot)`

新增 `src/components/result/AiReviewPanel.vue`

* 右侧新 tab“AI 体检”：分数环、5 个维度条、问题列表（severity 颜色）、每条“一键修复”
* 打开 tab 时调用 `reviewTripPlan`；修复调用 `adjustTripPlan(..., {action:'apply_ops', ops})`，成功后 `emit('applied', resp)`
* 空态/错误态用 `.tj-empty`

新增 `src/components/result/BudgetOptimizeModal.vue`（或直接内嵌 BudgetPanel）

* 预算面板顶部“AI 省预算”按钮 → 输入目标金额 → 展示 3 个方案（标题/说明/预计节省）→ “应用”调用 `apply_ops`

修改 `src/components/result/BudgetPanel.vue`

* 头部增加“AI 省预算”按钮与方案列表；新增 props `plan`、`planId`；emits `applied(resp)`

修改 `src/components/result/TripSidebar.vue`

* `SidebarTab` 增加 `'ai'`；tabs 改为 4 个文字 tab + 展开按钮，grid/flex 自适应

修改 `src/components/result/AiCopilotBar.vue` 相关装配 `src/views/Result.vue`

* 传入 `plan`、`plan-id`；`@applied="applyAdjustResponse"`；`@restore="restorePlan"`
* 新增 `applyOps(ops)` 处理器：`adjustTripPlan(..., {action:'apply_ops', ops})` → `applyAdjustResponse`
* 目标：Result.vue 仍 ≤ 330 行

修改 `src/composables/useTripPlan.ts`

* 新增 `applyOps(ops)` 与 `restorePlan(snapshot)`（还原快照 + `persistPlan` + `persistHistory` + 重绘）
* 返回这两个方法

### 5.3 聊天与 AI 过程

修改 `src/components/chat/ChatMessageList.vue`

* assistant 消息若带 `actions`，渲染“AI 建议修改 N 处”卡片 + “应用到行程 / 忽略”
* 点击应用后 emit `apply-ops(actions)` 并把该消息标记 `applied`

修改 `src/components/AIChat.vue`

* 解析 `res.data.actions`，写入最新 assistant 消息
* 新增 emit `apply-ops`，向上传给 `Result.vue`
* 关闭窗口或重新提问时不清空已应用标记

修改 `src/components/chat/ChatWindow.vue`

* 头部增加 `header-extra` slot（放“AI 过程”按钮）

新增 `src/components/chat/AiTracePanel.vue`

* 点击“AI 过程”展开：最近 10 条 `AiTraceItem`（agent、状态、工具、耗时），无提示词内容；空态 `.tj-empty`

修改 `src/views/Result.vue`

* `<AIChat :trip-plan="tripPlan" @apply-ops="handleApplyOps" />`；`handleApplyOps` 复用 `applyOps`

### 5.4 旧数据归一化与安全修复

新增 `src/utils/plan.ts`

* `normalizeTripPlan(raw)`：补 `day_index`（按数组下标）、`date`、`attractions/meals` 数组、`weather_info`、`budget` 缺省值，返回 `TripPlan | null`

修改 `src/composables/useTripPlan.ts`

* `loadFromSession` 用 `normalizeTripPlan` 解析，避免旧历史缺字段导致后端 500

修改 `src/composables/useTripHistory.ts`

* `openPlan` 写入 sessionStorage 前调用 `normalizeTripPlan`

修改 `src/composables/useAmapDayRoute.ts`

* 新增 `escapeHtml()`，对 marker 的 `label`、`title`、`imageUrl` 转义，避免 AI/用户内容注入 HTML

## 六、接口契约汇总

| 方法   | 路径                                        | 请求                                                     | 响应                                         |
| ---- | ----------------------------------------- | ------------------------------------------------------ | ------------------------------------------ |
| POST | `/api/trip/plan/{planId}/adjust`          | `action: "ai_adjust"`，`plan`、`instruction`、可选 `budget` | `TripPlanResponse`（message 为 AI 摘要 + 应用数量） |
| POST | `/api/trip/plan/{planId}/adjust`          | `action: "apply_ops"`，`plan`、`ops`                     | `TripPlanResponse`                         |
| POST | `/api/trip/plan/{planId}/review`          | `{ plan }`                                             | `TripReviewReport`                         |
| POST | `/api/trip/plan/{planId}/budget-optimize` | `{ plan, budget }`                                     | `{ current_total, proposals[] }`           |
| POST | `/api/chat/ask`                           | `{ message, trip_plan, history[] }`（history 本次开始生效）    | `{ success, reply, actions[] }`            |
| GET  | `/api/ai/traces?limit=10`                 | -                                                      | `AiTraceItem[]`                            |

天气容错不改变任何接口；失败时行程继续生成，`weather_info` 为“预报未覆盖”。

## 七、假设与决策

1. AI 直接改行程 + 前端快照撤销；聊天与预算方案先预览后应用（降低误操作）。
2. ops 上限 8、聊天 actions 上限 4、体检问题上限 6；非法 op 跳过并统计。
3. Prompt 使用紧凑行程投影，不传完整 JSON，控制 token 与延迟。
4. AI 不可用/解析失败时返回明确中文错误，不改动原行程。
5. 不引入新依赖、不加流式输出、不改存储键、不做多语言。
6. 后端错误统一 `BizException`，由现有 `GlobalExceptionHandler` 转 4xx/业务提示。
7. 酒店餐饮补充仍严格校验；只有天气允许降级。
8. `TripPlanResponse` 结构不变，AI 变更摘要通过 `message` 返回；前端 diff 由快照对比计算。

## 八、实施顺序

1. 后端 BUG 修复：天气容错、`day_index` 兜底、AI 错误包装；`mvn -DskipTests package`；重启后端；复测小红书 2 天笔记
2. 后端 P1：ops DTO → Prompt → `TripPlanAiAdjustService` → `TripPlanAdjustService` 两个 action；curl 验证
3. 后端 P1：review、budget-optimize 接口；curl 验证
4. 后端 P2：chat actions + traces；curl 验证
5. 前端 P1：类型/API → AiCopilotBar → AI 体检 tab → 预算优化
6. 前端 P2：聊天 action 卡片 + AI 过程面板
7. 前端 BUG 修复：旧数据归一化、marker 转义
8. 构建 + 全量浏览器回归 + 报告

## 九、验证

### 后端

* `mvn -DskipTests package` 零错误；重启 `app/target/app-0.0.1-SNAPSHOT.jar`
* curl 用例：
  * `ai_adjust`：“第二天轻松一点，少走路” → `success=true`，至少 1 处变更，预算重算
  * `apply_ops`：手工 ops（删景点）→ 景点减少、图谱更新
  * `review`：返回 score、issues；把某天塞 5 个景点，应出现“节奏过满”类问题
  * `budget-optimize`：目标低于当前总额 → 3 个方案、预计节省 > 0
  * `chat`：“把酒店换成便宜的” → `actions` 非空；“附近有什么好吃的” → `actions` 为空
  * `traces`：返回最近调用，无提示词内容
* 日志检查：天气降级为 WARN，不出现 `BizException` 中断；无 NPE

### 前端

* `npm.cmd run build` 零错误、零 unused
* 浏览器回归：
  1. AI 条：输入 → 摘要 + 变更清单 + 行程变化；撤销恢复
  2. AI 体检：tab 打开 → 分数/问题；一键修复生效
  3. AI 省预算：目标 1000 → 3 方案；应用后总额下降
  4. 聊天“把酒店换便宜点” → 回复含“应用到行程”；应用后酒店变化
  5. AI 过程面板：显示 agent/状态/耗时
  6. 旧回归抽样：Day 切换、卡片聚焦、预算改价、编辑取消、地图三模式、图谱、导出 JSON、首页两种模式生成
* 1280/1024/768/640 四档无横向滚动
* 控制台无 Vue warning/error

### 输出物

* 每步之后更新任务清单；最终输出构建结果（耗时/体积/哈希）与回归明细（总数/通过/失败/阻塞）。
