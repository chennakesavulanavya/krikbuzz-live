-- Krikbuzz Live - initial schema (PostgreSQL; kept H2-PostgreSQL-mode compatible for tests).
-- Documented in docs/DATABASE.md.

CREATE TABLE users (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username      VARCHAR(40)  NOT NULL,
    email         VARCHAR(255) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(10)  NOT NULL DEFAULT 'FAN',
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_users_username UNIQUE (username),
    CONSTRAINT uq_users_email    UNIQUE (email),
    CONSTRAINT ck_users_role     CHECK (role IN ('FAN', 'ADMIN'))
);

CREATE TABLE matches (
    id          VARCHAR(40) PRIMARY KEY,          -- e.g. 'demo'
    team_a      VARCHAR(60) NOT NULL,
    team_b      VARCHAR(60) NOT NULL,
    overs_limit INT         NOT NULL DEFAULT 20,
    status      VARCHAR(12) NOT NULL DEFAULT 'LIVE',
    last_seq    BIGINT      NOT NULL DEFAULT 0,   -- last assigned ball sequence number
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_matches_status CHECK (status IN ('UPCOMING', 'LIVE', 'COMPLETED'))
);

-- One row per delivery (legal or not). seq is gapless and strictly increasing per match.
CREATE TABLE balls (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    match_id      VARCHAR(40) NOT NULL REFERENCES matches (id),
    seq           BIGINT      NOT NULL,
    innings       INT         NOT NULL DEFAULT 1,
    over_no       INT         NOT NULL,           -- 0-based over index
    ball_in_over  INT         NOT NULL,           -- 1-based count of LEGAL balls bowled in the over after this delivery (0 for a wide/no-ball before any legal ball)
    legal         BOOLEAN     NOT NULL,           -- false for wide / no-ball
    batter        VARCHAR(60) NOT NULL,
    bowler        VARCHAR(60) NOT NULL,
    runs_bat      INT         NOT NULL DEFAULT 0,
    extra_type    VARCHAR(10),                    -- WIDE, NO_BALL, BYE, LEG_BYE or NULL
    extra_runs    INT         NOT NULL DEFAULT 0,
    wicket        BOOLEAN     NOT NULL DEFAULT FALSE,
    wicket_kind   VARCHAR(20),
    commentary    VARCHAR(1000),
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_balls_match_seq UNIQUE (match_id, seq),
    CONSTRAINT ck_balls_runs      CHECK (runs_bat >= 0 AND extra_runs >= 0),
    CONSTRAINT ck_balls_extra     CHECK (extra_type IS NULL OR extra_type IN ('WIDE', 'NO_BALL', 'BYE', 'LEG_BYE'))
);

-- One prediction per fan per over (unique constraint is the authoritative guard).
CREATE TABLE predictions (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    match_id        VARCHAR(40) NOT NULL REFERENCES matches (id),
    user_id         BIGINT      NOT NULL REFERENCES users (id),
    over_no         INT         NOT NULL,
    predicted_runs  INT         NOT NULL,         -- predicted total runs conceded in that over
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    scored          BOOLEAN     NOT NULL DEFAULT FALSE,
    points          INT         NOT NULL DEFAULT 0,
    scored_at       TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_prediction_per_over UNIQUE (match_id, user_id, over_no),
    CONSTRAINT ck_prediction_runs CHECK (predicted_runs >= 0)
);
CREATE INDEX ix_predictions_match_over ON predictions (match_id, over_no);

CREATE TABLE chat_messages (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    match_id          VARCHAR(40) NOT NULL REFERENCES matches (id),
    user_id           BIGINT      NOT NULL REFERENCES users (id),
    body              VARCHAR(500) NOT NULL,
    moderation_status VARCHAR(10) NOT NULL,       -- ALLOWED or BLOCKED
    moderation_reason VARCHAR(255),
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_chat_status CHECK (moderation_status IN ('ALLOWED', 'BLOCKED'))
);
CREATE INDEX ix_chat_match_time ON chat_messages (match_id, created_at);

INSERT INTO matches (id, team_a, team_b, overs_limit, status)
VALUES ('demo', 'Mumbai Mavericks', 'Chennai Challengers', 20, 'LIVE');
