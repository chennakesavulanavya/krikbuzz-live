-- Supports per-innings aggregates and per-over lookups (scoring, predictions).
CREATE INDEX ix_balls_match_innings_over ON balls (match_id, innings, over_no);
