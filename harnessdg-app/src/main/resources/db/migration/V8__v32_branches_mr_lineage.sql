-- HarnessDG V3.0 Phase 3: Multi-Branch Git Model, Immutable Tags, Revision DAG Parents,
-- File-Level 3-Way Merge Requests, Multi-Hop Lineage Propagation & Mainline-Scoped Catalog View.
-- Strictly additive: backfills `main` branch for every dataset and tightens branch_id NOT NULL.

-- 1. Composite unique key on revision(dataset_id, id) for same-dataset FKs
ALTER TABLE revision ADD CONSTRAINT revision_dataset_id_uniq UNIQUE (dataset_id, id);

-- 2. Dataset branches (main is default & protected)
CREATE TABLE dataset_branch (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dataset_id        bigint       NOT NULL REFERENCES dataset ON DELETE CASCADE,
    name              varchar(128) NOT NULL,
    head_revision_id  bigint,
    is_default        boolean      NOT NULL DEFAULT false,
    is_protected      boolean      NOT NULL DEFAULT false,
    is_contrib        boolean      NOT NULL DEFAULT false,
    merge_policy_json jsonb        NOT NULL DEFAULT '{}'::jsonb,
    upstream_status   varchar(24)  NOT NULL DEFAULT 'HEALTHY'
        CHECK (upstream_status IN ('HEALTHY','UPSTREAM_STALE','UPSTREAM_WITHDRAWN')),
    created_by        bigint REFERENCES app_user,
    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (dataset_id, name),
    UNIQUE (dataset_id, id),
    FOREIGN KEY (dataset_id, head_revision_id) REFERENCES revision(dataset_id, id)
);
CREATE UNIQUE INDEX dataset_branch_single_default ON dataset_branch(dataset_id) WHERE is_default = true;
CREATE INDEX dataset_branch_ds_idx ON dataset_branch(dataset_id, is_default DESC, name);

-- 3. Immutable dataset tags
CREATE TABLE dataset_tag (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dataset_id bigint       NOT NULL REFERENCES dataset ON DELETE CASCADE,
    name       varchar(128) NOT NULL,
    revision_id bigint      NOT NULL,
    note       text         NOT NULL DEFAULT '',
    deprecated boolean      NOT NULL DEFAULT false,
    created_by bigint REFERENCES app_user,
    created_at timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (dataset_id, name),
    FOREIGN KEY (dataset_id, revision_id) REFERENCES revision(dataset_id, id)
);
CREATE INDEX dataset_tag_rev_idx ON dataset_tag(revision_id);

-- 4. Backfill default protected `main` branch for every existing dataset
INSERT INTO dataset_branch(dataset_id, name, head_revision_id, is_default, is_protected, is_contrib, created_by)
SELECT d.id, 'main', d.default_revision_id, true, true, false, d.owner_id
FROM dataset d
ON CONFLICT (dataset_id, name) DO NOTHING;

-- 5. Extend revision with branch ownership & versioned commit digest
ALTER TABLE revision ADD COLUMN branch_id bigint;
ALTER TABLE revision ADD COLUMN commit_digest char(64) NOT NULL DEFAULT '';
ALTER TABLE revision ADD COLUMN commit_digest_version varchar(16) NOT NULL DEFAULT 'v3.0';
ALTER TABLE revision ADD COLUMN parquet_digest char(64) NOT NULL DEFAULT '';

UPDATE revision r
SET branch_id = b.id
FROM dataset_branch b
WHERE b.dataset_id = r.dataset_id AND b.is_default = true AND r.branch_id IS NULL;

UPDATE revision
SET commit_digest = encode(
    sha256((
        'v3.0|' || dataset_id || '|' || number || '|' || coalesce(parent_revision_id, 0)
        || '|' || manifest_digest || '|' || spec_digest || '|' || title
    )::bytea),
    'hex'
)
WHERE btrim(commit_digest) = '';

ALTER TABLE revision ALTER COLUMN branch_id SET NOT NULL;
ALTER TABLE revision ADD CONSTRAINT revision_dataset_branch_fk
    FOREIGN KEY (dataset_id, branch_id) REFERENCES dataset_branch(dataset_id, id);

DROP INDEX IF EXISTS single_working_version;
CREATE UNIQUE INDEX single_working_per_branch ON revision(branch_id) WHERE state IN ('DRAFT','REVIEW');
CREATE INDEX revision_branch_idx ON revision(branch_id, number DESC);

-- 6. Revision DAG parents (ordered, no self-loop)
CREATE TABLE revision_parent (
    revision_id        bigint NOT NULL REFERENCES revision ON DELETE CASCADE,
    parent_revision_id bigint NOT NULL REFERENCES revision ON DELETE RESTRICT,
    ordinal            int    NOT NULL DEFAULT 1 CHECK (ordinal > 0),
    PRIMARY KEY (revision_id, parent_revision_id),
    UNIQUE (revision_id, ordinal),
    CHECK (revision_id <> parent_revision_id)
);
CREATE INDEX revision_parent_parent_idx ON revision_parent(parent_revision_id);

INSERT INTO revision_parent(revision_id, parent_revision_id, ordinal)
SELECT id, parent_revision_id, 1
FROM revision
WHERE parent_revision_id IS NOT NULL AND parent_revision_id <> id
ON CONFLICT DO NOTHING;

