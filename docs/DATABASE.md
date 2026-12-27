# Database schema

Managed by Flyway (`backend/src/main/resources/db/migration/V1__initial_schema.sql`); Hibernate runs with
`ddl-auto: validate`. Verified by applying to PostgreSQL 16.

| Table | Purpose | Key constraints |
|---|---|---|
| `users` | Accounts. `role` = `FAN` or `ADMIN`; password stored as BCrypt hash | unique username, unique email, role CHECK |
| `matches` | Matches. `id` is a string (`demo`). `last_seq` = last assigned ball sequence | status CHECK |
| `balls` | Every delivery. `seq` increases per match; `legal` false for wide/no-ball; extras and wicket recorded | `UNIQUE(match_id, seq)`, FK match, extra_type CHECK |
| `predictions` | Fan prediction of runs in an over; `scored`/`points` set once | `UNIQUE(match_id, user_id, over_no)` |
| `chat_messages` | Chat with moderation outcome (`ALLOWED`/`BLOCKED`) and reason | status CHECK, index (match, time) |

Seed: match `demo` (Mumbai Mavericks vs Chennai Challengers, 20 overs, LIVE).

Design notes: score totals are computed from `balls` rather than stored; the unique constraints on
`(match_id, seq)` and `(match_id, user_id, over_no)` enforce ordering and one-prediction-per-over at the database level.

V2 adds index ix_balls_match_innings_over (match_id, innings, over_no). alls.ball_in_over = legal balls bowled in the over after this delivery (0 for a wide/no-ball before any legal ball); over_no = legal balls before the delivery / 6.
