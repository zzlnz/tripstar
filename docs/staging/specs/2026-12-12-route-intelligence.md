# 路线智能增强（M2~M4）设计

日期：2026-12-12
状态：待实现（M1 之后按里程碑推进）
milestone: M2 / M3 / M4（见 docs/ROADMAP.md）

本文件记录从圆周旅迹借鉴的三项“路线智能”能力。每项独立可上线，按里程碑顺序推进；先做 M2（成本最低、立刻修复已知重复问题），再做 M3，最后 M4。

---

## M2：POI 实体对齐与父子景区合并

### 问题

实际生成中出现过「杭州西湖风景名胜区-太子湾公园」与「杭州西湖风景名胜区」同时入选，用户看到的是同一景区重复。当前 `CandidatePoolBuilder` 只按括号分店名去重（`stripBranch`），无法识别父子景区。

### 决策

contract:
- 在 `CandidatePoolBuilder.buildAttractions` 内增加“同城父子景点合并”，输出目录不变。
- 合并只发生在同城、同类型族、坐标距离 ≤ 2km、名称存在包含关系（较短名是较长名的前缀/子串，且长度差 ≥ 2）时。

invariant:
- 合并后同城候选里不存在互为父子关系的两个景点。
- 互补景点不误合并：如「故宫」与「景山公园」名称不构成包含关系，必须同时保留。
- 合并保留评分更高者；评分相同保留名称更短者（更可能是父级/标准名）。

test:
- 「西湖风景名胜区」+「西湖风景名胜区-太子湾公园」→ 只保留一个。
- 「故宫博物院」+「故宫」→ 只保留一个。
- 「故宫」+「景山公园」→ 两个都保留。
- 两城同名景区不互相合并。

deferred:
- 拼音/别名模糊匹配；跨平台名称对齐；子景点作为“园中园”单独展示。

### 实现位置

- `modules/planning/.../planning/CandidatePoolBuilder.java`
- 纯函数辅助方法便于单测；不改 `CandidateCatalog` 契约。

---

## M3：时间轴判官

### 问题

当前 `PlanConsistencyChecker` 只检查空天、超量、重复、必去/避开、单程耗时、远郊日，不模拟“一天能否走完”。审核是定性判断，无法稳定发现“开放时间冲突、用餐窗口错过、步行强度过高”。

### 决策

contract:
- 新增确定性检查，输出 `PlanDefect`（复用现有 code/severity/dayIndex/target/detail）。
- 新增缺陷码：
  - `OPEN_TIME_CONFLICT`（high/medium）：到达时间落在开放时间之外；仅在 `openTimeKnown=true` 时判定。
  - `DAY_OVERRUN`（medium）：当天结束时间晚于 20:00。
  - `MEAL_WINDOW_MISS`（medium）：午餐不在 11:30~13:30、晚餐不在 17:30~19:30 的合理窗口。
  - `WALKING_LOAD_HIGH`（medium）：当天步行/游览总时长超过同行人阈值。
- 时间轴模型：每天 09:00 出发；每站 = 路程分钟 + 游览分钟 + 10 分钟缓冲；午餐 45 分钟、晚餐 60 分钟；最后回酒店。

invariant:
- 只在 `openTimeKnown=true` 时判定开放时间，不猜测未知数据。
- 时间轴只用于“判官提示/审核输入”，不直接改写 AI 行程；修复仍交给 AI 返修或后续版本。
- 不重复报 `LEG_TOO_LONG`：时间轴只报整体与窗口问题。

data:
- 开放时间来自 `MapPoi.openTimeToday/openTimeWeek`（`AmapMapContextService` 已采集，`ItineraryTidyService` 已有解析逻辑，可抽公共解析器）。
- 游览时长先按类型估算：博物馆/博物院 120 分钟，公园 90 分钟，风景名胜 150 分钟，其他 90 分钟。

test:
- 未知开放时间不报 `OPEN_TIME_CONFLICT`。
- 18:30 到达故宫（16:30 闭馆）→ 报冲突。
- 午餐 15:00 → 报 `MEAL_WINDOW_MISS`。
- 正常一天不产生新缺陷。

deferred:
- 预约提前量、场次/演出时间、排队时长、实时人流。

---

## M4：真实路网耗时矩阵

### 问题

`GeoUtils.minutes` 用直线距离 ×1.35 + 经验速度，无法处理隔江、单行道、公交绕行。通勤评分与“单程超限”判断会偏差。

### 决策

contract:
- 新增 `RouteTimeService`（planning 模块）：`minutes(PlanningContext, MapPoint from, MapPoint to)`，内部按当天交通方式选择步行/驾车/公交。
- 失败或超时回退 `GeoUtils.minutes`，不阻塞规划。
- 结果缓存：key = `mode|fromLng,fromLat(5位)|toLng,toLat(5位)`，TTL 7 天，进程内 LRU。

invariant:
- 只对路线中的**相邻点**取真实耗时（含酒店→首站、末站→酒店），不构造全量 N×N 矩阵。
- 每日相邻请求数 ≤ 5；整单 ≤ 天数 × 5。
- 外部接口失败时结果仍可用（回退估算）。

data:
- 高德路径规划接口（步行/驾车），公交接口复杂度高，首版可只用步行/驾车，公交继续用估算。
- 缓存命中率作为日志指标输出。

test:
- 客户端返回固定耗时 → 评分/校验使用真实值。
- 客户端异常 → 回退估算，不抛错。
- 同一坐标第二次请求命中缓存，不重复调用。

deferred:
- 公交/地铁真实换乘、实时路况、多点矩阵 API、按小时路况。

---

## 依赖与顺序

1. M2 独立，无外部依赖，先做。
2. M3 依赖 M2 的候选去重（避免同一景区时间轴重复计算），并在 M1 的 AI 返修链路上输出缺陷。
3. M4 依赖高德路径规划配额；先接步行/驾车，公交保持估算。

## 与 M1 的边界

- M1（ai-free）只做“AI 自由编排 + 护栏 + 备选点池”，不包含本文件的检查项与真实耗时。
- M3 的缺陷会进入现有 `PlanConsistencyChecker` → `DeterministicRouteRepairer` → AI 审核/返修链路，不需要改 AI 提示词结构。