-- 7. Merge requests (independent candidate manifest, approval digest & BLOCKED state)
CREATE TABLE merge_request (
    id                        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id              bigint       NOT NULL REFERENCES workspace,
    dataset_id                bigint       NOT NULL REFERENCES dataset ON DELETE CASCADE,
    source_branch_id          bigint       NOT NULL,
    target_branch_id          bigint       NOT NULL,
    source_revision_id        bigint       NOT NULL,
    target_base_rev_id        bigint,
    lca_revision_id           bigint,
    title                     varchar(200) NOT NULL,
    description               text         NOT NULL DEFAULT '',
    state                     varchar(24)  NOT NULL DEFAULT 'OPEN'
        CHECK (state IN ('OPEN','READY','CONFLICT','BLOCKED','CHANGES_REQUESTED','OUTDATED','MERGED','CLOSED')),
    merge_strategy            varchar(32)  NOT NULL DEFAULT 'FILE_THREE_WAY',
    merge_policy_json         jsonb        NOT NULL DEFAULT '{}'::jsonb,
    candidate_manifest_json   jsonb        NOT NULL DEFAULT '[]'::jsonb,
    candidate_digest          char(64)     NOT NULL DEFAULT '',
    diff_summary              jsonb        NOT NULL DEFAULT '{}'::jsonb,
    conflict_summary          jsonb        NOT NULL DEFAULT '[]'::jsonb,
    overrides_json            jsonb        NOT NULL DEFAULT '{}'::jsonb,
    resolution_log            jsonb        NOT NULL DEFAULT '[]'::jsonb,
    quality_report_id         bigint REFERENCES quality_report,
    quality_report_digest     char(64)     NOT NULL DEFAULT '',
    created_by                bigint REFERENCES app_user,
    actor_label               text         NOT NULL DEFAULT '',
    approved_by               bigint REFERENCES app_user,
    approved_at               timestamptz,
    approved_candidate_digest char(64)     NOT NULL DEFAULT '',
    merged_by                 bigint REFERENCES app_user,
    merged_at                 timestamptz,
    merged_revision_id        bigint,
    created_at                timestamptz  NOT NULL DEFAULT now(),
    updated_at                timestamptz  NOT NULL DEFAULT now(),
    FOREIGN KEY (dataset_id, source_branch_id)   REFERENCES dataset_branch(dataset_id, id),
    FOREIGN KEY (dataset_id, target_branch_id)   REFERENCES dataset_branch(dataset_id, id),
    FOREIGN KEY (dataset_id, source_revision_id) REFERENCES revision(dataset_id, id),
    FOREIGN KEY (dataset_id, target_base_rev_id) REFERENCES revision(dataset_id, id),
    FOREIGN KEY (dataset_id, lca_revision_id)    REFERENCES revision(dataset_id, id),
    FOREIGN KEY (dataset_id, merged_revision_id) REFERENCES revision(dataset_id, id)
);
CREATE INDEX mr_dataset_state_idx ON merge_request(dataset_id, state, id DESC);

-- 8. Extend dataset_lineage with branch refs, ref_mode & staleness propagation
ALTER TABLE dataset_lineage ADD COLUMN source_branch_id bigint;
ALTER TABLE dataset_lineage ADD COLUMN target_branch_id bigint;
ALTER TABLE dataset_lineage ADD COLUMN ref_mode varchar(20) NOT NULL DEFAULT 'PINNED'
    CHECK (ref_mode IN ('PINNED','FOLLOW_BRANCH'));
ALTER TABLE dataset_lineage ADD COLUMN staleness_state varchar(24) NOT NULL DEFAULT 'FRESH'
    CHECK (staleness_state IN ('FRESH','UPSTREAM_STALE','UPSTREAM_WITHDRAWN'));
ALTER TABLE dataset_lineage ADD COLUMN staleness_detected_at timestamptz;

UPDATE dataset_lineage l
SET source_branch_id = r.branch_id
FROM revision r
WHERE r.id = l.source_revision_id AND l.source_branch_id IS NULL;

UPDATE dataset_lineage l
SET target_branch_id = r.branch_id
FROM revision r
WHERE r.id = l.target_revision_id AND l.target_branch_id IS NULL;

CREATE INDEX dataset_lineage_staleness_idx ON dataset_lineage(workspace_id, staleness_state)
    WHERE staleness_state <> 'FRESH';

-- 9. Rebuild catalog view exposing branch metadata (r.* already contains branch_id)
DROP VIEW IF EXISTS catalog;
CREATE VIEW catalog AS
SELECT d.workspace_id, d.slug, d.owner_name, d.owner_id, d.archived, d.default_revision_id,
       d.dataset_kind, d.master_domain, d.entity_key_field,
       d.master_model_id, d.master_model_version_id,
       b.name AS branch_name,
       b.is_default AS is_default_branch,
       b.is_protected AS is_protected_branch,
       b.is_contrib AS is_contrib_branch,
       b.upstream_status,
       r.*,
       stats.files, stats.bytes, stats.rows, stats.missing_rows, stats.duplicate_rows, stats.samples,
       coalesce(lin.upstream_count, 0) AS upstream_count,
       coalesce(lin.downstream_count, 0) AS downstream_count
FROM dataset d
JOIN revision r ON d.id = r.dataset_id
JOIN dataset_branch b ON b.id = r.branch_id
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
) stats
CROSS JOIN LATERAL (
    SELECT
        (SELECT count(DISTINCT l.source_dataset_id) FROM dataset_lineage l WHERE l.target_dataset_id = d.id) AS upstream_count,
        (SELECT count(DISTINCT l.target_dataset_id) FROM dataset_lineage l WHERE l.source_dataset_id = d.id) AS downstream_count
) lin;
