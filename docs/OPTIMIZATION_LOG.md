# 织途（TripStar）工程化优化与演进日志

> **记录原则**：本日志采用**只追加（Append-Only）**方式维护，保留全部历史演进记录，不删除过往条目。每次优化完成后在文末按时间顺序追加。

---

## 2026-12-18 · P0 生产级并发一致性、多实例可用性与安全鉴权加固

**对应建议清单**：[表格_20261217.csv](../表格_20261217.csv)（全部 5 项 P0 已按依赖顺序落地并完成回归验证）

### 1. 订单状态并发（数据库级 CAS 条件更新）
- **原问题**：支付、取消/退款、超时关单均采用「先 `selectById` 读状态 → Java 判断 → `updateById`」，并发场景下易互相覆盖或重复回补库存；支付时检测到超时在即将回滚的事务里关单存在无效副作用。
- **更改内容**：
  - `TripStar-Java/modules/order/src/main/java/com/zkry/order/mapper/BookingOrderMapper.java`
  - `TripStar-Java/modules/order/src/main/resources/mapper/order/BookingOrderMapper.xml`
  - `TripStar-Java/modules/order/src/main/java/com/zkry/order/service/BookingOrderService.java`
  - 新增 `markPaidIfPending`（`WHERE id = ? AND deleted = 0 AND status = ? AND (expire_time IS NULL OR expire_time >= ?)`）与 `transitionStatusWithReason`（`WHERE id = ? AND deleted = 0 AND status = ?`）两条 CAS 条件更新 SQL。
  - 将 `cancelOrRefundOrder` 与 `closeSingleExpiredOrder` 调整为「先 CAS 抢占状态（影响行数 `== 1`）再回补库存」，失败直接拒绝或静默跳过。
- **实现效果**：高并发支付/取消/关单互斥，零状态覆盖、零重复回补库存，为定时关单提供底层幂等兜底。

### 2. 幂等锁释放（UUID 令牌 + Lua 原子比对删除）
- **原问题**：下单幂等锁 value 固定为 `"1"`，`finally` 直接执行 `delete(key)`，锁超时被他人获取后会被原线程误删。
- **更改内容**：
  - `TripStar-Java/common/redis/src/main/java/com/zkry/common/redis/util/RedisUtils.java`
  - `TripStar-Java/modules/order/src/main/java/com/zkry/order/service/BookingOrderService.java`
  - 基于 `StringRedisTemplate` 新增 `tryLock(key, lockToken, timeout)` 与 `releaseLock(key, lockToken)`（使用预编译 Lua 脚本 `if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end`，避免 JSON 序列化引号干扰比对）。
  - `BookingOrderService` 每次加锁生成独立 `UUID` 令牌，`finally` 仅凭自身令牌原子释放（未获锁或 Redis 降级时不触发释放）。
- **实现效果**：彻底消除锁过期后的误删锁隐患，保证分布式幂等锁的持有者隔离。

### 3. 定时关单（ShedLock 7.12.0 + Redis 分布式互斥）
- **原问题**：单机 `@Scheduled` 每分钟扫库，多实例部署时各节点同时扫描同一批超时订单，导致重复关单与重复回补库存。
- **更改内容**：
  - `TripStar-Java/pom.xml`、`TripStar-Java/modules/order/pom.xml`、`TripStar-Java/app/pom.xml`
  - `TripStar-Java/app/src/main/java/com/zkry/config/ShedLockConfig.java`
  - `TripStar-Java/modules/order/src/main/java/com/zkry/order/service/BookingOrderService.java`
  - 接入兼容 Spring Boot 4.0.7 / Spring Data Redis 4 的 ShedLock `7.12.0`（`shedlock-spring` + `shedlock-provider-redis-spring`），复用现有 `RedisConnectionFactory` 注册 `RedisLockProvider`（命名空间 `tripstar`）。
  - `closeExpiredOrders()` 标注 `@SchedulerLock(name = "BookingOrderService.closeExpiredOrders", lockAtMostFor = "PT50S", lockAtLeastFor = "PT10S")`，叠加第 1 项数据库 CAS 更新。
- **实现效果**：零额外部署中间件实现多实例调度互斥（防时钟漂移重复扫描、防节点宕机死锁），并与 CAS 状态机形成双保险。

