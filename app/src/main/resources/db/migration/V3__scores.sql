-- Alerts are scored from here on (R7). Older jobs keep NULL in both places.

ALTER TABLE jobs ADD COLUMN scorer_sha bytea;

COMMENT ON COLUMN jobs.scorer_sha IS
    'SHA-256 of the scorer configuration with its keywords; NULL when the alerts have no score';
COMMENT ON COLUMN alerts.score IS 'NULL only in jobs without scorer_sha';
