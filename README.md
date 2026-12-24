<div align="center">

# 织途 · TripStar

**把灵感织成顺路好行程** — 基于 Java 21 + Spring Boot 4 + Spring AI Alibaba 与 React 19 + TypeScript 构建的前后端分离智能旅游行程规划与预订平台

[中文](./README.md) | [English](./README.en.md)

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/)
[![Spring Boot 4.0.7](https://img.shields.io/badge/Spring%20Boot-4.0.7-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![React 19](https://img.shields.io/badge/React-19-61dafb.svg)](https://react.dev/)

</div>

---

## 项目定位与已实现功能

**织途（TripStar）** 致力于解决纯大模型旅游规划常见的「景点跨区折返、营业时间冲突、预算失控、虚构地点」等问题，采用 **“确定性算法骨架 + 大模型语义规划 + 规则校验与自修复闭环”** 架构，完整打通从行程规划到预订履约的业务链路：

- **智能行程规划工作台（SSE 实时流式推送）**：支持自然语言需求编译（城市、天数、预算、人群体能、忌口、必去/避开偏好），流式展示规划进度与思考状态。
- **混合规划与确定性校验引擎**：
  - `hybrid`（默认）：算法片区聚类骨架 + 大模型选点与主题编排，防止单日跨区折返；另支持 `ai-free`、`ai-led`、`rule` 策略切换。
  - **确定性后处理与校验**：日内最近邻 + 2-opt 路线优化、餐食与酒店质心锚定、`PlanConsistencyChecker` 一致性校验（空天、超量、闭馆、距离超标、预算/约束核查）+ AI 质检与定向修复闭环。
- **AI 适配层隔离与智能路由**：统一 `AiGateway` 适配层隔离底层 SDK（Spring AI `2.0.3` / Spring AI Alibaba `2.0.3.0`），支持主模型（`qwen4-max`）与快模型（`qwen3.8-flash`）按任务复杂度自动路由与回退。
- **轻量级旅游知识 RAG 增强**：内置 6 城 270 条精选旅游避坑与玩法知识库，配合离线 Recall@5 评测门禁。
- **地图、天气与 POI 探索**：集成高德地图 Web Service（POI / 路线耗时 / 天气）与前端地图动线展示；支持 POI 探索、详情查看、手动排程与动态调整。
- **预订下单与后台管理**：支持票务/酒店 SKU 库存扣减、幂等下单、订单管理；管理员后台支持全部订单、POI 与票价库存管理及可观测性监控。
- **可观测性与离线评测门禁**：内置 Micrometer + Prometheus 指标（含分位直方图与缓存 Token 指标）、OpenTelemetry 链路追踪（配合 `docker-compose.observability.yml`），以及 446 个后端自动化测试（含 110 条 Golden Eval 与 84 条 RAG Eval）与 67 个前端 Vitest 单测。

---

## 架构与调度校验流程

```mermaid
flowchart LR
    U[用户输入 / 偏好] --> IC[IntentCompiler 需求编译]
    IC --> POOL[CandidatePoolBuilder 候选池构建<br/>POI + 高德 + 天气 + RAG 知识]
    POOL --> PLAN[混合规划策略<br/>片区聚类骨架 + AI 选点]
    PLAN --> POST[RoutePostProcessor<br/>日内最近邻 + 2-opt + 餐宿锚定]
    POST --> CHECK[PlanConsistencyChecker<br/>确定性一致性校验]
    CHECK --> REVIEW[AI 质检与定向修复闭环 ≤ 2 轮]
    REVIEW --> SSE[PlanAssembler + SSE 推送与持久化]
```

---

## 技术栈

| 层级 | 核心技术 |
| --- | --- |
| **后端框架** | Java 21、Spring Boot `4.0.7`、Maven 多模块（17 个模块） |
| **AI 与 RAG** | Spring AI `2.0.3`、Spring AI Alibaba `2.0.3.0`、DashScope（Qwen4-Max / Qwen3.8-Flash / text-embedding-v3） |
| **数据与缓存** | MySQL 8.4、MyBatis-Plus、Redis（不可用时自动降级本地/数据库模式） |
| **认证与鉴权** | Sa-Token（基于路由拦截与 `@SaCheckRole("ADMIN")` 注解鉴权） |
| **地图与天气** | 高德地图 Web Service API & JS API |
| **前端工程** | React 19、TypeScript、Vite 6、Tailwind CSS、Vitest、Playwright |
| **可观测性** | Micrometer、Prometheus、Grafana、Tempo、OpenTelemetry |

---

## 目录结构

```text
.
├── TripStar-Java/                  # 后端 17 模块 Maven 工程（端口 8081）
│   ├── app/                        # 启动入口、REST/SSE 控制器、数据库 DDL/种子数据
│   ├── common/                     # 公共基础设施（core / json / mybatis / redis / satoken / web）
│   ├── modules/                    # 业务领域模块（identity / poi / map / ai / planning / trip / order）
│   ├── docs/                       # 后端架构与模块导读
│   ├── .env.example                # 后端环境变量模板
│   └── pom.xml                     # 父 POM（Spring Boot 4.0.7 + Spring AI 2.0.3）
├── TripStar-Web/                   # 前端工程（React 19 + TypeScript + Vite 6，端口 5174）
│   ├── src/                        # 页面、组件、状态管理与 Vitest 单元测试
│   └── e2e/                        # Playwright 端到端测试
├── docs/                           # 技术架构、演进路线与优化日志
├── ops/observability/              # Prometheus / Grafana / Tempo 配置
├── scripts/                        # macOS / Windows 启停脚本与离线评测辅助脚本
├── .github/                        # CI 流水线（ci.yml）、Dependabot 与 Issue/PR 模板
├── docker-compose.observability.yml# 本地可观测性组件一键编排
├── .env.example                    # 根目录环境变量示例模板（不含真实密钥）
├── SECURITY.md                     # 安全策略与部署安全规范
├── CHANGELOG.md                    # 版本变更记录
├── CONTRIBUTING.md                 # 贡献指南
└── LICENSE                         # MIT 开源协议
```

---

## 第三方 API 与数据合规声明

1. **自备第三方 API Key**：本仓库**不包含**任何真实的阿里云百炼（DashScope / Qwen）、高德地图、和风天气或第三方平台密钥/Cookie。运行完整在线规划功能前，请自行前往对应官方平台申请 API Key，并遵守各平台的服务条款与调用配额限制。
2. **示例数据说明**：
   - `TripStar-Java/app/src/main/resources/db/data.sql` 仅包含少量手工编写的演示种子 POI（北京/杭州/成都）及本地演示账号。
   - `TripStar-Java/modules/trip/src/main/resources/knowledge/travel-knowledge-6cities.json` 为手工整理的教学与评测示例知识库（`curated_seed`），不含受限第三方抓取数据、真实用户隐私或外部私有缓存。
   - 离线测试集（Golden Eval / RAG Eval / Judge Calibration）仅用于确定性回归测试，无真实用户数据。

---

## 快速开始

### 1. 环境要求

- **JDK 21**（注意：必须使用 JDK 21，JDK 17 无法编译）
- **Maven 3.9+**
- **Node.js 22+** & npm 10+
- **MySQL 8.4**（仅本地完整运行需要；执行离线单元测试 `mvn test` 无需 MySQL）
- **Redis 7+**（可选；未启动时缓存与幂等锁会自动降级）

### 2. 配置环境变量

从模板复制 `.env` 文件（`.env` 已在 `.gitignore` 中忽略，绝不会被提交）：

```bash
cp .env.example .env
```

按需在 `.env` 中填入：
- `DB_USERNAME`、`DB_PASSWORD`（本地 MySQL 账密）
- `AI_DASHSCOPE_API_KEY`（阿里云百炼 API Key，开启在线 AI 规划时设置 `AI_DASHSCOPE_ENABLED=true` 或在前端设置弹窗配置）
- `AMAP_KEY`（高德 Web 服务 API Key）
- `CORS_ALLOWED_ORIGINS`（默认已放行 `http://localhost:5174` 等本地前端地址）

> 提示：你也可以在前端页面右上角「设置」弹窗中配置 API Key，配置会保存在本地未入库的 `TripStar-Java/runtime_settings.json`。

### 3. 一键启动（本地全栈）

- **macOS**：
  ```bash
  ./scripts/start-mac.sh
  # 停止服务
  ./scripts/stop-mac.sh
  ```
- **Windows（PowerShell）**：
  ```powershell
  .\scripts\start-win.ps1
  # 停止服务
  .\scripts\stop-win.ps1
  ```

启动完成后访问：
- 前端地址：`http://127.0.0.1:5174`
- 后端地址：`http://127.0.0.1:8081`
- 本地演示账号（仅限开发体验，部署前务必修改）：游客 `demo / 123456`，管理员 `admin / admin123`

### 4. 可选：启动本地可观测性面板

```bash
docker compose -f docker-compose.observability.yml up -d
```
- Grafana：`http://127.0.0.1:3000`
- Prometheus：`http://127.0.0.1:9090`

---

## 构建与离线测试（无需付费 API Key）

```bash
# 1. 后端单元测试 + 110 Golden Eval + 84 RAG Eval（完全离线）
cd TripStar-Java
mvn -B test

# 2. 后端打包
mvn -B -DskipTests package

# 3. 前端类型检查 + Vitest 单测 + 生产构建
cd ../TripStar-Web
npm ci
npx tsc --noEmit
npx vitest run
npm run build
```

---

## 隐私与安全提示

- 严禁提交 `.env`、`TripStar-Java/runtime_settings.json`、`config/`、任何 API Key / Cookie / 私钥及本地数据库备份。
- 请勿将 `docker-compose.observability.yml` 的默认匿名 Grafana 或 Actuator Prometheus 端点直接暴露在公网。
- 生产环境请通过 `CORS_ALLOWED_ORIGINS` 明确指定前端域名，并按需关闭 `AI_TRACE_ENABLED=false`。
- 更多安全规范与依赖漏洞说明请参阅 [SECURITY.md](./SECURITY.md)。

---

## 已知限制与后续计划

- 当前内置演示 POI 种子数据主要覆盖北京、杭州、成都，其他城市依赖配置高德 API Key 动态检索。
- 前端开发工具链（`vite` / `vitest`）存在仅限开发态的 `npm audit` 告警，已接入 Dependabot 持续跟踪后续大版本平滑升级。
- 更多演进规划请见 [docs/ROADMAP.md](./docs/ROADMAP.md) 与 [docs/EVOLUTION-DIRECTIONS.md](./docs/EVOLUTION-DIRECTIONS.md)。

---

## 开源协议

本项目原创代码基于 **[MIT License](./LICENSE)** 开源。第三方依赖库、大模型服务及高德地图 API 受其各自开源协议或服务条款约束。
