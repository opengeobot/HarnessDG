-- HarnessDG V2.0 platform migration (preserving all V1 data safely)

-- 1. Identity, Workspace, RBAC, Sessions & OAuth2 PKCE
CREATE TABLE app_user (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username varchar(64) UNIQUE NOT NULL,
    display_name varchar(100) NOT NULL,
    password_hash text,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','ACTIVE','LOCKED','DISABLED')),
    is_platform_admin boolean NOT NULL DEFAULT false,
    is_legacy boolean NOT NULL DEFAULT false,
    failed_attempts int NOT NULL DEFAULT 0,
    locked_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE workspace (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code varchar(64) UNIQUE NOT NULL,
    name varchar(100) NOT NULL,
    description text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO workspace(code, name, description)
VALUES ('default', '默认工作区', '从 V1 迁移的默认工作区');

CREATE TABLE workspace_member (
    workspace_id bigint NOT NULL REFERENCES workspace,
    user_id bigint NOT NULL REFERENCES app_user,
    role text NOT NULL CHECK (role IN ('dict_admin','editor','reviewer','reader')),
    granted_by bigint REFERENCES app_user,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, user_id, role)
);
CREATE INDEX workspace_member_user_idx ON workspace_member(user_id);

CREATE TABLE user_session (
    id uuid PRIMARY KEY,
    token_hash char(64) UNIQUE NOT NULL,
    csrf_token varchar(64) NOT NULL,
    user_id bigint NOT NULL REFERENCES app_user,
    user_agent text NOT NULL DEFAULT '',
    revoked boolean NOT NULL DEFAULT false,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX user_session_user_idx ON user_session(user_id) WHERE NOT revoked;

CREATE TABLE user_token (
    id uuid PRIMARY KEY,
    token_hash char(64) UNIQUE NOT NULL,
    user_id bigint NOT NULL REFERENCES app_user,
    purpose text NOT NULL CHECK (purpose IN ('INVITE','RESET')),
    used_at timestamptz,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX user_token_user_idx ON user_token(user_id, purpose) WHERE used_at IS NULL;

CREATE TABLE oauth_auth_code (
    code_hash char(64) PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES app_user,
    workspace_id bigint NOT NULL REFERENCES workspace,
    client_id varchar(100) NOT NULL,
    redirect_uri text NOT NULL,
    code_challenge varchar(128) NOT NULL,
    code_challenge_method varchar(16) NOT NULL CHECK (code_challenge_method = 'S256'),
    scope text NOT NULL DEFAULT '',
    used_at timestamptz,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE oauth_token (
    id uuid PRIMARY KEY,
    family_id uuid NOT NULL,
    user_id bigint NOT NULL REFERENCES app_user,
    workspace_id bigint NOT NULL REFERENCES workspace,
    access_hash char(64) UNIQUE NOT NULL,
    refresh_hash char(64) UNIQUE NOT NULL,
    scope text NOT NULL DEFAULT '',
    revoked boolean NOT NULL DEFAULT false,
    access_expires_at timestamptz NOT NULL,
    refresh_expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX oauth_token_user_idx ON oauth_token(user_id) WHERE NOT revoked;
CREATE INDEX oauth_token_family_idx ON oauth_token(family_id);

-- 2. Data Dictionary, Field Definitions & Dataset Schemas
CREATE TABLE dictionary (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint NOT NULL REFERENCES workspace,
    code varchar(64) NOT NULL,
    name varchar(100) NOT NULL,
    category varchar(64) NOT NULL DEFAULT '业务',
    description text NOT NULL DEFAULT '',
    structure text NOT NULL DEFAULT 'FLAT' CHECK (structure IN ('FLAT','TREE')),
    owner_id bigint REFERENCES app_user,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, code)
);

CREATE TABLE dict_version (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dictionary_id bigint NOT NULL REFERENCES dictionary,
    version int NOT NULL CHECK (version > 0),
    state text NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT','PUBLISHED')),
    note text NOT NULL DEFAULT '',
    published_by bigint REFERENCES app_user,
    published_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (dictionary_id, version)
);
CREATE UNIQUE INDEX single_dict_draft ON dict_version(dictionary_id) WHERE state = 'DRAFT';

CREATE TABLE dict_item (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dict_version_id bigint NOT NULL REFERENCES dict_version ON DELETE CASCADE,
    code varchar(64) NOT NULL,
    label varchar(100) NOT NULL,
    aliases text NOT NULL DEFAULT '',
    parent_code varchar(64) NOT NULL DEFAULT '',
    sort_order int NOT NULL DEFAULT 0,
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISABLED')),
    description text NOT NULL DEFAULT '',
    UNIQUE (dict_version_id, code)
);
CREATE INDEX dict_item_version_idx ON dict_item(dict_version_id, sort_order, code);

CREATE TABLE field_def (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint NOT NULL REFERENCES workspace,
    code varchar(64) NOT NULL,
    name varchar(100) NOT NULL,
    data_type text NOT NULL CHECK (data_type IN ('string','integer','decimal','boolean','path','json')),
    precision_scale varchar(20) NOT NULL DEFAULT '',
    unit varchar(32) NOT NULL DEFAULT '',
    required boolean NOT NULL DEFAULT false,
    min_value numeric,
    max_value numeric,
    dictionary_id bigint REFERENCES dictionary,
    description text NOT NULL DEFAULT '',
    example text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, code)
);

CREATE TABLE dataset_schema (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint NOT NULL REFERENCES workspace,
    code varchar(64) NOT NULL,
    name varchar(100) NOT NULL,
    description text NOT NULL DEFAULT '',
    allowed_modalities text NOT NULL DEFAULT '',
    sample_id_field varchar(64) NOT NULL DEFAULT '',
    media_ref_field varchar(64) NOT NULL DEFAULT '',
    allow_duplicate_files boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, code)
);

CREATE TABLE schema_version (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    schema_id bigint NOT NULL REFERENCES dataset_schema,
    version int NOT NULL CHECK (version > 0),
    state text NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT','PUBLISHED')),
    spec_digest char(64) NOT NULL DEFAULT '',
    rules_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    UNIQUE (schema_id, version)
);
CREATE UNIQUE INDEX single_schema_draft ON schema_version(schema_id) WHERE state = 'DRAFT';

CREATE TABLE schema_field (
    schema_version_id bigint NOT NULL REFERENCES schema_version ON DELETE CASCADE,
    field_id bigint NOT NULL REFERENCES field_def,
    dict_version_id bigint REFERENCES dict_version,
    required boolean NOT NULL DEFAULT false,
    unique_in_subset boolean NOT NULL DEFAULT false,
    sort_order int NOT NULL DEFAULT 0,
    PRIMARY KEY (schema_version_id, field_id)
);

-- 3. Extend V1 dataset, revision, asset, data_row
ALTER TABLE dataset ADD COLUMN workspace_id bigint REFERENCES workspace;
ALTER TABLE dataset ADD COLUMN owner_id bigint REFERENCES app_user;
ALTER TABLE dataset ADD COLUMN default_revision_id bigint;
UPDATE dataset SET workspace_id = (SELECT id FROM workspace WHERE code = 'default');
ALTER TABLE dataset ALTER COLUMN workspace_id SET NOT NULL;
ALTER TABLE dataset DROP CONSTRAINT IF EXISTS dataset_slug_key;
ALTER TABLE dataset ADD CONSTRAINT dataset_workspace_slug_key UNIQUE (workspace_id, slug);

-- Migrate legacy owner names as disabled legacy accounts (never usable for login)
INSERT INTO app_user(username, display_name, status, is_legacy)
SELECT DISTINCT 'legacy_' || lower(regexp_replace(owner_name, '[^A-Za-z0-9_-]', '_', 'g')),
       owner_name || '（历史账号）', 'DISABLED', true
FROM dataset
WHERE owner_name IS NOT NULL AND owner_name <> ''
ON CONFLICT (username) DO NOTHING;

UPDATE dataset d SET owner_id = u.id
FROM app_user u
WHERE u.username = 'legacy_' || lower(regexp_replace(d.owner_name, '[^A-Za-z0-9_-]', '_', 'g'))
  AND d.owner_id IS NULL;

ALTER TABLE revision DROP CONSTRAINT IF EXISTS revision_state_check;
ALTER TABLE revision ADD CONSTRAINT revision_state_check
    CHECK (state IN ('DRAFT','REVIEW','PUBLISHED','WITHDRAWN'));
DROP INDEX IF EXISTS single_working_version;
CREATE UNIQUE INDEX single_working_version ON revision(dataset_id) WHERE state IN ('DRAFT','REVIEW');

ALTER TABLE revision ADD COLUMN parent_revision_id bigint REFERENCES revision;
ALTER TABLE revision ADD COLUMN generation bigint NOT NULL DEFAULT 1;
ALTER TABLE revision ADD COLUMN schema_version_id bigint REFERENCES schema_version;
ALTER TABLE revision ADD COLUMN spec_snapshot jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE revision ADD COLUMN spec_digest char(64) NOT NULL DEFAULT '';
ALTER TABLE revision ADD COLUMN manifest_digest char(64) NOT NULL DEFAULT '';
ALTER TABLE revision ADD COLUMN created_by bigint REFERENCES app_user;
ALTER TABLE revision ADD COLUMN submitted_by bigint REFERENCES app_user;
ALTER TABLE revision ADD COLUMN published_by bigint REFERENCES app_user;
ALTER TABLE revision ADD COLUMN published_at timestamptz;
ALTER TABLE revision ADD COLUMN withdrawn_by bigint REFERENCES app_user;
ALTER TABLE revision ADD COLUMN withdrawn_at timestamptz;
ALTER TABLE revision ADD COLUMN withdraw_reason text NOT NULL DEFAULT '';
ALTER TABLE revision ADD COLUMN change_summary text NOT NULL DEFAULT '';
ALTER TABLE revision ADD COLUMN rollback_from_revision_id bigint REFERENCES revision;

UPDATE revision r SET created_by = d.owner_id FROM dataset d WHERE d.id = r.dataset_id AND r.created_by IS NULL;
UPDATE revision r SET published_at = r.updated_at WHERE r.state = 'PUBLISHED' AND r.published_at IS NULL;

UPDATE dataset d SET default_revision_id = latest.id
FROM (
    SELECT DISTINCT ON (dataset_id) id, dataset_id
    FROM revision WHERE state = 'PUBLISHED'
    ORDER BY dataset_id, number DESC
) latest
WHERE d.id = latest.dataset_id AND d.default_revision_id IS NULL;

ALTER TABLE dataset ADD CONSTRAINT dataset_default_revision_fkey
    FOREIGN KEY (default_revision_id) REFERENCES revision(id);

CREATE TABLE revision_contributor (
    revision_id bigint NOT NULL REFERENCES revision,
    user_id bigint NOT NULL REFERENCES app_user,
    action text NOT NULL,
    happened_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (revision_id, user_id, action)
);

ALTER TABLE asset ADD COLUMN workspace_id bigint REFERENCES workspace;
ALTER TABLE asset ADD COLUMN storage_key text NOT NULL DEFAULT '';
ALTER TABLE asset ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb;
UPDATE asset SET workspace_id = (SELECT id FROM workspace WHERE code = 'default'),
                 storage_key = 'legacy/' || left(id::text, 2) || '/' || id::text
WHERE workspace_id IS NULL;
ALTER TABLE asset ALTER COLUMN workspace_id SET NOT NULL;

CREATE TABLE row_set (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    asset_id uuid NOT NULL REFERENCES asset,
    rule_digest char(64) NOT NULL DEFAULT '',
    row_count int NOT NULL,
    missing_rows int NOT NULL,
    duplicate_rows int NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (asset_id, rule_digest)
);

INSERT INTO row_set(asset_id, rule_digest, row_count, missing_rows, duplicate_rows)
SELECT id, '', row_count, missing_rows, duplicate_rows FROM asset WHERE row_count > 0;

ALTER TABLE data_row ADD COLUMN row_set_id bigint REFERENCES row_set;
UPDATE data_row dr SET row_set_id = rs.id FROM row_set rs WHERE rs.asset_id = dr.asset_id AND rs.rule_digest = '';
CREATE INDEX data_row_rowset_idx ON data_row(row_set_id, ordinal);

-- 4. Transfer, Batch & Data Lake tables
CREATE TABLE upload_task (
    id uuid PRIMARY KEY,
    code varchar(32) UNIQUE NOT NULL,
    workspace_id bigint NOT NULL REFERENCES workspace,
    dataset_id bigint NOT NULL REFERENCES dataset,
    revision_id bigint NOT NULL REFERENCES revision,
    created_by bigint NOT NULL REFERENCES app_user,
    client_type text NOT NULL DEFAULT 'WEB' CHECK (client_type IN ('WEB','SDK')),
    mode text NOT NULL DEFAULT 'append' CHECK (mode IN ('append','replace','mixed')),
    strategy text NOT NULL DEFAULT 'auto' CHECK (strategy IN ('auto','pack','direct')),
    state text NOT NULL DEFAULT 'PREFLIGHT' CHECK (state IN (
        'PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','PAUSED','UPLOADED',
        'VERIFYING','INGESTING','INGESTED','FAILED','CONFLICT','CANCELLED','EXPIRED'
    )),
    expected_generation bigint NOT NULL,
    spec_digest char(64) NOT NULL DEFAULT '',
    manifest_digest char(64) NOT NULL DEFAULT '',
    idempotency_key varchar(128),
    payload_hash char(64) NOT NULL DEFAULT '',
    total_files int NOT NULL DEFAULT 0,
    total_bytes bigint NOT NULL DEFAULT 0,
    confirmed_bytes bigint NOT NULL DEFAULT 0,
    policy_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    note text NOT NULL DEFAULT '',
    error_code text NOT NULL DEFAULT '',
    error_message text NOT NULL DEFAULT '',
    lease_owner text,
    lease_until timestamptz,
    retry_count int NOT NULL DEFAULT 0,
    expires_at timestamptz NOT NULL,
    last_activity_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX upload_task_idem_idx ON upload_task(workspace_id, created_by, revision_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX upload_task_user_idx ON upload_task(workspace_id, created_by, created_at DESC);
CREATE INDEX upload_task_rev_idx ON upload_task(revision_id)
    WHERE state IN ('TRANSFERRING','PAUSED','UPLOADED','VERIFYING','INGESTING');

CREATE TABLE ingest_batch (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code varchar(32) UNIQUE NOT NULL,
    workspace_id bigint NOT NULL REFERENCES workspace,
    dataset_id bigint NOT NULL REFERENCES dataset,
    revision_id bigint NOT NULL REFERENCES revision,
    task_id uuid UNIQUE REFERENCES upload_task,
    actor_id bigint REFERENCES app_user,
    source_label text NOT NULL DEFAULT '',
    parent_revision_id bigint REFERENCES revision,
    new_generation bigint NOT NULL,
    file_count int NOT NULL,
    row_count bigint NOT NULL,
    sample_count bigint NOT NULL DEFAULT 0,
    total_bytes bigint NOT NULL,
    manifest_digest char(64) NOT NULL,
    spec_digest char(64) NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE manifest_entry (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    revision_id bigint NOT NULL REFERENCES revision,
    asset_id uuid NOT NULL REFERENCES asset,
    subset varchar(64) NOT NULL DEFAULT 'default',
    split text NOT NULL CHECK (split IN ('train','validation','test','other')),
    path varchar(512) NOT NULL,
    modality text NOT NULL,
    sample_id varchar(128) NOT NULL DEFAULT '',
    batch_id bigint REFERENCES ingest_batch,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (revision_id, subset, split, path)
);
CREATE INDEX manifest_entry_rev_idx ON manifest_entry(revision_id);
CREATE INDEX manifest_entry_asset_idx ON manifest_entry(asset_id);
CREATE INDEX manifest_entry_sample_idx ON manifest_entry(revision_id, subset, sample_id) WHERE sample_id <> '';

INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality)
SELECT rf.revision_id, rf.asset_id, rf.subset, rf.split, rf.filename, a.kind
FROM revision_file rf JOIN asset a ON a.id = rf.asset_id
ON CONFLICT DO NOTHING;

CREATE TABLE sample_link (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    revision_id bigint NOT NULL REFERENCES revision,
    subset varchar(64) NOT NULL DEFAULT 'default',
    split text NOT NULL,
    sample_id varchar(128) NOT NULL,
    source_entry_id bigint NOT NULL REFERENCES manifest_entry ON DELETE CASCADE,
    target_entry_id bigint NOT NULL REFERENCES manifest_entry ON DELETE CASCADE,
    relation varchar(64) NOT NULL DEFAULT 'media',
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (revision_id, subset, split, sample_id, source_entry_id, target_entry_id)
);

CREATE TABLE quality_report (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    revision_id bigint NOT NULL REFERENCES revision,
    generation bigint NOT NULL,
    spec_digest char(64) NOT NULL DEFAULT '',
    blockers jsonb NOT NULL DEFAULT '[]'::jsonb,
    warnings jsonb NOT NULL DEFAULT '[]'::jsonb,
    stats jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX quality_report_rev_idx ON quality_report(revision_id, id DESC);

CREATE TABLE transfer_object (
    id uuid PRIMARY KEY,
    task_id uuid NOT NULL REFERENCES upload_task ON DELETE CASCADE,
    object_index int NOT NULL,
    kind text NOT NULL CHECK (kind IN ('FILE','PACK')),
    display_name varchar(255) NOT NULL,
    total_bytes bigint NOT NULL CHECK (total_bytes > 0),
    sha256 char(64) NOT NULL,
    part_size int NOT NULL CHECK (part_size > 0),
    part_count int NOT NULL CHECK (part_count > 0),
    confirmed_bytes bigint NOT NULL DEFAULT 0,
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','UPLOADING','COMPLETE','VERIFIED','FAILED')),
    asset_id uuid REFERENCES asset,
    error_message text NOT NULL DEFAULT '',
    UNIQUE (task_id, object_index)
);

CREATE TABLE transfer_part (
    object_id uuid NOT NULL REFERENCES transfer_object ON DELETE CASCADE,
    part_number int NOT NULL CHECK (part_number > 0),
    offset_start bigint NOT NULL CHECK (offset_start >= 0),
    length int NOT NULL CHECK (length > 0),
    sha256 char(64) NOT NULL,
    confirmed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (object_id, part_number)
);

CREATE TABLE pack_member (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id uuid NOT NULL REFERENCES upload_task ON DELETE CASCADE,
    object_id uuid REFERENCES transfer_object ON DELETE CASCADE,
    member_index int NOT NULL DEFAULT 0,
    subset varchar(64) NOT NULL DEFAULT 'default',
    split text NOT NULL CHECK (split IN ('train','validation','test','other')),
    path varchar(512) NOT NULL,
    bytes bigint NOT NULL CHECK (bytes > 0),
    sha256 char(64) NOT NULL,
    modality varchar(32) NOT NULL DEFAULT 'binary',
    sample_id varchar(128) NOT NULL DEFAULT '',
    operation text NOT NULL DEFAULT 'add' CHECK (operation IN ('add','replace','skip')),
    expected_old_sha256 char(64),
    verified_asset_id uuid REFERENCES asset,
    UNIQUE (task_id, subset, split, path)
);

CREATE TABLE transfer_error (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id uuid NOT NULL REFERENCES upload_task ON DELETE CASCADE,
    stage text NOT NULL,
    object_id uuid,
    path varchar(512) NOT NULL DEFAULT '',
    line_num int,
    field_name varchar(100) NOT NULL DEFAULT '',
    part_num int,
    code text NOT NULL,
    message text NOT NULL,
    retryable boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX transfer_error_task_idx ON transfer_error(task_id, id);

CREATE TABLE idempotency_record (
    scope_key varchar(255) PRIMARY KEY,
    payload_hash char(64) NOT NULL,
    response_status int NOT NULL,
    response_body jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- 5. Extend audit_event
ALTER TABLE audit_event ALTER COLUMN dataset_id DROP NOT NULL;
ALTER TABLE audit_event ADD COLUMN workspace_id bigint REFERENCES workspace;
ALTER TABLE audit_event ADD COLUMN actor_id bigint REFERENCES app_user;
ALTER TABLE audit_event ADD COLUMN client_type text NOT NULL DEFAULT 'WEB';
ALTER TABLE audit_event ADD COLUMN resource_type text NOT NULL DEFAULT 'dataset';
ALTER TABLE audit_event ADD COLUMN resource_id text NOT NULL DEFAULT '';
ALTER TABLE audit_event ADD COLUMN task_id uuid;
ALTER TABLE audit_event ADD COLUMN outcome text NOT NULL DEFAULT 'SUCCESS';
ALTER TABLE audit_event ADD COLUMN request_id varchar(64) NOT NULL DEFAULT '';
ALTER TABLE audit_event ADD COLUMN meta jsonb NOT NULL DEFAULT '{}'::jsonb;

UPDATE audit_event ae SET workspace_id = d.workspace_id, resource_id = d.id::text
FROM dataset d WHERE d.id = ae.dataset_id AND ae.workspace_id IS NULL;

CREATE INDEX audit_ws_idx ON audit_event(workspace_id, id DESC);
CREATE INDEX audit_actor_idx ON audit_event(actor_id, id DESC);

-- 6. Rebuild catalog view over manifest_entry
DROP VIEW IF EXISTS catalog;
CREATE VIEW catalog AS
SELECT d.workspace_id, d.slug, d.owner_name, d.owner_id, d.archived, d.default_revision_id,
       r.*,
       stats.files, stats.bytes, stats.rows, stats.missing_rows, stats.duplicate_rows, stats.samples
FROM dataset d
JOIN revision r ON d.id = r.dataset_id
CROSS JOIN LATERAL (
    SELECT count(*) AS files,
           coalesce(sum(a.bytes), 0) AS bytes,
           coalesce(sum(a.row_count), 0) AS rows,
           coalesce(sum(a.missing_rows), 0) AS missing_rows,
           coalesce(sum(a.duplicate_rows), 0) AS duplicate_rows,
           count(DISTINCT nullif(m.sample_id, '')) AS samples
    FROM manifest_entry m
    JOIN asset a ON a.id = m.asset_id
    WHERE m.revision_id = r.id
) stats;
