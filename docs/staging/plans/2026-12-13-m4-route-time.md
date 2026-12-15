# M4 实施计划：真实路网耗时矩阵

spec: docs/PLAN-OVERVIEW.md §8
milestone: M4
前置: M3 时间轴判官已完成

## 已确定决策

- 新增 `RouteTimeService`：`minutes(mode, from, to, city)`；驾车走真实路径；公交首版估算（已于 2026-12-13 补为真实公交路径）。
- 缓存 key = `mode|起点四位坐标|终点四位坐标|城市`，TTL 7 天，LRU 1000 条；只缓存成功结果。
- 高德返回 null、异常或超时：回退 `GeoUtils.minutes`；连续 2 次失败熔断 5 分钟，避免拖慢规划。
- 接入点：
  - `PlanConsistencyChecker` 的 `LEG_TOO_LONG` 用真实耗时；
  - `TimelineJudge` 的站点与回酒店路段用真实耗时，餐食段仍估算。
- 每天真实查询上限 5 段：酒店→首站、站间、末站→酒店；超出后回退估算。
- 外部失败不阻塞规划：所有异常只降级，不改变任务状态。

## 任务

- [x] T1: RouteTimeService 与单测
  goal: 实现真实耗时查询、缓存、失败回退与熔断。
  files: modules/planning/.../support/RouteTimeService.java; RouteTimeServiceTest.java
  acceptance: 命中缓存、null/异常降级、transit 不请求高德、连续失败熔断

- [x] T2: 接入校验与时间轴
  goal: LEG_TOO_LONG 与时间轴仿真使用真实耗时，并限制每天查询次数。
  files: PlanConsistencyChecker.java; TimelineJudge.java; 单测
  acceptance: 真实耗时可改变到达时间与超长路段判定；每天真实查询 ≤5 段

- [x] T3: 全量验证与文档
  goal: 后端测试、真实自驾任务、E2E 通过；更新计划与总览。
  files: docs/staging/plans/2026-12-13-m4-route-time.md; docs/PLAN-OVERVIEW.md; docs/ROADMAP.md
  acceptance: mvn test；自驾任务日志出现真实路径；E2E 2 个通过

## 验证结果（2026-12-13）

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 通过（缓存命中、null/异常降级、连续失败熔断、transit 不请求高德、真实耗时改变到达时间、每天 ≤5 段） |
| 真实自驾任务 `588442a99364` | `TRANSPORT=自驾`，`ai-free+repair+repair+repair` 完成，审核 84 分 |
| 真实路径日志 | 高德驾车 16/14/35/45/39/8/16 分钟；遇到 QPS 限流后重试成功，未阻塞规划 |
| Playwright E2E | 2 个通过 |

补充：真实任务最终 `TIMELINE WALKING_LOAD_HIGH×2`，说明真实耗时已参与时间轴判定。

## 后续补齐（2026-12-13）

- [x] 公交真实路径：`RouteTimeService` 支持 `transit`，走高德 `/v5/direction/transit/integrated`，使用返回的分钟数；无路线/异常仍回退 `GeoUtils`。
- [x] 缓存持久化：落盘 `~/.tripstar/route-time-cache.json`，启动加载、每 10 次写入落盘一次、`@PreDestroy` 兜底；坏文件静默忽略，测试可注入临时路径。
- [x] 跨天路径矩阵预计算：`precomputeCrossDay(days, mode, city)` 在一致性校验前预热「当天相邻段」与「相邻天所有站点两两组合」，最多 24 段；跨天重排后的新落点可直接命中缓存。
- [x] 测试：transit 真实路径、跨实例持久化、跨天矩阵预热（2 天 2+2 站 → 当天 2 段 + 跨天 4 段，共 6 段）且二次全部命中。
- 仍不做：全城市任意两点矩阵（只预热实际行程用到的段）。

## 明确不做（本计划）

- ~~不接公交真实路径~~（已于 2026-12-13 补齐）。
- ~~不做跨天路径矩阵预计算~~（已补齐相邻段与跨天衔接段；仍不做全城市任意两点矩阵）。
- ~~不持久化缓存~~（已落盘 `~/.tripstar/route-time-cache.json`）。
