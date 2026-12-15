# 千问4 Max + 算法骨架与 AI 协作规划方案（v3）

## 1. 目标与验收

### 1.1 目标

1. 将全局 AI 模型切换为 DashScope `qwen4-max`（千问4 Max），保留运行时设置覆盖能力。
2. 把 v2 行程规划从「AI 主导选点」改为「算法先确定骨架 → AI 在骨架内做有限选择 → 算法评分与确定性修复 → AI 独立审核」。
3. 用算法保证结构正确：城市/天数、每日景点数、片区聚类、酒店、餐食、必去/避开、通勤时长、空天与重复。
4. AI 只负责其擅长的部分：在每天给定的候选短名单内选点、给当天主题，不能改酒店/餐食/天数/配额。
5. 最终路线由算法评分择优：AI 选择与算法贪心选择同时打分，取更优；AI 失败或输出非法时自动回退算法结果。

### 1.2 验收标准

- `/api/settings` 返回的 `openai_model` 为 `qwen4-max`；AI 调用日志/trace 能看到新模型。
- 新规划任务返回的 `strategy_used` 为 `hybrid-*`，结果页能看到「算法骨架 · AI 选点」标记。
- 生成结果满足：每天 2~4 个景点（轻松/带老人小孩 2 个）、无空天、无重复、必去包含、避开不出现、每天午晚餐各 1 个、同城酒店一致、单程通勤不超过现有阈值。
- AI 输出非法 ID/数量越界/漏选时必须被算法纠正，不产生不可用路线。
- AI 不可用时仍能产出满足硬约束的规则骨架路线。
- 现有后端 51 个测试、前端 16 个单测、2 个 Playwright E2E 全部通过，并新增骨架/评分/修复测试。

---

## 2. 现状分析（证据）

### 2.1 AI 模型配置

