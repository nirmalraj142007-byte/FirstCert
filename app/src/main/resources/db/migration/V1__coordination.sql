-- Logs, watchlists, jobs and the work units that nodes lease (R19).
-- Index ranges are [start_idx, end_idx); done_upto is the next entry to process.

CREATE TABLE logs (
    log_id         smallint PRIMARY KEY,
    operator       text,
    name           text,
    monitoring_url text,
    public_key     bytea,
    key_id         bytea UNIQUE,
    temporal_start timestamptz,
    temporal_end   timestamptz
);

CREATE TABLE checkpoints (
    log_id      smallint,
    tree_size   bigint,
    root_hash   bytea,
    signed_note text,
    fetched_at  timestamptz DEFAULT now(),
    PRIMARY KEY (log_id, tree_size)
);

CREATE TABLE watchlists (
    watchlist_sha  bytea PRIMARY KEY,
    tranco_list_id text,
    rules          jsonb,
    brand_count    int,
    created_at     timestamptz DEFAULT now()
);

CREATE TABLE brands (
    watchlist_sha bytea,
    brand_id      int,
    label         text,
    tranco_rank   int,
    tier          int,
    PRIMARY KEY (watchlist_sha, brand_id),
    UNIQUE (watchlist_sha, label)
);

CREATE TABLE jobs (
    job_id         bigserial PRIMARY KEY,
    kind           text CHECK (kind IN ('live', 'replay', 'retrohunt')),
    watchlist_sha  bytea,
    index_sha      bytea,
    git_sha        text,
    env            text CHECK (env IN ('aws', 'local')),
    instance_types text,
    created_at     timestamptz DEFAULT now(),
    finished_at    timestamptz
);

CREATE TABLE work_units (
    unit_id          bigserial PRIMARY KEY,
    job_id           bigint,
    log_id           smallint,
    start_idx        bigint,
    end_idx          bigint,
    done_upto        bigint,
    owner            text,
    lease_epoch      bigint NOT NULL DEFAULT 0,
    lease_expires_at timestamptz,
    state            text CHECK (state IN ('pending', 'leased', 'done', 'inconsistent')),
    updated_at       timestamptz DEFAULT now(),
    UNIQUE (job_id, log_id, start_idx)
);
