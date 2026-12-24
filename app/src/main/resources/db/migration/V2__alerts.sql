-- Alerts and rejected entries. Both are written in the transaction that moves
-- work_units.done_upto over their entries (R15).

CREATE TABLE alerts (
    alert_id     bigserial PRIMARY KEY,
    job_id       bigint,
    detector     smallint NOT NULL DEFAULT 0,
    leaf_hash    bytea,
    log_id       smallint,
    entry_idx    bigint,
    ct_time      timestamptz,
    ct_day       date,
    name         text,
    skeleton     text NULL,
    registrable  text,
    brand_id     int,
    match_type   smallint,
    span_start   smallint,
    span_end     smallint,
    score        real,
    epoch        bigint,
    committed_by text,
    created_at   timestamptz DEFAULT now(),
    UNIQUE (job_id, detector, leaf_hash, brand_id)
);

CREATE INDEX alerts_ranking_idx ON alerts (job_id, detector, ct_day, score DESC, alert_id);
CREATE INDEX alerts_registrable_idx ON alerts (registrable);

COMMENT ON COLUMN alerts.skeleton IS 'what the name looks like; NULL when equal to name';
COMMENT ON COLUMN alerts.span_start IS 'offset into coalesce(skeleton, name), from 0';
COMMENT ON COLUMN alerts.span_end IS 'exclusive offset into coalesce(skeleton, name)';
COMMENT ON COLUMN alerts.match_type IS '1 EXACT, 2 TYPO, 3 APPROX';
COMMENT ON COLUMN alerts.ct_time IS 'NULL when the log gave a time outside 1970 to 9999';
COMMENT ON COLUMN alerts.score IS 'NULL until alerts are scored';

CREATE TABLE rejected_entries (
    job_id     bigint,
    log_id     smallint,
    entry_idx  bigint,
    reason     smallint,
    detail     text,
    created_at timestamptz DEFAULT now(),
    PRIMARY KEY (job_id, log_id, entry_idx)
);

COMMENT ON COLUMN rejected_entries.reason IS
    '1 TRUNCATED, 2 BAD_ENTRY_TYPE, 3 OVERSIZED, 4 BAD_LENGTH, 5 BAD_CERTIFICATE, 6 BAD_DER, 7 TOO_MANY_NAMES';