- 默认模型：[application.yml](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/app/src/main/resources/application.yml#L12-L19) 中 `spring.ai.dashscope.chat.options.model=${AI_DASHSCOPE_CHAT_MODEL:qwen3.8-flash}`。
- 运行时覆盖：`runtime_settings.json` 中 `openai_model=qwen3.8-flash`，会覆盖启动默认值。
- 模型解析：[AiTextService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/ai/src/main/java/com/zkry/ai/service/AiTextService.java#L78-L108) 每次调用从 `OPENAI_MODEL` 读取，构造 `DashScopeChatOptions.model(model).multiModel(true)`；未配置时默认 `qwen-plus`。
- 配置初始化：[TripstarRuntimeSettingsService.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/common/core/src/main/java/com/zkry/common/core/config/TripstarRuntimeSettingsService.java#L35-L53) 默认模型参数为 `qwen-plus`。
- 设置入口：`/api/settings` 的 `openai_model` 可在前端 [SettingsDialog.tsx](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Web/src/components/layout/SettingsDialog.tsx) 修改并持久化。
- 已确认 DashScope 模型调用 ID 为 `qwen4-max`，`qwen4-max-preview` 已下线并自动路由到 `qwen4-max`。

### 2.2 v2 规划现状

- 候选池：[CandidatePoolBuilder.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/planning/CandidatePoolBuilder.java) 已做黑名单、距离、评分、同名/连锁去重、必去/避开过滤，输出 `CandidateCatalog`。
- 策略选择：[PlanningStrategySelector.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/planning/PlanningStrategySelector.java#L27-L33) 每城候选 ≥4 时选 AI 策略，否则规则策略。
- AI 选点：[AiRoutePlanningStrategy.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/planning/AiRoutePlanningStrategy.java#L55-L79) 把整城候选和需求一次性交给模型，模型自由决定每天景点、酒店、餐食；Java 只做非法 ID 过滤、空天补齐（最少 2 个）和配额截断。
- 规则策略：[RuleRoutePlanningStrategy.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/planning/RuleRoutePlanningStrategy.java) 按城市块就近取点，能出结果但不做片区聚类/评分。
- 收口：[RoutePostProcessor.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/planning/RoutePostProcessor.java) 做日内最近邻 + 2-opt、餐食锚定、酒店按质心选择。
- 校验：[PlanConsistencyChecker.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/validation/PlanConsistencyChecker.java) 输出空天、超量、餐食缺失、重复、必去缺失、避开命中、单程过长、远郊过多等缺陷。
- 审核/修复：[PlanningOrchestrator.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/orchestration/PlanningOrchestrator.java) 在生成后做确定性校验 → AI 审核 → AI 修复 ≤2 轮 → 组装。
- 现有问题：结构性问题（片区、配额、空天、餐食）主要靠 AI 审核/修复事后兜底；模型表现波动时会出现一天 1 个景点、跨片区、酒店/餐食不合理，算法没有在生成前把结构确定下来。

---

## 3. 方案总览

```
用户需求
  → 候选池提纯（已有，确定性）
  → RouteSkeletonBuilder：城市/天数、片区聚类、每日配额、必去锁定、酒店、餐食、短名单（新增，确定性）
  → HybridRoutePlanningStrategy：
       ├─ 算法贪心路线（骨架短名单 TopN）
       └─ AI 受限选择（只选每天短名单内的景点 + 主题）
     → RouteQualityScorer 对两条路线打分，取更优
  → RoutePostProcessor（已有：排序/2-opt/餐食/酒店收口）
  → PlanConsistencyChecker（已有）
  → DeterministicRouteRepairer（新增：结构缺陷确定性修复）
  → PlanQualityReviewService（已有：独立 AI 审核）
  → PlanRepairService（已有：剩余定性问题的 AI 修复 ≤2 轮）
  → PlanAssembler（已有）
```

核心原则：**结构由算法决定，AI 在结构内做偏好选择；算法始终拥有最终否决权。**

---

## 4. 详细改动

### 4.1 模型切换为 `qwen4-max`

| 文件 | 改动 |
| --- | --- |
| `TripStar-Java/app/src/main/resources/application.yml` | `AI_DASHSCOPE_CHAT_MODEL` 默认值改为 `qwen4-max`，注释说明千问4 Max。 |
| `TripStar-Java/common/core/.../TripstarRuntimeSettingsService.java` | 构造参数默认值 `spring.ai.dashscope.chat.options.model` 改为 `qwen4-max`。 |
| `TripStar-Java/modules/ai/.../AiTextService.java` | 兜底默认模型改为 `qwen4-max`；新增 `supportsMultiModel(model)`：`qwen4-max`、`qwen3.8-flash`、含 `vl` 的模型返回 true，其他返回 false，避免非多模态模型被强制走多模态端点。 |
| `TripStar-Java/runtime_settings.json` | 本地生效配置的 `openai_model` 改为 `qwen4-max`（该文件为本地运行时配置，需实际更新，否则会覆盖 `application.yml`）。 |
| `TripStar-Java/.env.example` | `AI_DASHSCOPE_CHAT_MODEL=qwen4-max`。 |
| `TripStar-Web/src/components/layout/SettingsDialog.tsx` | 模型输入改为带预设的 `select`：`qwen4-max`（默认）、`qwen3.8-flash`、`qwen-plus`，仍允许手填。 |
| 规划调用超时 | 路线选择 60s、审核 60s、修复 60s、需求提取 45s；保持 `enableThinking=false`、`maxToken=2048`，失败时沿用现有紧凑重试。 |

说明：`qwen4-max` 支持结构化输出与多模态理解，保留 `.multiModel(true)`；若实际调用返回端点不匹配，按 `supportsMultiModel` 结果降级为非多模态调用，并在日志中记录。所有 Agent（v2 对话/路线/审核/修复、legacy 规划/问答/小红书）共用该运行时模型，切一次全局生效。

### 4.2 新增算法骨架 `RouteSkeletonBuilder`

新增文件：

```
modules/planning/src/main/java/com/zkry/planning/domain/RouteSkeleton.java
modules/planning/src/main/java/com/zkry/planning/domain/DaySkeleton.java
modules/planning/src/main/java/com/zkry/planning/planning/RouteSkeletonBuilder.java
modules/planning/src/main/java/com/zkry/planning/support/PlanningGeoPolicy.java
```

`DaySkeleton` 字段（全部由 Java 生成，AI 不可修改）：

```java
record DaySkeleton(
    int dayIndex,
    String city,
    String zoneName,                 // 片区展示名，例如「故宫·景山」
    MapPoint zoneAnchor,             // 片区质心
    List<String> shortlistAttractionIds, // 6~8 个候选，按评分/偏好/距离排序
    List<String> lockedAttractionIds,    // 必去或算法锁定
    int minStops,
    int maxStops,
    boolean remoteDay,
    boolean transferDay,
    String hotelId,                  // 同城统一酒店
    List<String> mealPoiIds,         // 午餐/晚餐已确定
    String themeHint                 // 算法给的主题提示
) {}
```

`RouteSkeleton` 持有 `List<DaySkeleton> days`、`String strategyNote`、`int deterministicScore`。

#### 4.2.1 生成规则（决策已定）

1. **城市/天数**：直接使用 `PlanningContext.dayCities()`，不改用户需求。
2. **每日配额**：
   - `relaxed`/带老人/带小孩：`min=2, max=2`；
   - `normal`：`min=2, max=4`；
   - `intense`：`min=3, max=4`；
   - 跨城首日（`transferDay`）：`max = max(1, max-1), min=1`；
   - 远郊日：`min=1, max=1`。
3. **远郊判定**：新增 `PlanningGeoPolicy.remoteKm(drive)`：公共交通 25km、自驾 35km，与现有校验阈值一致，`PlanConsistencyChecker` 改为引用同一策略类。
4. **必去锁定**：先把 `must_see` 对应的候选按位置分配到最近片区的天；若必去是远郊点，则单独占一个远郊日。必去数量超过总容量时，优先保留必去，超出的非必去景点由确定性修复器裁剪，并在 trace 记录风险。
5. **片区聚类**（确定性）：
   - 城市内候选分为「市区点」和「远郊点」；
   - 市区点按「评分降序 → 偏好匹配 → 距市中心升序」排序；
   - 用 k-means++ 风格选种子：第一个种子取评分最高点，后续种子取离已有种子最远的点，`k = 该城市市区天数`；
   - 每个点分配到最近种子，单天容量不超过 `maxStops`；容量不足的簇合并到最近簇；
   - 每簇生成 `zoneName`（取簇内前两名景点名的短名，≤10 字）与 `zoneAnchor`（簇内坐标均值）。
6. **短名单**：每天取该簇内候选，按「必去/锁定 → 评分降序 → 偏好匹配 → 距 zoneAnchor 升序」排序，截取 8 个；不足时从同城邻近簇补足，但不得跨城。
7. **酒店**：同城统一选择 `catalog.hotelIds(city)` 中使「到该城所有片区锚点距离之和」最小的酒店；评分高者优先打破平局。
8. **餐食**：每天午餐取距 `zoneAnchor` 最近的餐厅，晚餐取距酒店最近的餐厅，品牌去重；候选耗尽时允许复用，保证午晚餐各 1 个；无餐厅候选时留空，交给确定性修复器/校验提示。
9. **主题提示**：`zoneName` + 评分最高景点名，≤10 字；AI 可覆盖，但必须 ≤10 字。
10. **两个骨架变体**：对聚类种子做「从评分最高点开始」与「从距中心最近点开始」两种初始化，分别生成骨架并用 `RouteQualityScorer` 打分，取高分者；平局取第一个，保证确定性。

### 4.3 新增 `RouteQualityScorer`（算法评分）

新增文件：`modules/planning/src/main/java/com/zkry/planning/planning/RouteQualityScorer.java`

输入 `PlanningContext` + `PlannedRoute`，输出 `RouteScore(int total, Map<String,Integer> breakdown, boolean hardValid)`。

- **硬约束（不满足直接判定无效）**：
  - 含 `avoid` 名称：无效；
  - 缺 `must_see`：无效；
  - 空天、重复景点、单日超 `maxStops`、跨城景点：无效；
  - 每天午晚餐不足 2 个：无效。
- **软评分（0~100 加权）**：
  - 通勤 30 分：按每天「酒店 → 景点 → 返回酒店」估算总分钟，越低越高分（使用 `GeoUtils.minutes`，与校验口径一致）；
  - 评分 20 分：所选景点高德评分均值；
  - 偏好 15 分：命中 `preferences` 的景点占比；
  - 均衡 10 分：每天景点数方差越小越高；
  - 餐食 10 分：午餐距首站、晚餐距酒店越近越高；
  - 酒店 10 分：酒店到当天片区的平均距离；
  - 必去/远郊 5 分：必去全部覆盖、远郊日不超限。
- 该评分只用于「AI 路线 vs 算法贪心路线」择优和日志/trace，不替代独立 AI 审核。

### 4.4 新增 `HybridRoutePlanningStrategy`（默认策略）

新增文件：`modules/planning/src/main/java/com/zkry/planning/planning/HybridRoutePlanningStrategy.java`

流程：

1. `RouteSkeletonBuilder.build(context)` 生成骨架（含两个变体择优）。
2. `buildGreedyRoute(skeleton)`：每天按短名单顺序取 `minStops..maxStops` 个，跳过已用，保证必去锁定；酒店/餐食直接用骨架结果，生成 `PlannedRoute`，策略 id `hybrid-algo`。
3. `callAiSelection(skeleton)`：一次 AI 调用，输出 `SkeletonChoiceAnswer`；输入只包含：
   - 需求摘要；
   - 每天：城市、片区名、`shortlist`（ID=名称(评分,类型)）、已锁定必去、`min/max`、已确定酒店/餐食 ID；
   - 明确要求：只能从当天短名单选，数量在 `min..max`，不得改酒店/餐食/天数，必去必须保留，主题 ≤10 字。
4. `validateAiChoice`：逐天校验 ID 是否在当天短名单、数量是否在区间、是否重复、必去是否齐全；非法天用算法 TopN 补齐，非法 ID 丢弃。所有天都非法时直接返回贪心路线。
5. 生成 `aiRoute`（id `hybrid-ai`），用 `RouteQualityScorer` 分别评分 `aiRoute` 与 `greedyRoute`；
   - `aiRoute` 评分 ≥ 贪心路线：选 AI 路线；
   - 否则选贪心路线，并记录 `ai_rejected`。
6. 记录日志与 trace：骨架天数、AI 选中数、AI 被拒原因、最终策略 id。
7. AI 调用异常/为空：直接返回贪心路线，不抛错。

新增领域契约：

```java
record SkeletonChoiceAnswer(List<SkeletonDayChoice> days, String strategy_note) {}
record SkeletonDayChoice(Integer day_index, List<String> attraction_ids, String theme) {}
```

新增提示词：

```
modules/planning/src/main/resources/prompts/planning/skeleton-select-system.md
modules/planning/src/main/resources/prompts/planning/skeleton-select-user.md
```

原 `route-select-system/user.md` 保留给旧 `AiRoutePlanningStrategy`（可通过配置回滚），不删除。

### 4.5 新增确定性修复器 `DeterministicRouteRepairer`

新增文件：`modules/planning/src/main/java/com/zkry/planning/planning/DeterministicRouteRepairer.java`

在 `PlanConsistencyChecker` 之后、AI 审核之前执行，只修结构性问题，不改变用户约束：

| 缺陷 | 确定性修复 |
| --- | --- |
| `EMPTY_DAY` | 从当天同城候选（优先骨架短名单，缺失时用同城未用候选）按评分/距离补到 `minStops`。 |
| `TOO_MANY_STOPS` | 保留必去与高评分点，裁掉评分最低/最远的点直到 `maxStops`。 |
| `DUPLICATE_STOP` | 用同城未使用候选按短名单顺序替换。 |
| `MUST_SEE_MISSING` | 插入到必去点最近的、未满员的天；满员则替换该天评分最低的非必去点。 |
| `AVOID_INCLUDED` | 直接移除并用同城候选替换。 |
| `MEAL_MISSING` | 午餐取距首站最近、晚餐取距酒店最近的未用餐厅；品牌去重，候选不足允许复用。 |
| `LEG_TOO_LONG` | 先尝试天内重排（复用 `RoutePostProcessor`），仍超限则替换为距酒店/片区更近的候选。 |

修复后重新跑 `RoutePostProcessor` 与 `PlanConsistencyChecker`，最多 2 轮；每次修复写入 trace：`AUTO_FIX fixed=N remaining=M`。AI 审核仍独立执行；AI 修复只处理剩余定性/偏好问题。

### 4.6 编排与策略选择改动

- [PlanningOrchestrator.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/orchestration/PlanningOrchestrator.java)：
  - 注入 `DeterministicRouteRepairer`。
  - `VALIDATING` 阶段后增加确定性修复步骤；修复后重新校验。
  - `PLANNING` 日志记录最终策略 id（`hybrid-ai`/`hybrid-algo`）。
  - AI 修复轮次后继续走确定性修复 + 校验，保证修复不引入结构缺陷。
- [PlanningStrategySelector.java](file:///c:/Users/32149/Desktop/LeeFly/TripStar-Java/modules/planning/src/main/java/com/zkry/planning/planning/PlanningStrategySelector.java)：
  - 注入 `@Value("${tripstar.planning.strategy:hybrid}")`，支持 `hybrid|ai-led|rule` 三种模式，默认 `hybrid`。
  - `hybrid`：每城候选满足 `hasMinimumCoverage(2, cities)` 时选 `HybridRoutePlanningStrategy`，否则规则策略。
  - 保留 `AiRoutePlanningStrategy` 作为 `ai-led` 回滚模式。
  - 选择原因写入 trace（现有日志扩展）。
- 组装层不改变 `TripPlan` 契约；结果页仍使用同一套 DTO。

### 4.7 前端透明度（小改动）

- `TripStar-Web/src/lib/session.ts`、`src/pages/PlanWorkspace.tsx`：把 `snapshot.strategy_used` 写入 session（新 key `planStrategy`），onCompleted 时一并保存。
- `TripStar-Web/src/hooks/useTripPlan.ts`：读取 `planStrategy`。
- `TripStar-Web/src/components/result/TripStickyBar.tsx`：在模式徽标旁显示：
  - `hybrid-ai` → `算法骨架 · AI 选点`
  - `hybrid-algo` → `算法骨架 · 自动选点`
  - 其他保持原模式标签。
- 审核卡 `strategyUsed` 使用真实策略，不再根据 `planModeLabel` 猜测。
- `SettingsDialog.tsx` 模型预设见 4.1。

### 4.8 测试计划

新增/修改后端测试：

```
modules/planning/src/test/java/com/zkry/planning/planning/
  RouteSkeletonBuilderTest.java
  RouteQualityScorerTest.java
  HybridRoutePlanningStrategyTest.java
  DeterministicRouteRepairerTest.java
  PlanningStrategySelectorTest.java（改为 hybrid/ai-led/rule 三模式）
modules/planning/src/test/java/com/zkry/planning/orchestration/
  PlanningOrchestratorTest.java（增加 AUTO_FIX trace 与 hybrid 策略）
modules/ai/src/test/java/com/zkry/ai/service/
  AiModelCapabilitiesTest.java（supportsMultiModel）
app/src/test/java/com/zkry/api/planning/
  PlanningFlowIntegrationTest.java（默认 hybrid，断言 strategy_used 前缀）
```

前端测试：

- 现有 `planComponents`/`planningJob`/`session` 测试保持。
- 新增 `strategy badge` 渲染断言（若实现 4.7）。

E2E：

- `e2e/planning-flow.spec.ts` 增加断言：结果页出现「算法骨架 · AI 选点/自动选点」徽标。
- `e2e/result-ai.spec.ts` 保持通过。

---

## 5. 决策与假设

1. **模型 ID** 使用 `qwen4-max`；`qwen4-max-preview` 已下线，不写入默认值。
2. **全局切换**：v2 与 legacy 共用 `OPENAI_MODEL`，切一次全部生效；仍可通过设置页/环境变量覆盖。
3. **算法优先**：城市/天数、片区、配额、酒店、餐食、短名单全部由 Java 决定；AI 只在短名单内选景点与主题。
4. **AI 拥有否决权**：AI 路线必须通过算法评分和硬约束，低于贪心路线时被拒绝。
5. **结构修复不交给 AI**：空天、超量、重复、必去缺失、避开、餐食缺失由 `DeterministicRouteRepairer` 修复；AI 修复仅处理剩余定性建议。
6. **默认策略 hybrid**，保留 `ai-led`/`rule` 配置回滚；不删除旧策略类。
7. **不新增数据库/外部服务**；沿用现有候选目录、高德、审核、SSE 契约。
8. **耗时控制**：每任务 AI 调用次数不增加（骨架选择 1 次 + 审核 1 次 + 必要时修复 ≤2 次）；qwen4-max 超时上调到 60s。

---

## 6. 实施顺序

1. **模型切换**：改 `application.yml`、`TripstarRuntimeSettingsService`、`AiTextService`、`.env.example`、本地 `runtime_settings.json`；验证 `/api/settings` 与一次真实 AI 调用。
2. **算法骨架**：新增 `PlanningGeoPolicy`、`RouteSkeleton`/`DaySkeleton`、`RouteSkeletonBuilder`；先写单测覆盖聚类/配额/必去/避开/酒店/餐食。
3. **评分与择优**：新增 `RouteQualityScorer` 与单测。
4. **Hybrid 策略**：新增 `SkeletonChoiceAnswer`/`SkeletonDayChoice`、提示词、`HybridRoutePlanningStrategy`；覆盖 AI 合法/非法/失败/低于贪心四种路径。
5. **确定性修复**：新增 `DeterministicRouteRepairer` 并接入 Orchestrator；补修复测试与编排 trace 测试。
6. **策略选择与回滚**：改造 `PlanningStrategySelector`，更新测试；确保 `hybrid` 默认、`ai-led`/`rule` 可切换。
7. **前端透明度**：保存真实策略、结果页徽标、设置页模型预设。
8. **全量验证**：`mvn test`、`npm test`、`npm run build`、`npm run test:e2e`，以及一次真实 API 全链路质量检查。

---

## 7. 验证清单

### 7.1 自动化

```bash
# 后端
cd TripStar-Java
mvn test

# 前端
cd TripStar-Web
npm test
npm run build
npm run test:e2e
```

### 7.2 API/真实链路

1. `GET /api/settings` → `data.openai_model == "qwen4-max"`。
2. 创建表单任务（北京 2 天，必去故宫，避开环球影城）：
   - `strategy_used` 以 `hybrid-` 开头；
   - 每天景点数在 2~4（带老人 2）；
   - 故宫出现、环球影城不出现；
   - 每天午晚餐各 1 个；同城酒店一致；
   - `review.dimensions` 五维齐全；
   - trace 中若有修复，包含 `AUTO_FIX`。
3. 对话入口：3 轮内 ready → job → 结果页，策略徽标显示「算法骨架 · AI 选点」。
4. AI 不可用（临时禁用 Key）：仍返回满足硬约束的 `hybrid-algo` 路线，不静默失败。
5. 旧 Vue 5173 与 `/legacy` 入口不受影响。

### 7.3 质量对比

- 记录改造前后同一需求的：总通勤分钟、平均评分、每日景点数方差、必去覆盖率、审核分数。
- 目标：通勤分钟不升、每日景点数方差下降、必去覆盖 100%、审核分数不低于改造前。

---

## 8. 风险与回滚

| 风险 | 应对 |
| --- | --- |
| `qwen4-max` 结构化输出/端点不兼容 | 保留 `qwen3.8-flash` 配置回滚；`supportsMultiModel` 自动降级多模态；首次失败走紧凑重试。 |
| 骨架算法对小城市候选不足 | 候选不足时回退 `rule`；短名单不足允许同城邻近簇补足；必去超容量时记录风险。 |
| AI 选择质量仍波动 | 算法评分择优，AI 低于贪心即被拒绝；审核/修复链路保留。 |
| 改造成本/回归风险 | 策略选择支持 `hybrid|ai-led|rule` 配置回滚；旧类与旧提示词不删除。 |
| 结果页策略标记不准确 | 只保存 `strategy_used` 原值，不做前端猜测。 |
