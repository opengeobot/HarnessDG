-- HarnessDG V3.0 Phase 1: Strictly Additive Compatibility Foundation
-- Zero destructive changes to V1-V5 tables, indexes, or views.

-- 1. Persistent lightweight background job queue with fencing lease_epoch
CREATE TABLE bg_job (
    id                uuid        PRIMARY KEY,
    workspace_id      bigint      NOT NULL REFERENCES workspace,
    dataset_id        bigint      REFERENCES dataset,
    revision_id       bigint      REFERENCES revision,
    job_type          varchar(32) NOT NULL
        CHECK (job_type IN ('INGEST','ETL','MERGE','QUALITY','SCRUB','MIGRATION','MATERIALIZE','EMBEDDING')),
    business_ref_type varchar(48) NOT NULL DEFAULT '',
    business_ref_id   varchar(128) NOT NULL DEFAULT '',
    idempotency_key   varchar(128),
    priority          int         NOT NULL DEFAULT 100,
    state             varchar(24) NOT NULL DEFAULT 'QUEUED'
        CHECK (state IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELLED')),
    payload_json      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    progress_json     jsonb       NOT NULL DEFAULT '{}'::jsonb,
    result_json       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    error_code        varchar(64) NOT NULL DEFAULT '',
    error_message     text        NOT NULL DEFAULT '',
    attempts          int         NOT NULL DEFAULT 0,
    max_attempts      int         NOT NULL DEFAULT 3,
    lease_owner       text,
    lease_epoch       bigint      NOT NULL DEFAULT 0,
    lease_until       timestamptz,
    cancel_requested  boolean     NOT NULL DEFAULT false,
    run_after         timestamptz NOT NULL DEFAULT now(),
    actor_user_id     bigint      REFERENCES app_user,
    actor_token_id    bigint,
    actor_label       text        NOT NULL DEFAULT '',
    started_at        timestamptz,
    finished_at       timestamptz,
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX bg_job_idem_idx
    ON bg_job(workspace_id, job_type, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX bg_job_dequeue_idx
    ON bg_job(job_type, priority DESC, created_at ASC)
    WHERE state = 'QUEUED';
CREATE INDEX bg_job_lease_idx
    ON bg_job(lease_until)
    WHERE state = 'RUNNING';
CREATE INDEX bg_job_ws_idx
    ON bg_job(workspace_id, created_at DESC);

-- 2. Materialized row set table (decouples immutable raw assets from Parquet/PG parsed representations)
CREATE TABLE materialized_row_set (
    id                   bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id         bigint      NOT NULL REFERENCES workspace,
    asset_id             uuid        REFERENCES asset,
    cas_sha256           char(64)    NOT NULL,
    parser_version       varchar(32) NOT NULL DEFAULT 'v3.0',
    encoding             varchar(32) NOT NULL DEFAULT 'utf-8',
    parse_options_digest char(64)    NOT NULL DEFAULT '',
    spec_digest          char(64)    NOT NULL DEFAULT '',
    storage_format       varchar(20) NOT NULL CHECK (storage_format IN ('PG_ROWS','PARQUET')),
    parquet_key          text        NOT NULL DEFAULT '',
    parquet_sha256       char(64)    NOT NULL DEFAULT '',
    parquet_bytes        bigint      NOT NULL DEFAULT 0,
    row_count            bigint      NOT NULL DEFAULT 0,
    missing_rows         bigint      NOT NULL DEFAULT 0,
    duplicate_rows       bigint      NOT NULL DEFAULT 0,
    col_stats_json       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    state                varchar(20) NOT NULL DEFAULT 'BUILDING' CHECK (state IN ('BUILDING','READY','FAILED')),
    error_message        text        NOT NULL DEFAULT '',
    verified_at          timestamptz,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, cas_sha256, parser_version, encoding, parse_options_digest, spec_digest)
);
CREATE INDEX mat_rowset_asset_idx ON materialized_row_set(asset_id) WHERE asset_id IS NOT NULL;
CREATE INDEX mat_rowset_ws_state_idx ON materialized_row_set(workspace_id, state);

-- 3. Migration ledger (tracks V1 legacy/ and V2 raw/ backfill & reconciliation reversibly)
CREATE TABLE migration_ledger (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id    bigint      NOT NULL REFERENCES workspace,
    asset_id        uuid        REFERENCES asset,
    source_kind     varchar(24) NOT NULL CHECK (source_kind IN ('V1_LEGACY','V2_RAW','PG_ROWSET')),
    source_key      text        NOT NULL,
    target_key      text        NOT NULL DEFAULT '',
    source_sha256   char(64)    NOT NULL DEFAULT '',
    source_bytes    bigint      NOT NULL DEFAULT 0,
    state           varchar(24) NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING','RUNNING','VERIFIED','FAILED','ROLLED_BACK')),
    reconcile_json  jsonb       NOT NULL DEFAULT '{}'::jsonb,
    error_message   text        NOT NULL DEFAULT '',
    attempts        int         NOT NULL DEFAULT 0,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, source_kind, source_key)
);
CREATE INDEX mig_ledger_ws_state_idx ON migration_ledger(workspace_id, state);

-- 4. Additive multi-actor & lease_epoch columns on upload_task
ALTER TABLE upload_task ADD COLUMN lease_epoch bigint NOT NULL DEFAULT 0;
ALTER TABLE upload_task ADD COLUMN actor_label text NOT NULL DEFAULT '';
ALTER TABLE upload_task ADD COLUMN actor_token_id bigint;
ALTER TABLE upload_task ADD COLUMN delegator_user_id bigint REFERENCES app_user;
