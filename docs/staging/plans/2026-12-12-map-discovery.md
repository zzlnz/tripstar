# M1.5 实施计划：计划页「地图找点」

spec: 无独立 spec；本文件顶部决策摘要即本次范围
milestone: M1.5（docs/ROADMAP.md）
前置: M1 ai-free 代码已完成，T6 的 E2E 待收尾

## 已确定决策（来自前序讨论与圆周旅迹实机体验）

- 地图找点放在**规划工作台的「计划」页**，作为第四个 Tab「地图找点」，不新增底部导航。
- 第一版只做三类 + 收藏：**景点 / 美食 / 住宿 / 收藏**；饮品、购物放后续。
- 地图是主体，分类 chip 是图层开关；标记常显名称，同坐标聚合。
- 收藏存本地（localStorage），不依赖登录；收藏点与其他类别一起显示。
- 点位卡先做：名称、评分、地址、距离、导航、收藏。**“加入计划/待计划池”暂不做**，留给后续（待计划池已于 2026-12-13 补齐，见文末追加）。
- 优先用前端高德 JS API；如遇密钥/配额问题，再加后端 `/api/map/pois` 代理（本次不预做）。
- 后续里程碑按 ROADMAP：M1.6 交互增强 → M2 POI 合并 → M3 时间轴判官 → M4 真实路网。

## 任务

- [x] T0: 收尾 M1 的 E2E 验证
  goal: 跑通 Playwright，确认 ai-free 徽标、备选点、结果页无回归。
  files: TripStar-Web/e2e/planning-flow.spec.ts
  acceptance: npm run test:e2e
  spec: M1 #7

- [x] T1: 分类与收藏数据层
  goal: 定义景点/美食/住宿的高德类型码与展示图标；实现收藏点 localStorage 增删查。
  files: TripStar-Web/src/lib/poiCategories.ts; src/lib/favorites.ts; src/__tests__/mapDiscovery.test.ts
  acceptance: npm test
  spec: 本文件「已确定决策」

- [x] T2: 地图发现 Hook
  goal: 初始化地图、监听 moveend/zoomend、按类别查询视野内 POI、防抖与请求取消。
  files: TripStar-Web/src/hooks/useAmapExplore.ts
  acceptance: npm run build；地图移动后的标记更新在 T3 联调时验证（Hook 当前未挂载）
  spec: 本文件「已确定决策」

- [x] T3: 计划页「地图找点」Tab
  goal: 在规划工作台新增第四个 Tab；渲染地图、四个 chip、标记与聚合。
  files: TripStar-Web/src/pages/PlanWorkspace.tsx; src/components/plan/PlanMapExplore.tsx
  acceptance: npm test && npm run build；已实测：四分类按钮、地图、50 个地点、无控制台报错
  spec: 本文件「已确定决策」

- [x] T4: 点位卡与收藏
  goal: 点标记弹出点位卡（名称/评分/地址/距离/导航/收藏），收藏后地图立即出现收藏标记。
  files: src/components/plan/PlanPoiCard.tsx; src/lib/favorites.ts
  acceptance: npm test；实测已通过真实点击验证点位卡与“收藏→已收藏”
  spec: 本文件「已确定决策」

- [x] T5: 性能、空态与兜底
  goal: bbox+类别缓存 5 分钟、每类最多 50 点、快速拖动取消旧请求；无 Key/无结果时给出空态。
  files: src/hooks/useAmapExplore.ts; src/components/plan/PlanMapExplore.tsx
  acceptance: npm run build；已实测快速拖动地点数量从 50 → 31 → 分区更新，无控制台 error
  spec: 本文件「已确定决策」

- [x] T6: 全量验证
  goal: 前端单测/构建通过；页面在 5174 实际可用；无控制台报错。
  files: src/components/plan/PlanMapExplore.tsx（收藏层文案）
  acceptance: npm test（43 通过）&& npm run build；E2E 2 个通过；浏览器手工验收四分类、点位卡、收藏/取消收藏、拖动重查、收藏空态，控制台无运行时报错
  spec: 本文件「已确定决策」

## 推荐收敛（2026-12-13 追加）

地图标记过密，改为只展示高分人气点：

- 评分门槛：景点 4.2、美食 4.0、住宿 4.2；高分点不足 6 个时才放宽到「有评分即可」。
- 连锁去重：括号分店不参与比较，同名连锁只保留评分最高的一家。
- 每类上限：景点 18、美食 18、住宿 12（此前一次最多 50）。
- 排序：评分从高到低；高德无直接人气字段，用评分作为人气代理。
- 实测：北京同视野景点 50 → 12、美食 50 → 18、住宿 50 → 12；该轮曾聚合为 2~3 个标记，后续已改为独立标记（见下）。

## 标记重做（2026-12-13 追加）

- 去掉「N 个地点」聚合，每个点独立显示为彩色圆形图标 + 名称。
- 查询改为「整个视野 + 左右两块」，避免单次查询结果全挤在市中心。
- 展示上限：景点 24、美食 18、住宿 14；30 米内重复坐标只保留一个。
- 标签按评分优先避让：重叠时只隐藏文字，图标全部保留。
- 实测：广州城市视野 22 个独立标记、四象限分布、无聚合；放大后 18 个；点位卡与缩放重查正常。
- 详细计划：[2026-12-13-map-marker-density.md](2026-12-13-map-marker-density.md)。

## 待计划池（2026-12-13 追加）

地图点位的「先收集、后编排」入口；本轮只做池，不直接改正式行程。

- 存储：`tripstar.map.planned.v1`，上限 100；按高德 id 去重，无 id 时用「名称 + 坐标四位小数」。
- 图层：chip 顺序为 收藏 / 待计划 / 景点 / 美食 / 住宿；待计划标记琥珀色并带「待」前缀，有数据时 chip 显示数量。
- 点位卡：收藏 / 待计划（已加入）/ 高德导航；有行程且为景点时再出现「加入行程」（见 [2026-12-13-planned-to-trip.md](2026-12-13-planned-to-trip.md)）；在待计划图层移除后自动关闭卡片。
- 空态与计数：「待计划里还没有地点，点标记后加入待计划」「待计划 N 个地点」。
- 详细计划与验证证据：[2026-12-13-map-planned-pool.md](2026-12-13-map-planned-pool.md)。

## 后续里程碑（不在本计划内，仅记录顺序）

1. M1.6：判官三段式（原因/影响/建议 + 严重度 + 折叠）→ 对话选项卡片 → 路线原型 → 每站时间 → 来源/自动命名。
2. M2：POI 父子合并。
3. M3：时间轴判官（依赖每站时间）。
4. M4：真实路网耗时矩阵。

## 明确不做（本计划）

- 饮品、购物两类。
- 待计划中的餐饮/住宿写入行程（待计划池与景点加入行程已完成）。
- 后端 POI 代理与配额治理。
- 海外城市、离线缓存、多人协作。
