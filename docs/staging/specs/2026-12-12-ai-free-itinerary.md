# AI 自由编排行程（ai-free）设计

日期：2026-12-12
状态：待用户确认
范围：后端规划链路 + 前端策略展示 + 验证
milestone: M1（见 docs/ROADMAP.md）

## 1. 目标

把行程编写的主导权交回 AI：AI 直接产出完整行程（每天景点、顺序、主题、安排说明、酒店、午晚餐），程序不再预先写死片区、短名单、每日景点。

程序只负责三件事：

1. **事实**：坐标、票价、预算、天气、开放时间由程序回填，AI 不产出数字。
2. **护栏**：校验硬约束，违规时定向返修；修不好则用算法骨架路线兜底。
3. **展示**：结果页、审核、导出、地图。

默认策略切换为 `ai-free`；`hybrid`（v3 算法骨架 + AI 短名单）、`ai-led`（v2）、`rule` 保留为回滚模式。

## 2. 契约

### 2.1 输入

AI 一次调用拿到：

- 需求摘要（`RequirementsFormatter`）
- 全城候选清单：景点 `A`、酒店 `H`、餐厅 `R`，格式 `ID=名称(评分,类型)`，可按城市分组
- 舒适度建议（**非硬约束**）：城市与天数、同行人、节奏、偏好、必去、避开、参考片区、参考每日数量

说明：骨架仍会生成，但只作为“参考建议”和兜底路线，不再限制 AI 选题范围。

### 2.2 输出

```java
record FreeRouteAnswer(List<FreeRouteDay> days, String strategy_note) {}
record FreeRouteDay(
    Integer day_index,
    List<String> attraction_ids,
    String hotel_id,
    String lunch_id,
    String dinner_id,
    String theme,      // ≤10 字
    String narrative   // 1~2 句当天安排理由，≤80 字，可空
) {}
```

- `day_index` 从 0 开始，允许模型返回 1 基序号，程序按现有规则归一化。
- 只能引用候选目录中的 ID；跨城 ID、未知 ID 一律丢弃。
- 不输出坐标、价格、时长、天气。

### 2.3 策略 id

| 策略 id | 含义 |
| --- | --- |
| `ai-free` | AI 自由编排并被采纳 |
| `ai-free+repair` | AI 编排 + 审核后修复（沿用现有后缀规则） |
| `skeleton-fallback` | AI 失败、违规修不好或评分明显更低，改用算法骨架路线 |
| `hybrid-ai` / `hybrid-algo` | 旧 v3 模式，保留可回滚 |

## 3. 不变量（程序强制）

- 必去（`must_see`）必须出现；避开（`avoid`）不得出现。
- 每天必须有景点；景点不得重复；不得跨城。
- 每天景点数：
  - 普通：2~4
  - 轻松 / 带老人 / 带小孩：2（抵达日 1）
  - 高强度：3~4
  - 远郊日：1
  - 跨城抵达日：1~3
- 同一城市连续住宿段内，酒店一致。
- 每天午、晚餐各 1 个，ID 必须属于当天城市。
- 单程通勤不超过既有阈值（公交 120 分钟 / 自驾 90 分钟）。
- 每天至少 1 个景点来自对应城市；不足时由程序补齐或兜底。
- 备选点：每天最多 2 个，必须同城、未出现在正式行程中、不是避开项；不计入每日配额，不参与校验与评分。

## 4. 生成与护栏流程

```
需求 + 全城候选（+ 骨架参考）
  → AI 自由起草（1 次，60s；失败紧凑重试 1 次）
  → 程序归一化：丢弃非法 ID、去掉避开、跨城/重复处理
  → 程序补事实：坐标/票价/预算/天气
  → 确定性校验（PlanConsistencyChecker）
  → 有结构缺陷：定向 AI 返修（带缺陷清单，≤2 轮）
  → 每轮后：保留点位、优化动线的收口 + 校验 + 评分
  → 仍不合格：算法骨架路线兜底
  → 两条路线评分择优（AI 优先，3 分容差）
  → 独立 AI 审核 → 现有 AI 修复（≤2 轮）→ 组装（生成备选点）
```

### 4.1 定向返修

