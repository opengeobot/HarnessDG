-- HarnessDG V3.0 Phase 2: Workspace-isolated CAS Pool, Parquet Materialization Metadata,
-- Quality Report Upgrade & WARNING-Only Quality Waivers.
-- Strictly additive: keeps raw/, legacy/, and data_row intact for reversible rollout.

-- 1. Workspace-isolated Content-Addressed Storage (CAS) object pool
CREATE TABLE cas_object (
    workspace_id       bigint      NOT NULL REFERENCES workspace,
    sha256             char(64)    NOT NULL,
    bytes              bigint      NOT NULL CHECK (bytes >= 0),
    storage_key        text        NOT NULL,
    chunk_digests_json jsonb       NOT NULL DEFAULT '[]'::jsonb,
    chunk_size_bytes   int         NOT NULL DEFAULT 8388608 CHECK (chunk_size_bytes > 0),
    ref_count          bigint      NOT NULL DEFAULT 0 CHECK (ref_count >= 0),
    state              varchar(16) NOT NULL DEFAULT 'ACTIVE'
        CHECK (state IN ('WRITING','ACTIVE','DELETING','QUARANTINED')),
    quarantine_key     text        NOT NULL DEFAULT '',
    unreferenced_since timestamptz,
    corrupt            boolean     NOT NULL DEFAULT false,
    last_scrubbed_at   timestamptz,
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, sha256)
);
CREATE INDEX cas_object_gc_idx ON cas_object(unreferenced_since) WHERE ref_count = 0 AND state = 'ACTIVE';
CREATE INDEX cas_object_scrub_idx ON cas_object(last_scrubbed_at ASC NULLS FIRST);

-- 2. Extend asset with CAS FK (composite workspace+sha256), Parquet pointer & column stats
ALTER TABLE asset ADD COLUMN cas_sha256 char(64);
ALTER TABLE asset ADD CONSTRAINT asset_cas_sha_match
    CHECK (cas_sha256 IS NULL OR cas_sha256 = sha256);
ALTER TABLE asset ADD CONSTRAINT asset_cas_object_fk
    FOREIGN KEY (workspace_id, cas_sha256) REFERENCES cas_object(workspace_id, sha256);

ALTER TABLE asset ADD COLUMN parquet_key text NOT NULL DEFAULT '';
ALTER TABLE asset ADD COLUMN col_stats_json jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE asset ADD COLUMN storage_format varchar(20) NOT NULL DEFAULT 'PG_ROWS'
    CHECK (storage_format IN ('RAW_ONLY','PG_ROWS','PARQUET_DUAL','PARQUET_ONLY'));
ALTER TABLE asset ADD COLUMN sidecar_parquet_key text NOT NULL DEFAULT '';
CREATE INDEX asset_ws_cas_idx ON asset(workspace_id, cas_sha256) WHERE cas_sha256 IS NOT NULL;

UPDATE asset SET storage_format = 'RAW_ONLY' WHERE row_count = 0 AND storage_format = 'PG_ROWS';

-- 3. Activate & upgrade existing quality_report table
ALTER TABLE quality_report ADD COLUMN report_digest char(64) NOT NULL DEFAULT '';
ALTER TABLE quality_report ADD COLUMN rule_version varchar(32) NOT NULL DEFAULT 'v3.0';
ALTER TABLE quality_report ADD COLUMN manifest_digest char(64) NOT NULL DEFAULT '';
ALTER TABLE quality_report ADD COLUMN overall_score numeric(5,2);
ALTER TABLE quality_report ADD COLUMN gate_status varchar(24) NOT NULL DEFAULT 'PASSED'
    CHECK (gate_status IN ('PASSED','WARNING','WAIVED','BLOCKED'));
ALTER TABLE quality_report ADD COLUMN drift_summary jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE quality_report ADD COLUMN leak_summary jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE quality_report ADD COLUMN is_frozen boolean NOT NULL DEFAULT false;

-- 4. Quality waivers (ERROR is strictly non-waivable per PRD §36.3)
CREATE TABLE quality_waiver (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    revision_id bigint       NOT NULL REFERENCES revision ON DELETE CASCADE,
    generation  bigint       NOT NULL,
    rule_code   varchar(64)  NOT NULL,
    scope_key   varchar(256) NOT NULL DEFAULT '*',
    severity    varchar(16)  NOT NULL DEFAULT 'WARNING' CHECK (severity = 'WARNING'),
    reason      text         NOT NULL,
    approved_by bigint       NOT NULL REFERENCES app_user,
    expires_at  timestamptz,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (revision_id, generation, rule_code, scope_key)
);
CREATE INDEX quality_waiver_rev_idx ON quality_waiver(revision_id, generation);