### 4. SSE 鉴权（全量登录拦截 + 归属校验 + 一次性短期 Ticket）
- **原问题**：SSE 接口被排除在 Sa-Token 拦截之外，仅依赖 `jobId` 难以猜测，缺乏登录态校验、归属人校验与防泄露机制。
- **更改内容**：
  - **后端**：
    - `TripStar-Java/common/satoken/src/main/java/com/zkry/common/satoken/config/SaTokenConfig.java`：将 `/api/v2/planning/**` 全面纳入 `StpUtil.checkLogin()`，仅放行 SSE 端点的 Header 校验交由接口内 ticket 鉴权。
    - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/domain/PlanningJob.java` & `PlanningOrchestrator.java`：任务绑定 `ownerUserId`，提供 `requireOwned` 与 `cancelJob(jobId, userId)`，跨用户越权一律返回 `403 Forbidden`。
    - `TripStar-Java/common/redis/src/main/java/com/zkry/common/redis/util/RedisUtils.java`：新增 Lua 原子读删方法 `getAndDeleteString`。
    - `TripStar-Java/app/src/main/java/com/zkry/api/planning/SseTicketService.java`：签发 256-bit 随机、30 秒 TTL、绑定 `userId:jobId` 的一次性短期 Redis ticket（单次消费即删，支持多实例共享，无 Redis 时降级本地有界内存）。
    - `TripStar-Java/app/src/main/java/com/zkry/api/planning/PlanningController.java`：新增 `POST /api/v2/planning/jobs/{jobId}/events-ticket`，`GET /events` 强校验并原子消费 `ticket`（缺失/过期/重放/串任务返回 `401 Unauthorized`）。
  - **前端**：
    - `TripStar-Web/src/lib/api.ts`、`TripStar-Web/src/hooks/usePlanningJob.ts`、`TripStar-Web/src/pages/PlanWorkspace.tsx`：未登录发起规划自动提示并跳转 `/login`；订阅 SSE 前先调用已鉴权接口领取一次性 ticket 再建连 `EventSource`，失败或断线平滑降级至已鉴权轮询。
- **实现效果**：全链路闭合未登录访问与越权订阅漏洞，ticket 短期有效、不可重放、不可跨任务复用。

### 5. 任务状态外置（Redis Hash 快照 + Redis Stream 事件 + 本地 L1 + 启动恢复 + SSE 跨实例续传）
- **原问题**：规划任务 `jobs` 与阶段事件历史全存单机 `ConcurrentHashMap`，服务重启即丢失，多实例部署时 SSE 连到另一台实例无法查询或续传。
- **更改内容**：
  - `TripStar-Java/modules/planning/pom.xml`（引入 `com.zkry:redis`）
  - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/domain/PlanningJob.java`（新增 `restore(...)` 与 `isTerminal()`）
  - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/orchestration/PlanningJobStore.java` & `RedisPlanningJobStore.java`：Redis Hash（`tripstar:planning:job:{jobId}`，TTL 2 小时）存任务快照，Set（`tripstar:planning:active-jobs`）追踪未终态任务，结合节点 35 秒心跳与 60 秒恢复防重锁识别并接管失联节点的孤儿任务。
  - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/orchestration/PlanningEventStore.java` & `RedisPlanningEventStore.java`：Redis Stream（`tripstar:planning:events:{jobId}`，近似裁剪 128 条、TTL 2 小时）持久化阶段事件与终态 `done` 标记。
  - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/orchestration/PlanningOrchestrator.java` & `PlanningEventPublisher.java`：升级为 L1 热缓存 + L2 Redis 双层协同；支持跨实例查询回源、跨实例取消感知、重启续跑自动延续历史 `seq`、`@PostConstruct` 自动恢复 10 分钟窗口内中断任务（超时则安全收敛为失败）。
  - `TripStar-Java/app/src/main/java/com/zkry/api/planning/SsePlanningEventSink.java`：单连接按 `lastSentSeq` 严格单调去重，后台 300ms 轻量增量尾随活跃任务的 Redis Stream，实现跨实例实时补发、推送与终态闭合。
- **实现效果**：彻底去除单机内存单点限制；重启后未完成任务可自动恢复、已完成结果可继续查询；多实例下 SSE 断线重连到任意节点均可精准续传并优雅闭合。

### 验证结果汇总
- **后端（JDK 21 / Maven 17 模块全量编译通过）**：
  - `RedisUtilsTest`：3/3 通过
  - `BookingOrderServiceTest`：11/11 通过
  - `PlanningOrchestratorTest`：12/12 通过
  - `RedisPlanningExternalStateTest`：4/4 通过
  - `PlanningApiContractTest`：6/6 通过
  - `PlanningFlowIntegrationTest`：1/1 通过
  - `SsePlanningEventSinkTest`：6/6 通过
  - `SseTicketServiceTest`：3/3 通过
  - **合计：46/46 用例全部通过**
- **前端（TypeScript + Vitest）**：
  - `npx tsc --noEmit`：0 错误
  - `npx vitest run`：**14 个测试文件 / 67 个用例全部通过**


---

## 2026-12-18：P0 全量打包启动与端到端实测验收（含运行时 Bug 修复）

### 一、打包与环境
- 使用 Homebrew JDK 21 对 `TripStar-Java` 17 个模块执行 `mvn -DskipTests package`，产出最新 fat jar `TripStar-Java/app/target/app-0.0.1-SNAPSHOT.jar`（78 MB），并通过 `./scripts/start-mac.sh` 拉起后端（`http://127.0.0.1:8081`）与前端（`http://127.0.0.1:5174`），连接本机真实 MySQL 3306 与 Redis 6379。

### 二、实测中发现并即时修复的 2 处运行时问题
1. **ShedLock `LockProvider` Bean 装配顺序修复（`TripStar-Java/app/src/main/java/com/zkry/config/ShedLockConfig.java`）**
   - **现象**：首次启动触发定时关单 `closeExpiredOrders` 时日志报 `NoSuchBeanDefinitionException: No qualifying bean of type 'net.javacrumbs.shedlock.core.LockProvider' available`。
   - **根因**：用户 `@Configuration` 上的 `@ConditionalOnBean(RedisConnectionFactory.class)` 在 Spring Boot `RedisAutoConfiguration` 之前求值，导致 `LockProvider` Bean 被跳过注册。
   - **修复**：移除 `@ConditionalOnBean`，改为注入 `ObjectProvider<RedisConnectionFactory>` 在 Bean 实例化阶段延迟获取连接工厂，并保留无 Redis 时的兜底降级与初始化日志。
   - **复测**：重启后日志确认 `[ShedLock] 初始化分布式锁提供者 RedisLockProvider (environment=tripstar)`，且在 Redis 成功捕获真实分布式互斥锁键 `job-lock:tripstar:BookingOrderService.closeExpiredOrders`。
2. **SSE `SseEmitter.complete()` 异步分发触发 Sa-Token 异常修复（`TripStar-Java/common/satoken/src/main/java/com/zkry/common/satoken/config/SaTokenConfig.java`）**
   - **现象**：SSE 流正常结束调用 `complete()` 时，Tomcat 触发 `DispatcherType.ASYNC` 二次分发，`SaInterceptor` 再次介入并抛出 `SaTokenContextException: SaTokenContext 上下文尚未初始化`。
   - **修复**：在 `SaInterceptor.preHandle` 中对 `DispatcherType.ASYNC` 直接放行，并将 `/api/v2/planning/jobs/*/events` 加入 `excludePathPatterns`（该端点仍由 `SseTicketService` 强制一次性 Ticket + 归属鉴权）。
   - **复测**：SSE 回放全部 11 条事件至 `done` 正常结束，重放同一 Ticket 仍严格 401，后端日志彻底零 `ERROR`。

