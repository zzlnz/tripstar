# Contributing to TripStar (织途)

Thank you for your interest in contributing to **TripStar**!

## Development Setup

1. **Prerequisites**: JDK 21, Maven 3.9+, Node.js 22+, MySQL 8.4 (optional for offline unit tests), Redis 7+ (optional, auto-degrades locally).
2. **Environment Configuration**:
   ```bash
   cp .env.example .env
   ```
   Fill in your local database password and API keys in `.env` (gitignored). **Never commit `.env`, `runtime_settings.json`, or any API keys/cookies.**

## Running Tests Locally

- **Backend (offline, no paid API keys required)**:
  ```bash
  cd TripStar-Java
  mvn -B test
  ```
- **Frontend**:
  ```bash
  cd TripStar-Web
  npm ci
  npx tsc --noEmit
  npx vitest run
  npm run build
  ```

## Commit & Pull Request Guidelines

- Follow [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `docs:`, `refactor:`, `test:`, `security:`, `ci:`, `chore:`).
- Keep PRs focused and include tests for new scheduling rules, validation checks, or API changes.
- Ensure all GitHub Actions CI checks (Backend Tests & Golden Eval, Frontend Build & Vitest, Gitleaks Secret Scan) pass before requesting review.
