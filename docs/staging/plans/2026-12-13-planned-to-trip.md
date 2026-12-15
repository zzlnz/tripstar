# M1.5 增量实施计划：从待计划加入行程

日期：2026-12-13
milestone: M1.5 后续增量（docs/ROADMAP.md）
前置: [2026-12-13-map-planned-pool.md](2026-12-13-map-planned-pool.md) 已完成

## 背景与范围

待计划池解决了「先收集」；本增量补上「从池里挑点进入正式行程」。
用户在待计划点位卡选择某一天，直接调用确定性调整接口 `add_poi` 写入行程，
不经过 AI，不改变日期、城市与天数。

本轮只支持**景点**：行程目前只有景点结构，餐饮/住宿仍在待计划池中保留，
避免把餐厅或酒店误标成景点。

## 已确定决策

- 入口：待计划点位卡新增「加入行程」；未生成行程时提示先生成。
- 单天行程：直接显示「加入第 1 天」。
- 多天行程：展开日期列表（第 N 天 · 城市 · 日期），点某天即加入。
- 成功后：从待计划池移除该点，toast 提示，地图下方出现「已加入第 N 天 · 查看行程」。
- 失败时：保留待计划状态并提示后端原因（例如「已在当天行程中」）。
- 加入后同步 sessionStorage 与本地历史，结果页直接可见。
- 调整接口统一保留行程标题与参考来源，避免调整后丢失 AI 命名与来源。

## 接口契约

```http
POST /api/trip/plan/{planId}/adjust
{
  "plan": { ...当前行程... },
  "action": "add_poi",
  "day_index": 1,
  "poi": {
    "name": "天织云畅",
    "address": "东打磨厂街7号",
    "location": { "longitude": 116.413235, "latitude": 39.89977 },
    "type": "景点",
    "rating": "4.4"
  }
}
```

后端行为：

- 校验名称与经纬度；同一天同名景点拒绝重复加入。
- 构造 `Attraction`（游览 120 分钟、门票估算、评分、地址），追加到目标天。
- 重算预算并返回完整行程。

## 任务

- [x] T1: 后端保留标题与来源
  goal: 调整行程时不再丢失 `title` / `sources`。
  files: TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripPlanAdjustService.java
  acceptance: 调整后响应仍带原行程标题与来源。

- [x] T2: 加入行程数据层与 Hook
  goal: 把待计划点转成 `add_poi` 请求体；封装会话读取、接口调用、会话/历史持久化。
  files: TripStar-Web/src/lib/planned.ts; src/hooks/usePlannedTripAdd.ts; src/types/trip.ts
  acceptance: 单日/多日天数可读；成功后 sessionStorage 与本地历史均更新。

- [x] T3: 点位卡 UI 与验证
  goal: 点位卡支持单日直加、多日选择、加载态与失败提示。
  files: src/components/plan/PlanPoiCard.tsx; src/components/plan/PlanMapExplore.tsx; src/__tests__/planComponents.test.tsx
  acceptance: 单测、构建、后端测试与浏览器流程全部通过。

## 验证证据

| 检查 | 结果 |
| --- | --- |
| 前端 `npm test` | 6 个文件、63 个用例通过 |
| 前端 `npm run build` | 通过 |
| 后端 `mvn test` | 128 个通过（ai 3 + planning 118 + app 7） |
| 浏览器：多日选择 | 2 天行程卡片显示「加入行程」，展开「第 1 天 · 北京 · 12月13日」「第 2 天 · 北京 · 12月14日」 |
| 浏览器：写入结果 | 选择第 2 天后，session 中第 2 天出现「天织云畅」，预算重算为 130 |
| 浏览器：池同步 | 待计划池清空、chip 恢复「待计划」、标记消失 |
| 浏览器：结果页 | 「查看行程」打开结果页，标题「北京双日验收行程」与参考来源保留，Day 2 显示天织云畅（4.4 分、¥40、手动新增说明） |
| 浏览器：最终冒烟 | 抽离日期选项工具后再次走通：加入第 1 天成功，池清空、banner 正确 |
| 控制台 | 仅 favicon 404 与高德 Canvas2D 提示，无运行时报错 |

## 后续补齐（2026-12-13）

- [x] 批量加入：待计划管理面板全选后按所选日期批量调用 `add_poi`，逐点写入同一天。
- [x] 拖拽加入：把池内条目拖到「第 N 天」日期按钮上，直接加入该天；非景点给出提示。
- [x] 撤销：加入后记录 `sessionStorage` 快照（原行程 + 被移出的待计划项），一键恢复行程与待计划池。
- [x] 加入后自动重跑 AI 审核：调用 `/api/trip/plan/{id}/review`，转成 `QualityReview` 写回会话，结果页审核卡直接更新。
- [x] 加入后自动重跑时间轴：后端 `TripTimelineRescheduler` 在 `adjust` 内补全新站起止时间，超 20:00 或与后一站冲突时通过 `timeline_warnings` 返回，前端以 toast + 提示行展示。
- [x] 测试：后端时间轴重排 5 个用例；前端拖拽加入、批量转收藏等组件用例。
- [x] 验证：后端 `mvn test` 146 个通过、前端 `npm test` 76 个通过；接口级 `add_poi`（已有 09:30-11:30）新增站自动补为 11:50-13:50；浏览器实测批量加入第 1 天后 banner 显示 3 个地点、可撤销，撤销后行程与待计划池恢复。
- 仍不做：把餐饮/住宿写入午晚餐与酒店结构。

## 明确不做（本增量）

- 待计划中的餐饮写入午/晚餐、住宿写入酒店。
- ~~一次批量加入多个点、拖拽排序、加入后撤销~~（已补齐）。
- ~~加入后自动重跑 AI 审核与时间轴修复~~（已补齐：AI 审核 + 确定性时间轴重排）。