- 复用现有缺陷结构 `PlanDefect`（code/severity/dayIndex/target/detail）。
- 返修输入：需求 + 当前路线 + 缺陷清单 + 全城候选；要求模型只改有问题的天。
- 返修输出仍为 `FreeRouteAnswer`，程序只合并合法改动。
- 最多 2 轮；无改善或仍存在 high 缺陷时停止。

### 4.2 酒店与餐食

- 同城连续天若 AI 给了不同酒店：取该段出现次数最多的酒店，其余天覆盖，并写 trace。
- 餐食保留 AI 的选择；缺失、跨城或未知 ID 时，按“午餐贴首站、晚餐贴酒店”就近补齐。
- 不强制跨天品牌去重（AI 自由编排），重复品牌只作为审核建议。

### 4.3 顺序与收口

- AI 给出每天的点位集合与**建议顺序**；程序在**不改变当天点位集合**的前提下做最近邻 + 2-opt 动线优化，减少折返。
- 结果页标注「已优化动线」，AI 的叙事顺序体现在主题与安排说明里；不因为动线优化改写 AI 的文案。
- 仅当某天单程超阈值时，才替换为更近的候选，并写 trace。
- `RoutePostProcessor` 增加“保留 AI 酒店/餐食 + 仅优化动线”模式；旧模式保持不变。

### 4.4 择优规则

- 基线路线：`RouteSkeletonBuilder` + 贪心 + 收口，策略 id `skeleton-fallback`。
- 用 `RouteQualityScorer` 给两条路线打分。
- 采用 AI 路线当且仅当：
  1. AI 路线硬约束通过；且
  2. `aiScore.total >= skeletonScore.total - 3`（3 分容差，保留 AI 编排感）。
- 否则采用骨架路线，trace 记录拒绝原因（硬违规 / 分数差 / AI 不可用）。

### 4.5 备选点池

- 生成时机：组装阶段由程序生成，不依赖 AI 输出。
- 选取规则：同城候选、未在本行程使用、不是避开项；距当天首站（无首站时用酒店/城市中心）由近到远、评分高者优先，每天 1~2 个。
- 数据结构：`DayPlan` 新增可选 `alternatives`（`List<Attraction>`），保留旧构造器以兼容现有 10 处 `DayPlan` 构造；前端 `DayPlan` 类型加可选字段。
- 展示：结果页当天时间轴底部显示「备选：xxx、xxx」，不进入正式配额、不参与预算与校验。
- 本次只做“可见备选”，一键替换与行中推荐放到后续。

## 5. 代码改动清单

新增：

- `modules/planning/.../domain/FreeRouteAnswer.java`
- `modules/planning/.../domain/FreeRouteDay.java`
- `modules/planning/.../planning/AiFreeRoutePlanningStrategy.java`
- `modules/planning/src/main/resources/prompts/planning/free-route-system.md`
- `modules/planning/src/main/resources/prompts/planning/free-route-user.md`

修改：

- `PlanningStrategySelector`：新增 `ai-free` 模式并设为默认；hybrid/ai-led/rule 保留。
- `TripstarPrompt`：新增 free-route 提示词常量。
- `RoutePostProcessor`：增加“保留 AI 酒店/餐食、仅优化动线”的收口模式。
- `PlanningOrchestrator`：PLANNING 阶段记录选中策略与兜底原因；AI 修复后仍走确定性归一化。
- `PlanAssembler` + `DayPlan`：组装时生成并回填每天 1~2 个备选点；`DayPlan` 增加可选 `alternatives` 与旧签名兼容构造器。
- `application.yml`：`tripstar.planning.strategy` 默认值改为 `ai-free`。
- 前端 `TripStickyBar`：`ai-free` → 「AI 编排」；`skeleton-fallback` → 「AI 编排 · 算法兜底」。
- 前端结果页时间轴：展示当天「备选」景点；`types/trip.ts` 的 `DayPlan` 加可选 `alternatives`。
- 前端 session 策略存储不变（仍存 `strategy_used` 原值）。

复用不变：

- `RouteSkeletonBuilder`、`RouteQualityScorer`、`PlanConsistencyChecker`、`DeterministicRouteRepairer`、`PlanRepairService`、`PlanQualityReviewService`。

## 6. 失败模式