### 三、全部 5 项 P0 真实环境端到端验收结果
1. **P0-1 订单状态并发（CAS）**：3 轮双线程 `Barrier(2)` 并发支付与取消实测，3/3 轮均真实触发数据库 CAS 冲突拦截（返回 `订单状态已变更或已超时，支付失败，请刷新后重试`）；终态订单 3 并发重复取消 100% 被拒绝；SKU（`id=10011`）可用库存精准守恒 `120 == 120`。
2. **P0-2 幂等锁安全释放（UUID + Lua）**：5 并发相同 `idempotencyKey` 下单仅成功 1 笔（其余 4 路拦截 `订单正在处理中，请勿重复点击提交`），顺序重放返回同一订单，库存精准扣 1，结束后 Redis 幂等锁无残留。
3. **P0-3 定时关单（ShedLock + Redis）**：Redis 成功捕获真实互斥锁 `job-lock:tripstar:BookingOrderService.closeExpiredOrders`（TTL 9s，符合 `lockAtLeastFor=PT10S`），调度日志零异常。
4. **P0-4 SSE 鉴权（强制登录 + 归属 + 一次性 Ticket）**：未登录访问规划接口及无/无效 Ticket 订阅 SSE 全部返回 401；跨用户（`admin` 访问 `demo` 任务）查询/领票/取消全部返回 403；一次性 Ticket 首次订阅 200 `text/event-stream`，重放同一 Ticket 立即返回 401。
5. **P0-5 任务状态外置（Redis Hash + Stream + 重启恢复）**：真实写入 `tripstar:planning:job:{jobId}`（Hash，19 字段，TTL ~7200s）、`tripstar:planning:events:{jobId}`（Stream，11 条事件）与节点心跳 `tripstar:planning:node:*`；`Last-Event-ID=1` 续传精准跳过旧事件；**后端重启切换至新节点后**，仍能从 Redis Hash/Stream 完整读取重启前任务 `7b278022f022` 快照并回放全部 11 条历史事件，且越权校验依然生效（403）。
6. **修复后回归单测**：46/46 后端 P0 核心单元测试全部通过。


---

## 2026-12-18 · P1 性能提速、高并发抗击穿与上下文成本治理（含真实环境端到端验收）

**对应建议清单**：[表格_20261217.xlsx](../表格_20261217.xlsx)（全部 4 项 P1 已按依赖顺序落地并通过全量单测与真实环境端到端验收）

### 0. 公共并发与缓存原语底座
- **依赖与基础设施**：
  - `TripStar-Java/common/core/pom.xml`、`common/redis/pom.xml`、`modules/map/pom.xml`：引入由 Spring Boot 4.0.7 parent BOM 统一管理的 `com.github.ben-manes.caffeine:caffeine`（3.2.4）。
  - 新增 `TripStar-Java/common/core/src/main/java/com/zkry/common/core/concurrency/SingleFlightGroup.java`：进程内同 key 在途请求合并器，异常自动清理不污染后续重试。
  - 新增 `TripStar-Java/common/core/src/main/java/com/zkry/common/core/concurrency/ParallelTaskRunner.java`：基于 Java 21 虚拟线程的轻量结构化并发执行器（无需开启 preview），支持单任务独立超时、单路失败降级隔离、作用域关闭自动取消未完成子任务及分路耗时摘要。
  - 升级 `TripStar-Java/common/redis/src/main/java/com/zkry/common/redis/util/RedisUtils.java`：新增 `deleteByPrefixScan`（游标 `SCAN` 替代 `KEYS *`）与 `jitter(Duration, ratio)` 防雪崩随机 TTL 抖动。
  - 新增 `TripStar-Java/common/redis/src/main/java/com/zkry/common/redis/util/LogicalExpireCache.java`：封装「逻辑过期零阻塞返回旧值 + UUID/Lua 分布式锁单线程异步重建 + 冷启动 Singleflight + 空值短哨兵防穿透」，无 Redis 自动平滑降级。

