-- What leasing units to several nodes needs, and the audit of finished units (R15).

CREATE INDEX work_units_claimable ON work_units (job_id, unit_id) WHERE state <> 'done';

ALTER TABLE work_units ADD CONSTRAINT work_units_progress
    CHECK (start_idx <= done_upto AND done_upto <= end_idx);

CREATE TABLE unit_audits (
    unit_id         bigint PRIMARY KEY,
    processed       bigint,
    rejected        bigint,
    range_size      bigint,
    checkpoint_size bigint,
    root_ok         boolean,
    digest          bytea,
    audited_at      timestamptz DEFAULT now()
);
