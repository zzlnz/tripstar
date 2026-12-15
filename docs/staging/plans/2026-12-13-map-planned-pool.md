# M1.5 增量实施计划：地图「待计划」池

日期：2026-12-13
milestone: M1.5 后续增量（docs/ROADMAP.md）
前置: [2026-12-12-map-discovery.md](2026-12-12-map-discovery.md) 已完成

## 背景与范围

地图找点已经能按分类看高分地点，但用户看到想去的点时缺少「先收起来」的动作。
本增量新增**待计划池**：在地图点位卡把地点加入待计划，并在「待计划」图层统一回看。

本轮只做「收集」，**不直接修改正式行程**；从待计划池挑点进行程留给后续增量（已于 2026-12-13 补齐，见 [2026-12-13-planned-to-trip.md](2026-12-13-planned-to-trip.md)）。

## 已确定决策

- 待计划与收藏并列，都是本地池，不依赖登录。
- 存储：`localStorage`，key `tripstar.map.planned.v1`，上限 100。
- 去重：优先高德 POI id；没有 id 时用「名称 + 坐标四位小数」。
- chip 顺序：收藏 / 待计划 / 景点 / 美食 / 住宿；待计划有数据时 chip 显示数量。
- 待计划图层使用琥珀色标记，名称前加「待」前缀，便于和来源分类区分。
- 点位卡操作：收藏、待计划（已加入）、高德导航；在待计划图层移除后自动关闭卡片。
- 数据损坏、配额不足时静默降级，不阻塞地图。

## 数据契约

```ts
interface PlannedPoi {
  id: string
  name: string
  sourceCategory: 'attraction' | 'food' | 'hotel'
  address?: string
  rating?: string
  location: { longitude: number; latitude: number }
  createdAt: number
}
```

- `readPlanned()`：读取并过滤非法项，最多 100 条。
- `addPlanned()` / `removePlanned()` / `isPlanned()` / `togglePlanned()` / `clearPlanned()`。
- `plannedToPois()`：把待计划转成地图点位，保留来源分类用于图标与配色。

## 任务

- [x] T1: 待计划数据层
  goal: 实现待计划池的读写、判重、上限与容错。
  files: TripStar-Web/src/lib/planned.ts; src/lib/mapExplore.ts; src/lib/poiCategories.ts
  acceptance: 单测覆盖增删查、toggle、id/坐标去重、上限 100、损坏 JSON 降级、来源分类保留。

- [x] T2: Hook 与图层接入
  goal: `useAmapExplore` 暴露 planned 与 toggle；新增「待计划」chip 与图层渲染。
  files: src/hooks/useAmapExplore.ts; src/components/plan/PlanMapExplore.tsx
  acceptance: 切到待计划图层只显示池内点；加入/移除后立即同步标记、计数与空态。

- [x] T3: 点位卡与全量验证
  goal: 点位卡新增「待计划 / 已加入」按钮；完成单测、构建与浏览器交互验收。
  files: src/components/plan/PlanPoiCard.tsx; src/__tests__/mapDiscovery.test.ts
  acceptance: `npm test`、`npm run build` 通过；浏览器实测加入、图层、移除、刷新持久化通过，无运行时报错。

## 验证证据

| 检查 | 结果 |
| --- | --- |
| 前端 `npm test` | 6 个文件、55 个用例通过 |
| 前端 `npm run build` | 通过 |
| 浏览器：chip | 收藏 / 待计划 / 景点 / 美食 / 住宿 五个 chip 正常 |
| 浏览器：加入 | 「天织云畅」（4.4）点位卡点「待计划」→ 按钮变「已加入」，chip 变「待计划 1」 |
| 浏览器：图层 | 切待计划图层 → 标记「景待 天织云畅」，计数「待计划 1 个地点」 |
| 浏览器：移除 | 图层内卡片点「已加入」→ 标记与计数消失，显示空态文案 |
| 浏览器：持久化 | 刷新页面后 chip 仍为「待计划 1」，图层与「已加入」状态正确 |
| 控制台 | 仅高德 Canvas2D 性能提示，无运行时报错 |

## 后续补齐（2026-12-13）

- [x] 与收藏互转：批量「转收藏」后从待计划移出；池内单条也可直接收藏。
- [x] 批量管理：全选、已选计数、批量转收藏、批量移出。
- [x] 拖拽排序：`reorderPlanned(ids)` 持久化顺序，池内拖拽即可调整。
- [x] JSON 导入导出：导出 `tripstar-planned.json`；导入按去重键合并，非法项过滤。
- [x] 跨设备同步：同步码（6~32 位字母/数字/下划线/短横线）上传/拉取；后端 `GET/PUT /api/map/planned-pool/{code}`，单份最多 100 条/256KB，落盘 `~/.tripstar/planned-pool`。
- [x] 空池可拉取：待计划图层始终显示管理面板，池为空也能输入同步码从云端恢复。
- [x] 测试：前端 reorder/merge/import/export 与批量转收藏；后端保存/读取、非法码、超 100 条。
- [x] 排障记录：Spring Boot 4 的 MVC 使用 Jackson 3（`tools.jackson`），同步接口的 `JsonNode`/`ObjectMapper` 必须用 `tools.jackson.*`；误用 Jackson 2 会导致请求体反序列化 500。
- [x] 浏览器证据：空池拉取 `sync-e2e-1` → 2 条恢复；上传 `sync-e2e-2` → 后端 GET 2 条并落盘。
- 仍不做：账号级同步与冲突合并（同步码覆盖式保存，后写覆盖先写）。

## 明确不做（本增量）

- ~~从待计划池挑点写入正式行程~~（已于 2026-12-13 补齐，见 [2026-12-13-planned-to-trip.md](2026-12-13-planned-to-trip.md)）。
- ~~待计划与收藏互相转换、批量管理、排序拖拽~~（已补齐）。
- ~~后端同步与多设备共享~~（已用同步码补齐；仍不做账号级同步）。
