<div align="center">

# TripStar (织途)

**Weaving inspiration into smooth, realistic travel itineraries** — A full-stack AI travel planning and booking platform built with Java 21, Spring Boot 4, Spring AI Alibaba, React 19, and TypeScript.

[中文](./README.md) | [English](./README.en.md)

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/)
[![Spring Boot 4.0.7](https://img.shields.io/badge/Spring%20Boot-4.0.7-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![React 19](https://img.shields.io/badge/React-19-61dafb.svg)](https://react.dev/)

</div>

---

## Overview & Implemented Features

**TripStar** addresses common failure modes of pure-LLM travel planners (cross-city zig-zagging, opening-hour conflicts, budget overruns, and hallucinated POIs) by combining **deterministic geographic scheduling**, **structured LLM selection**, and **automated validation/repair loops**:

- **AI Planning Studio (Real-Time SSE)**: Compiles natural-language requests (city, duration, budget, mobility/fitness, dietary restrictions, must-see/avoid constraints) and streams planning progress via Server-Sent Events.
- **Hybrid Planning & Deterministic Validation Engine**:
  - `hybrid` (default): Geographic district clustering skeleton + LLM selection & theming to eliminate backtracking; also supports `ai-free`, `ai-led`, and `rule` strategies.
  - **Deterministic Post-Processing & Consistency Checks**: Intra-day nearest-neighbor + 2-opt route ordering, meal & hotel centroid anchoring, `PlanConsistencyChecker` deterministic checks, and an AI quality review & targeted repair loop (≤ 2 rounds).
- **Isolated AI Adapter Layer & Smart Routing**: Unified `AiGateway` adapter (`com.zkry.ai.adapter.springai`) running on stable Spring AI `2.0.3` and Spring AI Alibaba `2.0.3.0` (zero milestone/RC artifacts), with automatic routing between primary (`qwen4-max`) and fast (`qwen3.8-flash`) models.
- **Lightweight Travel Knowledge RAG**: 270 curated travel tips across 6 cities with an offline Recall@5 evaluation gate.
- **Maps, Weather & POI Discovery**: Integrates Amap (Gaode) Web Service API (POI, route duration, weather) and interactive frontend route visualization, plus manual itinerary editing.
- **Booking & Admin Management**: SKU inventory management, idempotent booking orders, and role-based admin dashboards (`@SaCheckRole("ADMIN")` via Sa-Token).
- **Observability & Offline Evaluation Gates**: Micrometer + Prometheus metrics (including latency histogram buckets and cached token counters), OpenTelemetry trace export (`docker-compose.observability.yml`), 446 offline backend tests (including 110 Golden Eval and 84 RAG Eval cases), and 67 frontend Vitest unit tests.

---

## Architecture & Scheduling Pipeline

```mermaid
flowchart LR
    U[User Request & Constraints] --> IC[IntentCompiler]
    IC --> POOL[CandidatePoolBuilder<br/>POI + Amap + Weather + RAG]
    POOL --> PLAN[Hybrid Planning Strategy<br/>Geo Skeleton + LLM Selection]
    PLAN --> POST[RoutePostProcessor<br/>Nearest-Neighbor + 2-opt + Anchors]
    POST --> CHECK[PlanConsistencyChecker<br/>Deterministic Validation]
    CHECK --> REVIEW[AI Quality Review & Repair Loop ≤ 2]
    REVIEW --> SSE[PlanAssembler + SSE & Persistence]
```

---

## Tech Stack

| Layer | Technologies |
| --- | --- |
| **Backend** | Java 21, Spring Boot `4.0.7`, Maven Multi-Module (17 modules) |
| **AI & RAG** | Spring AI `2.0.3`, Spring AI Alibaba `2.0.3.0`, DashScope (`qwen4-max`, `qwen3.8-flash`, `text-embedding-v3`) |
| **Data & Cache** | MySQL 8.4, MyBatis-Plus, Redis (auto-degrades locally if unavailable) |
| **Auth** | Sa-Token (route interception + `@SaCheckRole("ADMIN")`) |
| **Maps & Weather** | Amap (Gaode) Web Service API & JS API |
| **Frontend** | React 19, TypeScript, Vite 6, Tailwind CSS, Vitest, Playwright |
| **Observability** | Micrometer, Prometheus, Grafana, Tempo, OpenTelemetry |

---

## Repository Structure

```text
.
├── TripStar-Java/                  # 17-module Maven backend (port 8081)
│   ├── app/                        # Application entry, REST/SSE controllers, DDL & seed SQL
│   ├── common/                     # Shared modules (core / json / mybatis / redis / satoken / web)
│   ├── modules/                    # Domain modules (identity / poi / map / ai / planning / trip / order)
│   ├── docs/                       # Backend architecture guides
│   ├── .env.example                # Backend environment variable template
│   └── pom.xml                     # Parent POM
├── TripStar-Web/                   # React 19 + TypeScript + Vite 6 frontend (port 5174)
│   ├── src/                        # Pages, components, state, Vitest unit tests
│   └── e2e/                        # Playwright end-to-end tests
├── docs/                           # Architecture overview, roadmap, optimization log
├── ops/observability/              # Prometheus / Grafana / Tempo configs
├── scripts/                        # macOS / Windows startup scripts & eval helpers
├── .github/                        # CI workflows, Dependabot, Issue/PR templates
├── docker-compose.observability.yml# Local observability stack
├── .env.example                    # Root environment template (placeholders only)
├── SECURITY.md                     # Security policy & deployment guidelines
├── CHANGELOG.md                    # Release changelog
├── CONTRIBUTING.md                 # Contribution guidelines
└── LICENSE                         # MIT License
```

---

## Third-Party APIs & Data Compliance Notice

1. **Bring Your Own API Keys**: This repository contains **no** real DashScope/Qwen, Amap, weather, or third-party credentials/cookies. Obtain your own keys from the respective providers and comply with their Terms of Service.
2. **Sample & Evaluation Data**:
   - `TripStar-Java/app/src/main/resources/db/data.sql` contains only minimal hand-crafted demo seed POIs (Beijing, Hangzhou, Chengdu) and local demo accounts.
   - `TripStar-Java/modules/trip/src/main/resources/knowledge/travel-knowledge-6cities.json` is a curated educational/sample knowledge base (`curated_seed`) with no scraped third-party user content or private caches.
   - Offline evaluation datasets (Golden Eval / RAG Eval / Judge Calibration) contain synthetic test cases only.

---

## Quick Start

### 1. Prerequisites

- **JDK 21** (required; JDK 17 will not compile)
- **Maven 3.9+**
- **Node.js 22+** & npm 10+
- **MySQL 8.4** (required for full-stack run; **not** required for offline `mvn test`)
- **Redis 7+** (optional; gracefully degrades locally)

### 2. Configure Environment Variables

```bash
cp .env.example .env
```

Edit `.env` (gitignored) to provide your local `DB_USERNAME`, `DB_PASSWORD`, `AI_DASHSCOPE_API_KEY`, and `AMAP_KEY`. You can also configure runtime AI/map keys in the frontend Settings dialog, which saves to the gitignored `TripStar-Java/runtime_settings.json`.

### 3. Run Locally

- **macOS**:
  ```bash
  ./scripts/start-mac.sh
  # Stop services
  ./scripts/stop-mac.sh
  ```
- **Windows (PowerShell)**:
  ```powershell
  .\scripts\start-win.ps1
  # Stop services
  .\scripts\stop-win.ps1
  ```

Default URLs:
- Frontend: `http://127.0.0.1:5174`
- Backend: `http://127.0.0.1:8081`
- Local demo accounts (change before any shared/production deployment): `demo / 123456`, `admin / admin123`

---

## Build & Offline Testing (No Paid API Keys Needed)

```bash
# Backend unit tests + 110 Golden Eval + 84 RAG Eval (fully offline)
cd TripStar-Java
mvn -B test
mvn -B -DskipTests package

# Frontend typecheck + Vitest + production build
cd ../TripStar-Web
npm ci
npx tsc --noEmit
npx vitest run
npm run build
```

---

## Security & Privacy

- Never commit `.env`, `TripStar-Java/runtime_settings.json`, `config/`, API keys, cookies, private keys, or database dumps.
- Do not expose local `docker-compose.observability.yml` (anonymous Grafana) or Actuator Prometheus endpoints to the public internet.
- Set explicit `CORS_ALLOWED_ORIGINS` and `AI_TRACE_ENABLED=false` in production.
- See [SECURITY.md](./SECURITY.md) for vulnerability reporting and dependency advisories.

---

## Known Limitations & Roadmap

- Bundled demo seed POIs cover Beijing, Hangzhou, and Chengdu; other cities rely on configuring an Amap Web Service API key.
- Frontend dev-only dependencies (`vite` / `vitest`) have `npm audit` advisories that do not enter production bundles and are tracked via Dependabot for controlled major-version upgrades.
- See [docs/ROADMAP.md](./docs/ROADMAP.md) and [docs/EVOLUTION-DIRECTIONS.md](./docs/EVOLUTION-DIRECTIONS.md) for upcoming work.

---

## License

Original source code in this repository is licensed under the **[MIT License](./LICENSE)**. Third-party dependencies, LLM services, and Amap APIs remain subject to their respective licenses and terms of service.
