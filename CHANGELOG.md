# Changelog

All notable changes to **TripStar (织途)** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.1] - 2026-12-27

### Added
- **Aliyun ECS Deployment & Operations Guide** (`docs/guides/aliyun-ecs-deployment.md`): Complete production setup for Ubuntu 22.04 (2 vCPU / 2 GiB RAM + 4 GiB Swap), low-memory MySQL 8.0 & JVM tuning, Nginx reverse proxy with SSE/WebSocket support, systemd service management, and repeatable release workflow.

### Improved
- **Planning Orchestrator Documentation**: Added comprehensive pipeline Javadoc and inline comments in `PlanningOrchestrator` covering the 7-stage planning workflow, concurrency limits, fault isolation, and observability.

### Fixed
- **CI Test Determinism**: Stabilized `RoutePostProcessorTest` with a fixed future Wednesday start date (preventing cross-timezone Monday-closure swaps) and replaced timing assumptions in weather aggregation concurrency tests with `CountDownLatch`.

## [0.1.0] - 2026-12-25

### Added
- **Multi-module Java 21 / Spring Boot 4.0.7 Backend (`TripStar-Java`)**:
  - 17-module architecture (`app`, `common/*`, `modules/*`) covering identity (Sa-Token), POI & SKU inventory, Amap & weather integration, AI adapter layer, deterministic + hybrid route planning, trip management, and booking orders.
  - **Hybrid Planning Engine**: Geographic district clustering skeleton + LLM selection + deterministic route post-processing (nearest-neighbor & 2-opt) + consistency validation (`PlanConsistencyChecker`) + AI quality review & targeted repair loop.
  - **AI Adapter Isolation & Stable SDKs**: Unified `AiGateway` abstraction (`com.zkry.ai.adapter.springai`) on stable Spring AI `2.0.3` and Spring AI Alibaba `2.0.3.0` (zero milestone/RC dependencies), with smart model routing (`qwen4-max` + `qwen3.8-flash`).
  - **Offline Evaluation Gates**: 446 backend unit/integration/eval tests including 110 Golden Dataset Eval cases, 84 RAG Recall@5 Eval cases, and 50 Judge Calibration cases.
  - **Observability Stack**: Micrometer/Prometheus metrics (including latency histogram buckets and cached token metrics), OpenTelemetry trace propagation, and local `docker-compose.observability.yml` (Prometheus + Grafana + Tempo).
- **React 19 + TypeScript Frontend (`TripStar-Web`)**:
  - Full workflow for AI planning studio (SSE real-time progress), manual itinerary editing, POI exploration & map routing, booking/orders, and admin management, backed by 67 Vitest unit tests.
- **Open-Source Engineering Base**:
  - MIT License, bilingual `README.md` / `README.en.md`, `SECURITY.md`, `CONTRIBUTING.md`, `.env.example`, `.editorconfig`, `.gitattributes`.
  - GitHub Actions CI (`ci.yml`) with offline Maven tests, frontend TypeCheck/Vitest/Build, and Gitleaks secret scanning, plus Dependabot (`dependabot.yml`) and Issue/PR templates.

### Security
- Removed hardcoded default database password fallbacks from `application-dev.yml` and startup scripts; added automatic local `.env` loading.
- Replaced wildcard `*` CORS configuration with environment-configurable `CORS_ALLOWED_ORIGINS`.
- Hardened `.gitignore` to strictly exclude local secrets, runtime settings, logs, databases, and `_archive_local/`.
