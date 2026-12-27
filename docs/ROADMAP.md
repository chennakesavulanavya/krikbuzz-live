# Implementation roadmap

Deadline: 27 Dec 2026, 11:59 PM IST. Order = mandatory evaluation items first; each milestone ends with passing tests.

| # | Milestone | Deliverables | Status |
|---|---|---|---|
| P1 | Foundation | Monorepo, Vite/Tailwind app, Spring Boot app, Flyway schema, `/api/health`, Postgres via Docker | **Done** (verified) |
| M1 | Auth + roles | `POST /api/auth/signup`, `/login`; BCrypt; JWT filter; first-class `ADMIN` role enforced server-side; seeded admin from env; tests for 401/403 | **Backend done, 8/8 tests pass** (auth UI in M7; admin-only endpoint tests arrive with `/simulate` in M3) |
| M2 | Score + ball feed | Ball entity/repo; transactional seq allocation; scoring service (legal balls, extras, run rate, wickets); `GET /api/matches/:id/balls?since=`; match summary endpoint; unit tests for scoring | **Done: 34/34 tests on H2 and PostgreSQL 16** |
| M3 | Realtime | Native WS `/ws?matchId&since`; broadcast after commit (<1 s); replay-then-live without gaps/dupes; `POST /api/matches/:id/simulate` (admin) + scheduled simulator >= 1 ball / 3 s forever; integration test for reconnect | Not started |
| M4 | Predictions | `POST .../predictions`; lock once over starts; unique per over; idempotent scoring on over completion; `GET .../leaderboard`; live leaderboard push | Not started |
| M5 | Chat | `POST .../chat`; per-user rate limit; Gemini moderation + local fallback; WS chat broadcast | Not started |
| M6 | AI | Commentary generation per ball (stored); `POST .../ask` grounded in DB context; refuse when data missing | Not started |
| M7 | UI polish | Match centre, login/signup, prediction + leaderboard + chat + ask panels, reconnect indicator, responsive, ARIA/keyboard, error states | Not started |
| -  | Bonus | Only after M1-M7 work | Not started |

Test strategy: JUnit unit tests for scoring/locking/rate-limit logic; `@SpringBootTest` + MockMvc for REST and
security; WebSocket client integration test for replay ordering; run `mvn verify` after every milestone.

