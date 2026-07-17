# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

InsightFin is a personal finance platform in production at insightfin.app. The
core product (transactions, budgets, goals, categories) predates the current
focus; the active development surface is the **Coach Agent** — a conversational
financial assistant built on Microsoft Foundry Agent Service + Foundry IQ,
living at `ai/app/coach_agent/`. It is a new layer on top of the existing
batch-feedback pipeline (`ai/app/agent/`), which keeps running untouched.

## Monorepo layout

| Directory | Stack | Role |
| --- | --- | --- |
| `core-api/` | Java 21, Quarkus 3.17, PostgreSQL | Main REST API (users, transactions, categories, goals, budgets, AI feedback) + the Coach's SSE proxy |
| `ai/` | Python 3.12, FastAPI | Two independent subsystems: `app/agent/` (batch feedback orchestrator) and `app/coach_agent/` (Foundry Coach Agent) |
| `frontend/web/` | Angular 21, Tailwind CSS 4 | Web client, including the `/coach` chat experience |
| `frontend/mobile/` | — | Reserved, not yet developed |
| `k8s/` | — | Manifests for a production-like **local** cluster (not what's deployed to Azure — see Deployment below) |

## Commands

### core-api (Java 21 / Quarkus / Maven)

```bash
cd core-api
./mvnw test                              # full suite (~195 tests: JUnit 5 + Mockito + REST-Assured + H2)
./mvnw test -Dtest=TransactionServiceTest # single test class
./mvnw test -Dtest=TransactionServiceTest#create_succeeds_savesTransactionAndPublishesEvent  # single method
```
Requires JDK 21 (`JAVA_HOME` must resolve to it — `/usr/libexec/java_home -v 21` on macOS). Tests run against H2 (`src/test/resources/application.properties`), not Postgres — no Docker needed to run them.

### ai (Python 3.12 / FastAPI / pytest)

```bash
cd ai
python3.12 -m venv .venv && source .venv/bin/activate  # python3 on macOS is usually too old (3.9) — must be 3.12
pip install -r requirements.txt -r requirements-dev.txt
pytest                    # full suite
pytest tests/test_orchestrator.py::TestAnalyze::test_happy_path_calls_post_feedback  # single test
```

### frontend/web (Angular 21)

```bash
cd frontend/web
npm install
npm start                 # ng serve, http://localhost:4200
npm run lint              # ng lint
npm test                  # Karma unit tests
npm run test:e2e          # Playwright e2e (frontend/web/tests-e2e/)
npm run build             # production build
```

### Full stack (Docker Compose)

```bash
make up                   # core-api + PostgreSQL + azurite via Docker Compose
make frontend-install && make frontend-run
```
`core-api/.env` and `ai/.env` are gitignored and required (copy from their
`.env.example`); the AI service also needs `az login` locally since Foundry
auth uses `DefaultAzureCredential`, so it's normally run on the host
(`cd ai && python main.py`), not in the container — the container variant
exists in compose but isn't the default dev path.

## Architecture

### Hexagonal architecture (core-api)

```
Request → Adapter (in/web) → UseCase (application/service) → Domain → Port (out) → Adapter (out/persistence) → Database
```
- `domain/port/in/` — one interface per use case; `domain/port/out/` — repository/gateway interfaces.
- `application/service/` — plain Java classes (no `@Inject`/CDI annotations on the class itself) implementing one or more use-case interfaces, constructor-injected.
- All wiring happens in `config/BeanConfig.java` via `@Produces @ApplicationScoped` factory methods — this is the one place that knows how concrete services map to interfaces. When a use case needs another use case (e.g. `TransactionService` needs `EvaluateBudgetAlertsUseCase`), it's a constructor parameter wired here — there's no CDI event bus (`@Observes`/`Event<T>`) anywhere in this codebase.
- Cross-service side effects (notifying the AI service) go through `domain/port/out/EventPublisher`, implemented by `adapter/out/ai/HttpEventPublisher` — a **fire-and-forget async HTTP call**, not a message broker. (There used to be a Kafka-based implementation; it was removed for cost reasons — see Deployment/cost notes below. Don't reintroduce a broker for this without a real throughput need.)

### The Coach Agent reasoning loop

`ai/app/coach_agent/` hosts a Microsoft Foundry Agent Service agent (gpt-4.1-mini) with 14 tools (reads, write-proposals, inline-chart tools — see `ai/app/coach_agent/tools/`). Key invariants:
- `user_id` is bound to the session by closure and never passed as a tool argument — this is the isolation boundary that prevents a prompt-injected message from reading another user's data.
- Write tools (`propose_*`) only ever emit an `action_proposal` SSE event; nothing mutates until the user approves in the frontend, and execution then goes through a deterministic core-api endpoint with no LLM in the loop.
- The AI service has **internal-only ingress** in production (not reachable from the public internet) — the only path in is through the Quarkus core-api proxy (`POST /coach/chat/stream`), which holds the JWT trust boundary. Every core-api → ai-service call carries a shared secret (`X-Internal-Auth` header / `INTERNAL_SHARED_SECRET`); ai-service fails closed (401) if the secret is unset or wrong.
- Conversation **metadata** lives in the platform DB (`coach_threads`); the actual **messages** live in Foundry threads — chat content is never duplicated into the app's own database.
- Foundry IQ (`file_search`) grounds conceptual answers in a curated corpus at `ai/coach_corpus/` (global + Brazil-specific finance topics); citations are inline `[n]` markers.

### Async work: HTTP, not a message broker

Both `transaction.created`-equivalent and `goal.contributed`-equivalent async
notifications (budget-alert evaluation, triggering the Coach's background LLM
analysis) are handled **without** a broker:
- Same-service reactions (e.g. core-api evaluating budget alerts after a
  transaction is created) are direct in-process calls between use cases,
  wired in `BeanConfig`.
- Cross-service reactions (core-api → ai-service, to kick off an async LLM
  analysis) go through `HttpEventPublisher` → ai-service's `POST /analyze`,
  which schedules the work via FastAPI `BackgroundTasks` and returns
  immediately. This is deliberately fire-and-forget (logged on failure, never
  retried) — acceptable because the analysis is a nice-to-have insight, not
  something the user is blocked on.

### Deployment reality (Azure)

- `core-api` and `ai-service` run as Azure Container Apps (Consumption plan,
  `insightfin-rg`, Brazil South), **scaled to zero when idle**
  (`minReplicas: 0`) — a cost-driven choice (see below). Cold start on the
  first request after idle is an accepted trade-off for this project's scale.
- Images are published to **GitHub Container Registry** (`ghcr.io`), not
  Azure Container Registry — ACR was removed to eliminate its fixed
  per-tier fee.
- Both services run in-process cron schedulers (`RecurringTransactionScheduler`
  in core-api, the monthly batch in ai-service's `Scheduler`) that only fire
  if the container happens to be awake at that moment. `.github/workflows/warmup.yml`
  pings them shortly before each cron time so they're warm — if you touch
  either cron's schedule, update the warmup workflow's timing to match.
  ai-service's ingress is internal-only, so its wake-up goes through a
  dedicated unauthenticated core-api endpoint, `GET /api/ops/warmup`, which
  proxies a fire-and-forget ping to ai-service's `/health`.
- `k8s/` is a separate, production-*like* manifest set for a **local**
  cluster — it is not what's actually deployed to Azure and can drift from
  the real Azure config (e.g. it still references `AZURE_OPENAI_*` naming
  from before the Foundry migration). Don't assume it reflects production.

## CI

One GitHub Actions workflow per service (`core-api.yml`, `ai-service.yml`,
`frontend.yml`), path-filtered so each only runs when its own directory
changes. PRs run the `test` job only; pushes to `main` also run `deploy`.
There's also `warmup.yml` (scheduled, no path filter — see above).
