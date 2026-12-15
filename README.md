# 织途 · TripStar 智能行程规划与预订系统

> **把灵感织成顺路好行程** — 基于 Java 21 + Spring Boot 4 + MyBatis-Plus + Redis + Spring AI Alibaba 与 React 19 + TypeScript + 高德地图 JS API 构建的前后端分离智能旅游行程规划与预订平台。

## 目录结构

```text
.
├── TripStar-Java/          # 后端多模块工程（Spring Boot 4.0.7 + Java 21 + Maven）
│   ├── app/                # 启动模块与 REST/SSE 接口层（端口 8081）
│   ├── common/             # 公共基础模块（core / json / mybatis / redis / satoken / web）
│   ├── modules/            # 业务模块（identity / poi / map / ai / planning / trip / order）
│   ├── docs/               # 后端架构与代码导读文档
│   └── runtime_settings.json # 本地运行时配置（API Key / 模型配置，已忽略不入库）
├── TripStar-Web/           # 前端工程（React 19 + TypeScript + Vite 6 + Tailwind，端口 5174）
│   ├── src/                # 前端源码、组件、状态与单元测试
│   └── e2e/                # Playwright 端到端测试
├── scripts/                # 跨平台一键启停脚本
│   ├── start-mac.sh        # macOS 一键启动前后端
│   ├── stop-mac.sh         # macOS 一键停止前后端
│   ├── start-win.ps1       # Windows PowerShell 一键启动脚本
│   ├── stop-win.ps1        # Windows PowerShell 一键停止脚本
│   ├── 启动织途.bat         # Windows 双击快捷启动
│   └── 停止织途.bat         # Windows 双击快捷停止
├── docs/                   # 项目文档总览
│   ├── 项目核心功能.md      # 系统核心功能清单与技术栈说明
│   ├── PLAN-OVERVIEW.md    # 规划体系总览
│   ├── ROADMAP.md          # 迭代路线图
│   ├── defense/            # 答辩演示指南、话术、14页演示文稿、答辩报告与实测图表
│   ├── guides/             # 架构升级计划与第三方 API 参考资料
│   ├── notes/              # 痛点与缺陷排查记录
│   ├── staging/            # 阶段性设计规格与实现计划
│   └── archive/            # 历史方案归档
├── config/                 # 本地 API Key 备忘（仅本机留存，.gitignore 已忽略）
└── logs/                   # 前后端统一运行日志目录（.gitignore 已忽略）
```

## 快速启动

### 环境要求

- **JDK 21**、**Maven 3.9+**
- **MySQL 8.4**（默认 `root / 123456`，自动创建 `tripstar` 库并由 Spring SQL 初始化表结构与种子数据）
- **Redis 6/7**（可选，未启动时自动降级本地/数据库模式）
- **Node.js 18+** / npm

### macOS 一键启停

```bash
# 启动后端 (8081) 与前端 (5174)
./scripts/start-mac.sh

# 停止前后端服务
./scripts/stop-mac.sh
```

### Windows 一键启停

双击 `scripts/启动织途.bat`（停止则双击 `scripts/停止织途.bat`），或在项目根目录 PowerShell 中执行：

```powershell
.\scripts\start-win.ps1
.\scripts\stop-win.ps1
```

## 访问地址与演示账号

- **前端页面**：`http://127.0.0.1:5174`
- **后端 API**：`http://127.0.0.1:8081`（健康检查 `GET /health`）
- **普通游客**：`demo` / `123456`
- **管理员**：`admin` / `admin123`

## 常用开发与验证命令

```bash
# 后端编译、单元测试与打包
cd TripStar-Java && mvn test && mvn -DskipTests package

# 前端单元测试与生产构建
cd TripStar-Web && npm test && npm run build
```

更多答辩演示流程与技术细节请查阅 [`docs/defense/DEFENSE_GUIDE.md`](docs/defense/DEFENSE_GUIDE.md) 与 [`docs/项目核心功能.md`](docs/项目核心功能.md)。
