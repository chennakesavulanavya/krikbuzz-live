# Architecture

```
React SPA (Vite) --REST /api--> Spring Boot --JPA--> PostgreSQL
        \--native WS /ws?matchId&since--> WebSocketHandler  (same JVM)
                                   \--> Gemini API (server-side only)
```

## Key design decisions

1. **Postgres is the source of truth.** Every ball is inserted into `balls` before anything is broadcast.
   Broadcast happens *after commit* (transaction synchronization), so a fan never sees a ball that is not persisted.
2. **Sequence numbers.** `matches.last_seq` is incremented under a row lock (`SELECT ... FOR UPDATE`) in the
   same transaction that inserts the ball, giving gapless, strictly increasing `seq` per match.
   `UNIQUE (match_id, seq)` is the backstop.
3. **Reconnect replay.** Client connects to `/ws?matchId=X&since=N`. The server registers the session in a
   buffering state, replays `balls WHERE seq > N ORDER BY seq`, then flushes anything broadcast meanwhile
   (deduplicated by seq) before switching to live mode. `GET /api/matches/:id/balls?since=N` serves the same data over REST.
4. **Scoring is derived from stored balls**, not kept as free-floating counters: runs = bat runs + extras;
   a delivery is legal unless wide/no-ball; overs = legal balls / 6; run rate = runs / (legal balls / 6).
5. **Auth.** BCrypt passwords, stateless JWT (HS256) carrying the role. Role checks are enforced in the
   backend (`@PreAuthorize` / filter chain) - the UI only hides controls. WebSocket auth uses the same JWT.
6. **Predictions.** One per (match, user, over) via a unique constraint; rejected once the over has begun
   (a ball exists for that over). Scoring runs once per over inside a transaction and flips `scored` atomically,
   so it cannot double-award.
7. **Chat.** Per-user rate limit (token bucket, server-side) then AI moderation (Gemini; if unavailable a
   conservative local blocklist applies - fail-closed on blocked terms, never silently skipped).
8. **AI grounding.** "Ask the Match" and commentary prompts contain only data queried from the DB for that
   match; the system prompt forbids outside statistics and the service answers "not in the match data" when the
   context lacks the answer. API key is read from env and never leaves the server.
9. **Simulator.** A scheduled task emits a ball for `demo` at a fixed interval (<= 3 s) forever; admin
   `POST /api/matches/:id/simulate` controls it.

## Packages (backend, `live.krikbuzz`)
`config` (security, CORS, WS) | `health` | `auth` | `match` (scoring, balls, simulator) | `ws` |
`prediction` | `chat` | `ai`. Schema is owned by Flyway migrations in `src/main/resources/db/migration`.

Implemented so far: `health`, `auth` (signup/login/me, BCrypt, JWT filter, DB-backed roles, admin seeding), `match` (ball persistence with row-locked gapless sequence numbers, scoring, ball feed and score REST endpoints - items 1, 2, 4), `config` (security, CORS, error handler) and the schema. Everything else above (item 3 WebSocket replay, 6-9 predictions, chat, AI, simulator) is design only and not yet built.

