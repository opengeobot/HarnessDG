CREATE TABLE dataset (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    slug varchar(96) UNIQUE NOT NULL,
    owner_name text NOT NULL,
    archived boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE revision (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dataset_id bigint NOT NULL REFERENCES dataset,
    number int NOT NULL CHECK (number > 0),
    state text NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT','REVIEW','PUBLISHED')),
    title varchar(100) NOT NULL,
    modality text NOT NULL,
    task varchar(80) NOT NULL,
    summary varchar(2000) NOT NULL,
    source varchar(500) NOT NULL,
    license varchar(200) NOT NULL,
    tags varchar(200) NOT NULL,
    note text NOT NULL DEFAULT '',
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (dataset_id, number)
);
CREATE UNIQUE INDEX single_working_version ON revision(dataset_id) WHERE state <> 'PUBLISHED';

-- Immutable assets and their parsed rows may be shared by multiple revisions.
CREATE TABLE asset (
    id uuid PRIMARY KEY,
    sha256 char(64) NOT NULL,
    bytes bigint NOT NULL CHECK (bytes > 0),
    kind text NOT NULL,
    row_count int NOT NULL,
    missing_rows int NOT NULL,
    duplicate_rows int NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE data_row (
    asset_id uuid NOT NULL REFERENCES asset,
    ordinal int NOT NULL,
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    PRIMARY KEY (asset_id, ordinal)
);
CREATE TABLE revision_file (
    revision_id bigint NOT NULL REFERENCES revision,
    asset_id uuid NOT NULL REFERENCES asset,
    filename varchar(200) NOT NULL,
    subset varchar(64) NOT NULL,
    split text NOT NULL CHECK (split IN ('train','validation','test','other')),
    PRIMARY KEY (revision_id, asset_id),
    UNIQUE (revision_id, subset, split, filename)
);
CREATE INDEX file_refs ON revision_file(asset_id);
CREATE TABLE audit_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dataset_id bigint NOT NULL REFERENCES dataset,
    revision_id bigint REFERENCES revision,
    actor text NOT NULL,
    action text NOT NULL,
    detail text NOT NULL,
    happened_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX dataset_events ON audit_event(dataset_id, id DESC);
CREATE VIEW catalog AS
SELECT d.slug, d.owner_name, d.archived, r.*,
       stats.files, stats.bytes, stats.rows, stats.missing_rows, stats.duplicate_rows
FROM dataset d JOIN revision r ON d.id = r.dataset_id
CROSS JOIN LATERAL (
    SELECT count(*) AS files, coalesce(sum(a.bytes),0) AS bytes,
        coalesce(sum(a.row_count),0) AS rows, coalesce(sum(a.missing_rows),0) AS missing_rows,
        coalesce(sum(a.duplicate_rows),0) AS duplicate_rows
    FROM revision_file f JOIN asset a ON a.id=f.asset_id WHERE f.revision_id=r.id
) stats;
