# Krikbuzz Live

Live cricket match centre with AI: persistent ball-by-ball feed, WebSocket broadcast with
sequence numbers and reconnect replay, predictions + leaderboard, moderated fan chat, AI commentary
and a grounded "Ask the Match". Demo match id: `demo`.

**Status:** Phase 1 (foundation) plus the M1 and M2 backends (auth/roles; persisted ball feed, scoring, `GET /api/matches/:id/balls`, `GET /api/matches/:id/score`, admin `POST /api/matches/:id/balls`) are implemented.
M3-M7 (WebSocket broadcast/replay, simulator, predictions, chat, AI, full UI) are not implemented yet; see [docs/ROADMAP.md](docs/ROADMAP.md) for what is done and what is next.

## Stack
React + Vite + Tailwind CSS 4 + React Router + Axios | Java 21, Spring Boot 3.5, Spring Security + JWT,
Spring Data JPA/Hibernate, Flyway, native WebSocket | PostgreSQL 16 | Google Gemini.

## Prerequisites
JDK 21, Maven 3.9+, Node 20+, Docker (for local PostgreSQL) or any PostgreSQL 14+.

## Run locally
```powershell
# 1. configuration
copy .env.example .env      # then set JWT_SECRET (and DB_PASSWORD)

# 2. database
docker compose up -d

# 3. backend (http://localhost:8080)
cd backend
$env:JAVA_HOME = "<path to JDK 21>"
$env:JWT_SECRET = "<32+ random bytes>"; $env:DB_PASSWORD = "<same as .env>"
mvn spring-boot:run

# 4. frontend (http://localhost:5173, proxies /api and /ws to :8080)
cd frontend
npm install
npm run dev
```
Verify: `curl http://localhost:8080/api/health` -> `{"status":"ok","database":"up",...}`.

## Build and test
```powershell
cd backend;  mvn verify          # unit + integration tests (H2 in PostgreSQL mode)
cd frontend; npm run build
```

### Testing on PostgreSQL
Tests default to in-memory H2. To run the identical suite on the Docker PostgreSQL (fresh database each run):
```powershell
docker exec krikbuzz-live-postgres-1 psql -U krikbuzz -d postgres -c "DROP DATABASE IF EXISTS krikbuzz_test" -c "CREATE DATABASE krikbuzz_test"
$env:TEST_DB_URL="jdbc:postgresql://localhost:5432/krikbuzz_test"; $env:TEST_DB_USER="krikbuzz"; $env:TEST_DB_PASSWORD="<DB_PASSWORD>"
cd backend; mvn verify
```

## Configuration
All settings come from environment variables - see [.env.example](.env.example). Secrets (JWT secret,
DB password, Gemini key) are never committed and never sent to the browser.

## Docs
[ARCHITECTURE.md](ARCHITECTURE.md) | [docs/DATABASE.md](docs/DATABASE.md) | [docs/ROADMAP.md](docs/ROADMAP.md)