| 情况 | 处理 |
| --- | --- |
| AI 超时 / 空返回 / 解析失败 | 直接使用 `skeleton-fallback` |
| AI 输出大量非法 ID、某天变空 | 定向返修 1 次；仍空则同城候选补足；仍失败则骨架兜底 |
| 必去缺失 | 定向返修；仍缺失则插入最近未满员天；无法插入则骨架兜底 |
| 酒店跨城/不存在 | 覆盖为同城合法酒店（优先 AI 同城选择） |
| 餐食缺失/跨城 | 就近补齐 |
| 单程超阈值 | 定向返修该天；仍超限则替换更近候选 |
| 城市可用景点不足 | 沿用现有友好提示，不产出残缺行程 |

## 7. 测试与验收

单测：

- `AiFreeRoutePlanningStrategyTest`：合法自由稿被采纳；非法 ID 丢弃；必去缺失返修；酒店不一致归一；AI 空返回/抛错回退。
- `PlanningStrategySelectorTest`：默认 `ai-free`；`hybrid|ai-led|rule` 仍可选。
- `RoutePostProcessorTest`：动线优化后点位集合不变；AI 餐食被保留、缺失时补齐。
- `PlanAssemblerTest`（或现有组装测试）：备选点同城、未使用、非避开、每天 ≤2。
- `PlanningOrchestratorTest`：trace 出现 `AI_FREE_ACCEPT` / `SKELETON_FALLBACK`。
- 前端测试：结果页渲染「备选」条目；`ai-free` 徽标。

集成/真实验收：

- 北京 2 天、带老人、必去故宫、避开环球影城：
  - `strategy_used` 以 `ai-free` 开头（AI 正常时）
  - 每天 2 个景点；故宫在、环球不在；每天午晚餐各 1；同城酒店一致
  - 审核五维齐全；结果页能看到「备选」条目
- 临时让 AI 不可用：返回 `skeleton-fallback` 路线，结构仍满足硬约束。
- 现有后端 81、前端 19 单测与 2 个 Playwright 用例保持通过。

## 8. 不在本次范围

- 细分时间块（上午/下午/晚上）与交通方式建议：模型给出的时间容易与真实通勤/开放时间冲突，先由程序计算时长。
- 天气驱动的天次重排。
- 删除 `RouteSkeletonBuilder`：它继续作为参考与兜底。
- 多轮工具调用式规划（让 AI 主动查地图/门票）。
- 备选点的一键替换、行中“附近推荐”与 AI 主动提议备选：本次只做程序生成的可见备选。

### 8.1 后续可借鉴（圆周旅迹）

| 优先级 | 技术/算法 | 映射到我们 | 价值 |
| --- | --- | --- | --- |
| P0 | 时间轴仿真 + 行程判官 | 扩展 `PlanConsistencyChecker`：到达/离开时间、游览时长、缓冲、用餐窗口、开放/闭馆、预约提前量 | 把“三天内容只够玩两天”变成可计算 |
| P0 | 真实路网耗时矩阵 | `GeoUtils` / `RoutePostProcessor`：相邻点走真实路径规划并缓存，替代直线×1.35 | 公交/步行耗时更准，单程超限判断更可靠 |
| P0 | POI 实体对齐/父子景点合并 | `CandidatePoolBuilder`：同名分店、父子景区（西湖 vs 太子湾）合并 | 解决实际出现的“同一景区重复” |
| P1 | 对话式顺延 + 版本回退 | AI 调整/`apply_ops`：改一个点，后续时间自动顺延；保留历史快照 | 行中调整体验 |
| P1 | 解析后勾选/待规划池 | 小红书笔记入口：先出点位清单，用户勾选再生成 | 降低误提取影响 |
| P2 | 天气自适应重排、附近推荐（MMR）、多人协作 | 新能力 | 依赖实时数据/协作架构，暂缓 |

## Working notes

- 纯 AI 主导的风险是 v2 的老问题：空天、超量、跨城、酒店乱跳。本次不靠“写死行程”解决，而靠校验 + 定向返修 + 骨架兜底。
- 动线参考圆周旅迹：AI 定点位与叙事，算法只优化顺序，不改变点位集合。
- 备选点池参考圆周旅迹的“待规划地点”：先做可见备选，替换能力后续补。
- 方案 B（骨架软约束 + AI 提案破例）留作后续增强，不与本次冲突。
- 未来若模型稳定，可把 3 分容差调小或改为“硬约束通过即采纳”。
