# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability in **TripStar (织途)**, please **do not** open a public GitHub issue with exploit details. Instead:

1. Use GitHub's **Private Vulnerability Reporting** (Security Advisories) on this repository if enabled, or
2. Contact the maintainer directly via GitHub (`@zzlnz`) with reproduction steps and affected file paths.

We aim to acknowledge reports within 72 hours and provide a remediation plan once confirmed.

## Secure Configuration Guidelines

When running TripStar locally or deploying to a server, follow these security practices:

1. **Never commit secrets**:
   - Keep `.env`, `TripStar-Java/runtime_settings.json`, `config/`, private keys, and any optional third-party cookies strictly outside Git (already listed in `.gitignore`).
   - Always start from `.env.example` and supply your own API keys (Alibaba Cloud DashScope / Amap Web Service) and database credentials.
2. **Change default demo credentials**:
   - The local seed script (`TripStar-Java/app/src/main/resources/db/data.sql`) creates local demo accounts (`demo` / `admin`) for development evaluation only. Disable or change these credentials immediately in any shared or production environment.
3. **Restrict CORS origins**:
   - `CORS_ALLOWED_ORIGINS` defaults to local Vite dev origins (`http://localhost:5174,http://127.0.0.1:5174,http://localhost:5173,http://127.0.0.1:5173`). Configure explicit production domains rather than `*`.
4. **Protect observability & Actuator endpoints**:
   - Spring Boot Actuator exposes `health,info,metrics,prometheus` for local diagnostics, and `docker-compose.observability.yml` configures local Grafana with anonymous Admin access. **Do not expose Actuator Prometheus endpoints or the local Grafana stack directly to the public internet.**
5. **AI prompt trace logs**:
   - `AI_TRACE_ENABLED` defaults to `true` for local debugging and writes prompts/outputs to `./logs/ai-trace`. Set `AI_TRACE_ENABLED=false` in production if user prompts may contain sensitive data.

## Dependency Security & Known Dev-Tool Advisories

- Automated dependency monitoring is configured via `.github/dependabot.yml` for Maven (`TripStar-Java`), npm (`TripStar-Web`), and GitHub Actions.
- **Note on frontend dev-only audit findings**: `npm audit` in `TripStar-Web` currently reports advisories strictly inside development/testing toolchain packages (`vite`, `vitest`, `tinypool`, `jsdom`, `parse5`, `esbuild`), which are **not** bundled into the production frontend build. Major-version upgrades are tracked via Dependabot and evaluated separately to preserve compatibility.