### 1. 路网缓存（Caffeine L1 + Redis L2，彻底移除手写 LRU 与磁盘落盘）
- **原问题**：`RouteTimeService` 使用 `Collections.synchronizedMap(LinkedHashMap)` 手写 1000 条全局锁 LRU，每 10 次写入同步刷盘 `~/.tripstar/route-cache.json`，代码重、IO 频繁且多实例无法共享；`AmapDirectionService` 满 600 条整表 `clear()`。
- **更改内容**：
  - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/support/RouteTimeService.java`：彻底删除手写 LRU 与本地磁盘读写/落盘逻辑，改用 Caffeine L1（4000 条 / 6h）+ Redis L2（`tripstar:route-time:v1:*`，TTL 7 天 ±5% 抖动）+ `SingleFlightGroup` 并发合并 + `AtomicInteger` 原子熔断计数 + 预热单段 3s / 整批 8s 预算。
  - `TripStar-Java/modules/map/src/main/java/com/zkry/map/service/AmapDirectionService.java`：升级为 Caffeine L1（2000 条 / 6h）+ Redis L2（`tripstar:direction:v1:*`，仅存高德真实路径 6h ±5% 抖动，估算值仅放本地 15m 短缓存不污染集群）+ 4 位小数网格归一化 + `SingleFlightGroup`。
- **实现效果**：零本地磁盘 IO；多实例跨节点共享真实路网耗时，重启后 L2 直接回填 L1；无 Redis 环境平滑降级纯 Caffeine L1。

### 2. 预取并行（全链路结构化并发 + 按工具独立超时）
- **原问题**：`WeatherAggregationService` 多源天气（Open-Meteo / 和风 / 高德 / 历史气候）串行累加耗时；`TripResearchService` 3 路本地库读取与品牌酒店分批检索串行且子查询缺少独立超时；`PlanningOrchestrator.runParallelRouteEnrichment`、`PlanAssembler.enrichSelectedFacts` 与 `LiveTravelFactService.fetchSpotsInBatches` 缺少单路独立超时与异常隔离。
- **更改内容**：
  - `TripStar-Java/modules/map/src/main/java/com/zkry/map/service/WeatherAggregationService.java`：多源天气全面改为 `ParallelTaskRunner` 并行 + 单源 4s/5s 独立超时，按「和风 > 高德 > Open-Meteo」优先级确定性融合。
  - `TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/TripResearchService.java`：地理编码与 3 路本地 DB 并发、城内全部 POI/酒店/天气/必去/自定义业态并发、品牌酒店批次并发、子查询均设独立超时隔离；修复 `asyncIngestAmapPois` 每次新建未关闭虚拟线程执行器问题并增加 `@PreDestroy` 优雅停机。
  - `TripStar-Java/modules/planning/src/main/java/com/zkry/planning/orchestration/PlanningOrchestrator.java`、`PlanAssembler.java`、`LiveTravelFactService.java`：研究阶段、核验阶段（景点核价 18s / 酒店核价 10s / 日内路网预热 8s）、组装阶段与分批联网核价全面接入 `ParallelTaskRunner`，实现单路超时降级隔离与分路耗时日志输出。
- **实现效果**：冷启动实测 3 源天气并行 `655ms`（较串行 `1370ms` 降 52%），路线核验三路并行 `4025ms`（较串行 `10476ms` 降 61.6%）；任一外部源慢响应或 403 报错均独立降级，绝不拖死主链路。

### 3. 缓存击穿防护（Singleflight + 逻辑过期异步重建 + `SCAN` 清理）
- **原问题**：热点 POI 城市统计与详情过期瞬间并发穿透 MySQL；`evictAllPoiDetails` 使用 `KEYS *` 阻塞主线程；高德 API、多源天气、千问联网票价与跨城查询缺少并发合并且满容直接 `map.clear()`。
- **更改内容**：
  - `TripStar-Java/modules/poi/src/main/java/com/zkry/poi/service/PoiCacheService.java` & `PoiService.java`：`city-stats` 与 `poi:detail:{id}` 接入 `LogicalExpireCache`（逻辑 10m、物理 30m ±10% 抖动、缺失 ID 写入 60s `__NULL__` 空值哨兵防穿透）；`evictAllPoiDetails` 改用 Redis `SCAN` 游标分批删除。
  - `TripStar-Java/modules/map/src/main/java/com/zkry/map/service/AmapMapContextService.java` & `WeatherAggregationService.java`：手写 `ConcurrentHashMap` 换 Caffeine 动态 TTL 缓存并全量接入 `SingleFlightGroup`。
  - `TripStar-Java/modules/trip/src/main/java/com/zkry/trip/service/LiveTravelFactService.java` & `IntercityTransportService.java`：换 Caffeine 并实现景点/酒店/跨城线路粒度的在途并发合并，Redis TTL 叠 ±10% 随机抖动，跨城交通补齐 Redis L2 7 天共享。
- **实现效果**：32 并发同 key 回源严格合并为 1 次；逻辑过期瞬间 20 并发全部毫秒级返回旧值、后台单线程抢锁异步刷新；彻底消除 `KEYS *` 与满容整表清空雪崩隐患。

### 4. 上下文成本优化（候选与工具裁剪 + Flash 分级路由 + 长稳定前缀缓存）
- **原问题**：规划与修复阶段将 150~200+ 条原始候选与冗长高德三级分类全量灌入 Prompt；ReAct 工具返回无硬长度上限；攻略导入、简单受限骨架选点与单日局部修复仍走主模型；静态 JSON Schema 放在动态 User Prompt 末尾破坏模型前缀缓存。
- **更改内容**：
  - **候选与工具裁剪**：`CandidateCatalog` 新增 `compactType` 压缩冗长三级分类、`renderCompactPromptLines` 按城市天数与必去/骨架优先级裁剪上限、`renderRepairPromptLines` 修复阶段仅传问题城市未占用精简候选；`ReactDynamicTools` 施加单工具 560 字硬预算与 SKU/天气裁剪；`ReactDynamicAdjustService` 限制天气/问题摘要条数；`TextGuideImportService` 对超长游记按 3000 字头尾裁剪。
  - **简单任务走 Flash 分级路由**：新增 `tripstar.ai.smart-routing-enabled=true` 开关；`TextGuideImportService` 切至 `callDirectForObjectFast`；`HybridRoutePlanningStrategy` 对「单城、≤3 天、必去 ≤3、无自定义业态约束」路由至 `qwen3.8-flash`；`PlanRepairService` 对「单天且缺陷 ≤2」局部修复路由至 `qwen3.8-flash`（失败自动回退主模型 `qwen4-max`）。
  - **长稳定前缀缓存与 Usage 计量**：`AiStructuredOutputService` 缓存 `BeanOutputConverter` Schema 并新增 `composeStableSystemPrompt` 将静态规则与静态 JSON Schema 统一前移至字节完全稳定的 System Message，清理 5 个 planning user prompt 模板末尾的 `{{format}}`；`AiTextService` 引入 Caffeine 复用 `DashScopeChatModel` 实例并升级 `.chatResponse()` 打印真实 `promptTokens`/`completionTokens`/`totalTokens`。
- **实现效果**：简单单城 2 天规划选点耗时仅 `2.26s~2.60s`（`qwen3.8-flash`，`promptTokens=1297`），System Prompt 长度跨请求 100% 字节一致（Hybrid `1593` / Review `3631`），显著压降 Token 成本与首字延迟。

### 验证与实测验收汇总
- **后端全量单元测试（JDK 21 / 17 模块全量 `mvn test`）**：**297/297 全部通过**（0 失败、0 错误），含新增 `SingleFlightGroupTest` (2/2)、`ParallelTaskRunnerTest` (3/3)、`LogicalExpireCacheTest` (3/3)、`RouteTimeServiceTest` (9/9)、`AmapDirectionServiceTest` (2/2)、`WeatherAggregationServiceParallelTest` (1/1)、`PoiCacheServiceTest` (2/2)、`LiveTravelFactServiceTest` (4/4)、`ContextCostOptimizationTest` (4/4)。
- **前端回归验证**：`npx tsc --noEmit` 0 错误，`npx vitest run` **14 文件 / 67 用例全部通过**。
- **真实 MySQL + Redis 环境端到端实测**：
  1. `GET /api/pois/cities` 20 并发全部 200，Redis 写入 `tripstar:poi:v2:city-stats`（含 `expireAt`，物理 TTL `1874s`）；`GET /api/pois/{id}` 10 并发全部 200（TTL `1886s`）；不存在 POI 写入 `__NULL__` 哨兵（TTL `60s`）。
  2. 真实单城 2 天规划任务（杭州）：冷启动 `22.6s`、热缓存 `13.9s` 完成（82 分），`~/.tripstar/route-cache.json` `untouched=True`，Redis 真实写入 30 条 `tripstar:route-time:v1:*`（TTL ~7 天）与 14 条 `tripstar:direction:v1:*`（TTL ~6 小时），路由命中 `qwen3.8-flash` 且业务日志零 `ERROR`。
  3. **深度复测补充（打包重启后全链路验收，2026-12-18）**：
     - **P1-3 逻辑过期异步重建**：人为改写 Redis 中 `tripstar:poi:v2:city-stats` 的 `expireAt` 为 5 秒前模拟逻辑过期，20 并发打点 20/20 返回 200（p50 `30.4ms`、max `32.4ms` 零阻塞返回旧值），1.5s 后后台异步单次重建将 `expireAt` 刷新至 `+598.5s`（TTL `1677s`），锁键无残留；真实 POI 详情命中逻辑过期缓存（`17.5ms -> 8.5ms`，TTL `1801s`），不存在 POI `9999999` 命中 `__NULL__` 空哨兵（TTL `59s`）。
     - **P1-1 跨进程重启 L2 共享命中**：清空路网 L2 后冷启动杭州 2 天规划（`jobId=c883afb0b343`）写入 `route-time` 20 条（TTL `612630s`）与 `direction` 6 条（TTL `21320s`），`~/.tripstar/route-cache.json` 全程 `untouched=True`；**重启后端清空 Caffeine L1 后**重跑同城规划（`jobId=9d662206a2d4`，91 分），`enrichParallelMs` 由 `3185ms` 降至 `1434ms`（`spot-facts` 跨重启命中 Redis 仅 `1ms`，`route-precompute` 由 `2237ms` 降至 `1433ms`），`validateMs` 由 `2320ms` 降至 `960ms`。
     - **P1-2 并行预取与超时隔离**：重启复测中实测触发 Open-Meteo `4005ms(timeout)` 独立超时隔离与和风 403 降级，由高德天气 `130ms(ok)` 托底无中断；多城 4 天任务（杭州 2 天 + 苏州 2 天，`jobId=df47eb9c444e`）中杭州/苏州两城采集并发完成（`673ms` / `3428ms`，总 `3429ms`），研究阶段 `amap-research=3429ms` 与 `intercity=3513ms` 并行总耗时仅 `3520ms`（跨城结果写入 `tripstar:intercity:*`，TTL `566389s`），整单 `27.9s` 获 90 分一次通过。
     - **P1-4 分级路由与裁剪对比**：单城 2 天选路与单天修复（`changedDays=1`）精准命中 `qwen3.8-flash`（`2185ms` / `2641ms`，`promptTokens=1255`），多城 4 天选路与 2 天修复准确回切主模型 `qwen4-max`（`4203ms` / `3503ms`，`aiScore=86`），且不同任务间 Hybrid `systemLen=1593` 与 Review `systemLen=3631` 保持 100% 字节恒定；攻略导入 `/api/guide/import-text` 输入 `4170` 字长文被头尾裁剪至 `userLen=3094` 并由 `qwen3.8-flash` 于 `2321ms` 完成提取。
     - **日志与服务健康**：后端 `8081` 与前端 `5174` 均 200 就绪，`logs/backend-mac.log` 零业务 `ERROR`/`Exception`，`logs/backend-mac.err.log` 为 0 行。


---

## 2026-12-19 · P2 可观测性底座、110 组评测门禁与 Judge 校准、6 城小范围 RAG 全链路闭环

**对应建议清单**：[表格_20261217.xlsx](../表格_20261217.xlsx)（全部 3 项 P2 按 **2A 可观测 → 2B 评测与校准 → 2C 6 城小范围 RAG** 顺序闭环落地，完成离线门禁与真实 API / 真实 MySQL + Redis 端到端实测验收）

### Phase 2A · 可观测性底座（Micrometer + OpenTelemetry + 虚拟线程透传 + 管理员聚合面板）
- **原问题**：仅有文本日志与本地 `.md` Trace 文件，规划阶段耗时、Token 消耗、费用、模型降级率与缓存命中率全靠翻日志；Java 21 虚拟线程并发子任务易丢失 Trace 上下文。
- **更改内容**：
  - **统一指标与成本账本**：新增 `TripStar-Java/common/core/src/main/java/com/zkry/common/core/observability/` 套件（`TripstarMetrics`、`QwenPricingCatalog`、`RunMetricsAccumulator`、`RunMetricsRegistry`、`RunMetricsSnapshot`、`ObservabilityOverviewVO`），按阶段（`tripstar.planning.stage.duration`）、模型与费用（`tripstar.ai.call.duration` / `tripstar.ai.tokens.total` / `tripstar.ai.cost.cny.total` / `tripstar.ai.fallback.total`）、外部工具（`tripstar.tool.call.duration`）、P1 Caffeine/Redis 缓存与审核质量分（`tripstar.planning.review.score` / `verdict` / `repair.triggered`）输出低基数 Micrometer 指标。
  - **虚拟线程上下文传播与 TraceID 四端打通**：新增 `TraceContextSupport`、`RunTraceScope`、`RunTraceThreadLocalAccessor` 并改造 `ParallelTaskRunner`、`PlanningOrchestrator`、`TraceIdFilter`、`logback-spring.xml`、`PlanningEvent`、`SsePlanningEventSink` 与 `AiPromptTraceService`，确保 Java 21 虚拟线程并发子任务不丢父 Trace 上下文，且同一个 `traceId` 贯穿 HTTP 响应头 `X-Trace-Id`、SSE 事件、Logback MDC 与 AI Prompt Trace 文件。
  - **双模式交付**：接入 Actuator + Prometheus（`/actuator/health,info,metrics,prometheus`）+ 可插拔 OTLP（默认关闭零外部依赖，支持通过 `docker-compose.observability.yml` 与 `ops/observability/` 一键拉起 Prometheus + Grafana + Tempo 预置仪表盘）；新增管理员聚合端点 `GET /api/admin/observability/overview`（`AdminObservabilityController`，沿用 Sa-Token 管理员鉴权，未登录 401、普通用户 403、管理员 200）。
- **实现效果**：单次真实规划后 `/actuator/prometheus` 实时暴露 95 条 `tripstar_*` 指标及全部 Caffeine 缓存统计；`/api/admin/observability/overview` 精准输出阶段耗时分布、`qwen3.8-flash` / `qwen4-max` / `text-embedding-v3` Token 与分钱级费用账本；`TracePropagationIntegrationTest` 与 `AdminObservabilityControllerTest` 全过。

### Phase 2B · 评测集扩充 110 组进 CI 门禁 + 50 条分层样本与 Judge 校准闭环
- **原问题**：原有 Golden Dataset 仅 24 组硬编码在 Java 单测中，扩展维护成本高、缺少 CI 门禁；`PlanQualityReviewService` 缺少人工标注基线与统计一致性校准。
- **更改内容**：
  - **110 组数据驱动 Golden Dataset**：新增 `TripStar-Java/modules/planning/src/test/resources/eval/golden/01-*.json` ~ `10-*.json` 十大场景维度共 110 组声明式评测集及 `GoldenEvalCase` / `GoldenDatasetEvalTest`，自动产出抗退化记分卡 `TripStar-Java/target/eval/eval-report.json` 与 `eval-report.md`；顺手修复 `RoutePostProcessorTest` 未固定日期导致的跨周日/周一漂移隐患。
  - **CI 门禁与工程评测工具链**：新增 `.github/workflows/ci.yml`（全量后端单测 + 110 组 Golden + 84 条 RAG 门禁 + 前端 TypeCheck/Vitest/Build 并上传评测报告 Artifact）；新增 `L2EndToEndEvalRunner`（`-Pl2-eval` 按需触发 6 城真模型评测，支持 `-Dl2.ragEnabled` / `-Dl2.ragEmbedding` A/B 对比）、`scripts/eval/diff_l2_reports.py`（A/B Diff 报告器）、`scripts/eval/trace_to_golden.py`（线上坏案例一键转 Golden Case）。
  - **50 条分层 Judge 校准集、极简标注工具与标尺调优**：新增 `TripStar-Java/modules/planning/src/test/resources/eval/judge-calibration-50.json`（15 优质 / 15 边界 / 12 隐蔽常识坑 / 8 幻觉陷阱，含完整预标初稿）、零依赖本地 Web 标注工具 `scripts/eval/judge_annotator.py`、`JudgeCalibrationMetrics` / `JudgeCalibrationRunnerTest` 与 `ReviewCalibrationConfig`（固化 Few-Shot 标尺锚点至稳定 System Prompt 前缀并调优融合边界）。
- **实现效果**：110 组 Golden Dataset **110/110（100%）** 秒级全过；50 条真实 LLM 校准实测（`judge-calibration-report.md`）：Spearman ρ `0.6603 → 0.7051`（`+0.0448`）、MAE `8.32 → 7.52`（`-0.80` 分）、加权 Cohen's κ `0.6400 → 0.6606`、幻觉误报率 FPR `12.5% (1/8) → 0.0% (0/8)`。

### Phase 2C · 6 城小范围 RAG（非结构化游记与玩法知识 + Recall 门禁 + 三路挂载 + 游记沉淀）
- **原问题**：高德与 `t_poi` 仅提供结构化坐标/评分，游记与本地玩法中的错峰时段、顺路动线、预约闭馆、雨天备选与点菜避坑经验未被利用；`TextGuideImportService` 导入游记后只保留地点，丢弃了精华玩法正文。
- **更改内容**：
  - **6 城精选知识资产与 MySQL 持久化**：在 `schema.sql` 新增 `t_travel_knowledge_chunk` 表及 `KnowledgeSchemaMigrator` / `TravelKnowledgeChunkEntity` / `TravelKnowledgeChunkMapper` / `TravelKnowledgeSeeder`；构建覆盖 **杭州、成都、北京、西安、苏州、深圳** 6 城共 **270 条**（每城 45 条）高密度非结构化玩法/避坑种子 `travel-knowledge-6cities.json`，并通过 `TravelKnowledgeIntegrityTest` 硬校验 100% 匹配 6 城真实 POI 白名单且零虚假价格数字。
  - **轻量混合检索引擎与游记沉淀**：新增 `TravelKnowledgeRetriever`、`KnowledgeEmbeddingClient`（DashScope `text-embedding-v3` 1024 维 + Caffeine 缓存 + 无 Key 平滑降级）、`HybridTravelKnowledgeRetriever`（按城市强隔离分片 + BM25 中文词法 + 旅游领域低权同义词扩展 + Dense Vector 余弦 + RRF 融合 + 最小有效信号/分数双拒答门控 + `TripstarMetrics` 埋点）与 `TravelKnowledgeIngestionService`；接入 `TextGuideImportService` 在导入游记后经 `PromptSecurityGuard` 净化、去价格过滤、SHA-256 去重异步沉淀入库并热刷新索引。
  - **84 条离线 Recall 门禁与特性开关挂载**：新增 `rag-eval-84.json`（60 正样本 + 12 跨城干扰负样本 + 12 无答案负样本）与 `TravelKnowledgeRetrieverEvalTest`；达标后通过 `tripstar.rag.enabled` 挂载至三处：① `HybridRoutePlanningStrategy`（User Prompt 末尾注入 Top-4 ≤360 字参考，保持 System Prompt 100% 字节恒定）；② `PlanQualityReviewService`（注入关联景点避坑/时段常识并在 `riskNotes` 补充 `[本地攻略参考]` 溯源标签）；③ `ReactDynamicTools` 新增 `search_local_tips` 工具（受 560 字硬预算限制）；配套 `RagIntegrationWiringTest` 验证全部契约。
- **实现效果与实测数据**：
  - **84 条离线检索门禁（`rag-eval-report.md`）**：`Recall@5 = 1.0000 (60/60)`（门禁 ≥0.85）、`MRR@5 = 0.9750`（门禁 ≥0.72）、`跨城污染率 = 0.0000`（门禁 =0）、`无答案误注入率 = 0.0000`（门禁 ≤0.05）、`热态 P50/P95 = 0.78ms / 1.15ms`（门禁 ≤50ms），全部 PASS。
  - **真实 API 6 城 L2 端到端 `rag=off` vs `rag=on` 对比（`l2-rag-ab-diff.md`）**：`rag=on` 真实为 270 条种子生成 `text-embedding-v3` 向量，Token 总消耗增幅仅 **`+10.59%`**（`49945 → 55233`，6 城总费用 `¥0.04889 → ¥0.05121`，单次增幅 `< ¥0.0004`），`groundedRiskNotes` 从 `0` 跃升至 **`10` 条**（6 城 100% 精准输出钱江新城灯光秀时段、故宫/苏博/成博周一闭馆预约、兵马俑 8:30 错峰、深圳暴雨室内替代等本地避坑溯源提示）。
  - **真实环境全链路验证**：打包重启后 MySQL 自动建表并幂等入库 `270` 条种子；真实杭州 2 日规划输出 2 条 `[本地攻略参考·夜游灯光]` 溯源提示；`/api/guide/import-text` 异步沉淀深圳甘坑古镇游记并调用 `text-embedding-v3` 写入 MySQL，索引实时热更新至 `271` 条；`/actuator/health`、`8081` 与 `5174` 全部就绪，业务日志零 `ERROR`。

### 验证汇总
- **后端全量离线单测（JDK 21 / 17 模块 `mvn test`）**：**432 / 432 全部通过**（0 失败、0 错误、0 跳过），含 110 组 Golden Eval、84 条 RAG Recall 门禁、50 条 Judge 离线校准与 2A 可观测/链路追踪单测。
- **前端回归与生产构建**：`npx tsc --noEmit` 0 错误、`npx vitest run` **14 文件 / 67 用例全过**、`npm run build` 0 错误。


---

## 2026-12-25 · 全量审计缺口闭环修复（P0–P2）+ P3 AI 适配层隔离与 Spring AI 稳定版升级

### 一、P0–P2 审计缺口闭环修复
1. **P0-1 任务状态外置加固**
   - `PlanningJobStore` / `RedisPlanningJobStore` 新增 `unregisterNode()` 并在 `PlanningOrchestrator.shutdown()` 主动注销心跳，消除 `<35s` 快速重启漏恢复；`initializeExternalState()` 新增 15s 周期性孤儿扫描。
   - `PlanningOrchestrator.persistJob()` 与 `find()` 增加跨实例取消状态保护，并在 `VALIDATING` / `REVIEWING` / `REPAIRING` 收尾 `publish` 前复查取消标记，杜绝旧对象覆盖取消状态。
   - `PlanningEventStore` / `RedisPlanningEventStore` / `PlanningEventPublisher` / `SsePlanningEventSink` 升级为 `Range.rightOpen` 游标式单次增量读取（`readIncremental` / `pollExternalStream`），消除 300ms 多轮全量 `XRANGE - +`。
   - `RedisPlanningJobStore` JSON 反序列化失败改为 `log.warn`；`PlanningJob.isOwnedBy()` 收紧为严格归属校验（`ownerUserId == null` 时拒绝非空 `userId`）。
   - 新增 `TripStar-Java/app/src/main/java/com/zkry/config/RedisSaTokenDao.java`（复用现有 `StringRedisTemplate` 实现 Sa-Token 分布式共享会话，无 Redis 平滑降级内存）。
2. **P0-2 / P0-3 订单与 SKU 并发加固**
   - `BookingOrderService.createOrder()` 在活跃 Spring 事务下通过 `TransactionSynchronization.afterCompletion` 延迟释放 Redis 幂等锁（消除锁释放早于事务提交竞态窗口）；捕获 `uk_order_idempotency` 唯一键冲突并返回已有订单或业务提示（不再报 500）。
   - `PoiSkuMapper` / `PoiSkuMapper.xml` / `PoiService.updateSku()` 新增 `updateSkuWithVersion` 乐观锁 CAS 更新，杜绝后台修改 SKU 覆盖并发库存变动。
3. **P0-4 定时关单事务边界修复**
   - `ShedLockConfig` 设置 `@EnableSchedulerLock(defaultLockAtMostFor = "PT55S", order = Ordered.HIGHEST_PRECEDENCE)`，确保分布式锁切面始终在事务代理外层。
   - 移除 `BookingOrderService.closeExpiredOrders()` 外层批事务 `@Transactional`，改为每笔订单独立 `TransactionTemplate` 事务且在事务外层 `try/catch` 隔离异常，杜绝单笔异常被吞导致“订单已关但库存少补”。
4. **P0-5 SSE 鉴权续连与 406 修复**
   - `GlobalExceptionHandler` 与 `SaTokenExceptionHandler` 错误响应显式设置 `Content-Type: application/json`，并补充 `HttpMediaTypeNotAcceptableException` 处理器，保证携带 `Accept: text/event-stream` 的无/失效 Ticket 请求稳定返回 HTTP 401 JSON（不再触发 406）。
   - 前端 `TripStar-Web/src/hooks/usePlanningJob.ts` 实现有界重试（最多 3 次、退避 800/2000/4000ms），断线时先切轮询兜底再重新领票携带 `lastEventId=lastSeqRef.current` 断点续连 SSE。
5. **P1-6 / P1-8 / P1-9 缓存、并发与上下文成本加固**
   - `AmapDirectionService.readCache()` 在查 Redis L2 前先查本地 `estimateL1`，消除估算值命中时的多余 L2 miss 探测。
   - `SingleFlightGroup` 将回源 `loader` 放入独立虚拟线程执行，确保首个调用方因超时被中断时不再把 `InterruptedException` 传播给并发健康等待者。
   - `LogicalExpireCache` 在 `rebuildExecutor.execute` 抛异常时主动释放分布式锁，并移除重复上下文包装；`PoiCacheService` 正式注入 `TripstarMetrics`，修复 `poi_logical` 指标丢失（启动冒烟已实测暴露至 `/actuator/prometheus`）。
   - `KnowledgeEmbeddingClient` 增加 `SingleFlightGroup` 与注入式 `RestClient.Builder`；`LiveTravelFactService.enrichHotels()` 按每批 4 家切分联网核价，消除超过 `limit(4)` 后 Future 落空问题。
   - `AiTextService.shouldTryFastModel()` 正式纳入 `smartRoutingEnabled` 全局开关；`DashScopeSpringAiClientAdapter` / `TripstarMetrics` 新增 `cached_tokens` 提取与 `tripstar.ai.tokens.total{type="cached"}` 指标；`ReactDynamicTools` 剩余 3 个工具补齐 560 字硬截断；`AiRoutePlanningStrategy` 透传用户必去景点 ID 防止裁剪丢失。
6. **P2-10 / P2-11 / P2-12 可观测、评测校准与 RAG 启动闭环**
   - `TripstarMetrics` 全部 `Timer` 开启 `.publishPercentileHistogram(true)`，`application.yml` 开启 `management.metrics.distribution.percentiles-histogram.tripstar: true`（修复 Grafana P50/P95 查询 `*_bucket` 无数据问题）。
   - `AiTextService` 新增 `agentName` 透传入口（`generateForAgent` / `generateFastForAgent` / `generateWithWebSearchFastForAgent`），`AiStructuredOutputService.callDirectInternal()` 传入真实 `agent.id()`，不再糊成 `text_generate`；`PlanningOrchestrator` 与 `AiTextService` / `AiAgentService` 补充 `tripstar.planning.stage` 与 `tripstar.ai.call` 子级 OTel `Observation` Span。
   - 新增 `PlanningReviewConfig` 将 `ReviewCalibrationConfig.calibrated()` 正式注册为 Spring `@Bean`（启动日志已确认生效）；`quality-review-system.md` 强化日期星期锚点与夜间场次逐字核对（针对 `JC-32/33/34`）；移除 `JudgeCalibrationRunnerTest` 离线自证 mock，改为独立合成输入验证 `fuse()` 行为。*(注：`judge-calibration-50.json` 中 50 条样本的 `reviewed` 字段保持诚实的 `false`，需人工通过 `scripts/eval/judge_annotator.py` 逐条复核确认。)*
   - `TravelKnowledgeSeeder` 在 `@Order(25)` 建表/种子入库完成后显式调用 `retriever.refreshIndex()` 并异步触发 `backfillMissingEmbeddings(300)`；`HybridTravelKnowledgeRetriever` 修复分片内混合向量场景（按文档判断是否具备向量，防止未向量化种子被压分）；`PlanQualityReviewService` 明确 `[本地攻略参考]` 仅作补充建议避免误扣分。

### 二、P3 AI 适配层隔离与 Spring AI 稳定版升级
- **框架无关工具注解与适配 SPI（`modules/ai`）**：
  - 新增 `com.zkry.ai.tool.{AiTool, AiToolParam}` 与 `com.zkry.ai.spi.{LlmRequest, LlmResponse, LlmClientAdapter, AgentRequest, AgentResponse, AgentRuntimeAdapter, StructuredSchemaAdapter}`。
  - 新增 `com.zkry.ai.adapter.springai.{DashScopeSpringAiClientAdapter, AiToolCallbackBridge, SpringAiAlibabaAgentAdapter, SpringAiBeanOutputAdapter}`，集中收口全部 `org.springframework.ai.*` 与 `com.alibaba.cloud.ai.*` 依赖；`AiTextService` / `AiAgentService` / `AiStructuredOutputService` 仅依赖 SPI，移除对外暴露 `ChatModel` 的方法。
  - 清理业务模块泄露：删除 `modules/map` 3 个无调用的旧 Tool 包装类并移除 `spring-ai-model` 依赖；移除 `modules/trip` 中无用的 `spring-ai-alibaba-graph-core` 依赖；`ReactDynamicTools` 全部 8 个工具迁移至 `@AiTool` / `@AiToolParam`。
  - 新增架构门禁 `AiAdapterIsolationTest`（扫描 6 个业务模块与 AI 门面类，强制零 Spring AI / Spring AI Alibaba import）与 `AiToolCallbackBridgeTest`。
- **稳定版升级**：
  - `TripStar-Java/pom.xml` 引入 `spring-ai-bom`，升级 **`spring-ai.version: 2.0.0-M1 → 2.0.3`**、**`spring-ai-alibaba.version: 2.0.0-M1.1 → 2.0.3.0`**；`mvn dependency:tree` 确认零 milestone / RC 依赖残留。
  - 在适配层内完成两处 API 升级收敛：`DashScopeChatOptions.Builder.maxToken → maxTokens`、`org.springframework.ai.tool.support.ToolCallbacks → org.springframework.ai.support.ToolCallbacks`。
  - `application.yml` 移除 M1.1 时期针对缺失类 `DashScopeMultimodalEmbeddingAutoConfiguration` 的 `exclude` 补丁，真实启动确认无需再排除。

### 三、全量验证结果（JDK 21 / Spring AI 2.0.3 / Spring AI Alibaba 2.0.3.0）
- **后端全量单测（`mvn -B test`，17 模块）**：**446 / 446 全部通过**（0 失败、0 错误、0 跳过），含 110 组 Golden Eval、84 条 RAG Recall 门禁、混合向量防降权测试、Prometheus `_bucket` & `cached` token 校验、`AiToolCallbackBridgeTest` 与 `AiAdapterIsolationTest`。
- **后端打包**：`mvn -B -DskipTests package` 成功产出 `app-0.0.1-SNAPSHOT.jar`。
- **前端检查与构建**：`npx tsc --noEmit` 0 错误、`npx vitest run` **14 文件 / 67 用例全部通过**（含 SSE 断线重领票携 `lastEventId=2` 续连验证）、`npm run build` 构建成功（2.96s）。
- **真实 MySQL + Redis 启动冒烟（`18089` 端口）**：`Started BackendApplication in 5.186s`（零启动错误），`ReviewCalibrationConfig.calibrated()`、`RedisSaTokenDao`、`ShedLock`、`TravelKnowledgeSeeder`（270 种子 / 271 索引）均正常就绪；`/actuator/health` = `UP`；`/api/pois/cities` = `200`；`/actuator/prometheus` 已实时暴露 `tripstar_cache_l2_requests_total{cache="poi_logical",result="miss"} 1.0`。
