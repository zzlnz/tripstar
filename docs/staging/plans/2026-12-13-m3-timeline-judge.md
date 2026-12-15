# M3 实施计划：时间轴判官

spec: docs/PLAN-OVERVIEW.md §7
milestone: M3
前置: M1.6 每站起止时间、M2 候选合并已完成

## 已确定决策

- 判官是确定性检查，挂在 `PlanConsistencyChecker` 末尾，AI 自由编排与 Orchestrator 共用同一套结果。
- 仿真模型：09:00 从酒店（无酒店用城市中心）出发；每站 = 路程 + 游览 + 10 分钟缓冲；午餐 45 分钟、晚餐 60 分钟；最后回酒店。
- 站点已有 AI 起止时间时优先使用；缺失时按类型估算：博物馆 120、公园 90、风景名胜 150、其他 90。
- 开放时间只在高德明确返回 `openTimeKnown=true` 且能解析出 `HH:mm-HH:mm` 时判定；未知/无法解析不报。
- 用餐窗口：午餐 11:30-13:30、晚餐 17:30-19:30；午餐安排在上午站点之后、晚餐在 17:30 之后。
- 步行强度阈值：带老人/带娃/轻松 300 分钟，紧凑 600 分钟，其余 450 分钟（游览 + 通勤）。
- 新增缺陷码：`OPEN_TIME_CONFLICT`（high）、`DAY_OVERRUN`、`MEAL_WINDOW_MISS`、`WALKING_LOAD_HIGH`（medium），均带原因/影响/建议。
- Orchestrator 在 VALIDATING 阶段记录 `TIMELINE` trace，便于排查触发了哪些时间轴规则。

## 任务

- [x] T1: 时间轴仿真与单测
  goal: 实现开放时间、用餐窗口、20:00 收尾、步行强度判定。
  files: modules/planning/.../validation/TimelineJudge.java; TimelineJudgeTest.java
  acceptance: 覆盖未知开放时间不报、18:30 到闭馆景点报冲突、15:00 午餐报窗口、正常一天零缺陷

- [x] T2: 接入一致性校验与 trace
  goal: 把时间轴缺陷并入确定性校验，并在任务 trace 里标注触发规则。
  files: PlanConsistencyChecker.java; PlanningOrchestrator.java
  acceptance: 现有校验/编排测试不回归

- [x] T3: 全量验证与文档
  goal: 后端测试、真实任务、E2E 通过；更新计划与总览。
  files: docs/staging/plans/2026-12-13-m3-timeline-judge.md; docs/PLAN-OVERVIEW.md; docs/ROADMAP.md
  acceptance: mvn test；真实任务 trace/审核可用；E2E 2 个通过

## 验证结果（2026-12-13）

| 检查 | 结果 |
| --- | --- |
| 后端 `mvn test` | 通过（新增 9 个时间轴用例，覆盖四类缺陷与开放时间解析） |
| 真实任务 `0b19b33bd4fc` | `ai-free` 完成；VALIDATING 记录 `缺陷=0`，说明正常路线未被误报；审核链路正常 |
| Playwright E2E | 2 个通过 |
| 规则验证 | 18:30 到 16:30 闭馆景点 → `OPEN_TIME_CONFLICT`；15:00 午餐 → `MEAL_WINDOW_MISS`；19:30 后回酒店 → `DAY_OVERRUN`；带老人 420 分钟游览 → `WALKING_LOAD_HIGH`；未知开放时间不报 |

说明：真实任务本次未触发时间轴缺陷，属于正常路线；缺陷码行为由单测与 `TIMELINE` trace 共同保证。

## 第二轮加深（完成度补强）

- 确定性缺陷并入最终审核：时间轴等规则问题即使 AI 未复述，也会出现在结果页审核卡。
- 去重规则：时间轴按「code + 天」去重；其他缺陷按「code + 天 + target」，避免 AI 措辞不同导致重复。
- AI 审核 `day_index` 归一化：提示词约定 1 基、全程填 0；后端统一转 0 基（全程转 -1），修复前端「Day1 显示成第 2 天」的问题。
- Trace 增强：首轮与最终复核都写 `TIMELINE CODE×N`；发生缺陷合并时写 `REVIEW_MERGE 并入确定性缺陷 N 项`。
- 边界用例：跨夜开放（18:00-02:00）、开闭馆边界、全角冒号、空天、缺餐、超短站点。

验证补强：

| 检查 | 结果 |
| --- | --- |
| 真实任务 `28fbbd443632` | trace：`TIMELINE WALKING_LOAD_HIGH×1` → 最终 `WALKING_LOAD_HIGH×2、MEAL_WINDOW_MISS×1`；`REVIEW_MERGE 并入确定性缺陷 3 项` |
| 真实任务 `f445f08e222f` | 去重后 8 条问题无重复；day=-1/0/1/2 语义正确；TIMELINE ×2 正常记录 |
| 单测 | 新增合并去重、day_index 归一化、跨夜/边界/全角冒号等用例 |

## 后续补齐（2026-12-13）

- [x] 餐厅营业时间校验：`TimelineJudge.placeMeal` 在高德营业时间可解析时判定到达是否在营业时段内，不满足报 `MEAL_CLOSED`。
- [x] 跨天联动与动态重排：新增 `CrossDayRebalancer`，把当天最后一站移到后一天（最后一天移到前一天），最多 3 次；只接受时间轴缺陷分数下降，移动后清空原起止时间交给重新排班。
- [x] 接入编排：`PlanningOrchestrator` 在首轮确定性修复后、AI 修复轮后各跑一次，并写 `CROSS_DAY_REBALANCE` trace；`TIMELINE_DEFECTS` 纳入 `MEAL_CLOSED`。
- [x] 手动加入行程后的时间轴：`TripTimelineRescheduler` 在 `adjust` 内补全缺失起止时间（顺延 + 站间 20 分钟 + 20:00 上限提示），通过 `timeline_warnings` 返回。
- [x] 测试：餐厅 11:00-14:00、14:00 午餐 → `MEAL_CLOSED`；两天超时行程自动移动 1 站并记录 `Day 1→Day 2`；时间轴重排 5 个用例。
- 仍不做：把多天站序交给 AI 全局重排（当前只做末站移动 + AI 修复轮）。

## 明确不做（本计划）

- ~~不接真实路网耗时~~（M4 已完成）。
- ~~不校验餐厅营业时间~~（已补 `MEAL_CLOSED`）。
- ~~不做跨天时间联动与动态重排~~（已补 `CrossDayRebalancer`；仍只做末站移动，不做全局 AI 重排）。
