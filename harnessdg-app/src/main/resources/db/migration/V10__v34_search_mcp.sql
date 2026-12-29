-- HarnessDG V3.0 Phase 4: Graceful-Degradation Hybrid Search (FTS + optional extensions)
-- and Multi-Version Dataset Embeddings.
-- Strictly additive & NEVER fails when pg_trgm or pgvector extension install privilege is absent.

-- 1. Full-text search tsvector column + GIN index
ALTER TABLE dataset ADD COLUMN IF NOT EXISTS search_tsv tsvector;

CREATE OR REPLACE FUNCTION harnessdg_refresh_dataset_tsv(p_did bigint) RETURNS void AS $$
DECLARE
    v_slug   text;
    v_domain text;
    v_title  text;
    v_sum    text;
    v_tags   text;
    v_task   text;
    v_cat    text;
    v_readme text;
BEGIN
    SELECT d.slug, d.master_domain,
           r.title, r.summary, r.tags, r.task, r.category, r.readme_md
    INTO v_slug, v_domain, v_title, v_sum, v_tags, v_task, v_cat, v_readme
    FROM dataset d
    LEFT JOIN dataset_branch b ON b.dataset_id = d.id AND b.is_default = true
    LEFT JOIN revision r ON r.id = COALESCE(b.head_revision_id, d.default_revision_id,
        (SELECT rx.id FROM revision rx WHERE rx.dataset_id = d.id ORDER BY rx.number DESC LIMIT 1))
    WHERE d.id = p_did;

    IF v_slug IS NULL THEN
        RETURN;
    END IF;

    UPDATE dataset
    SET search_tsv = to_tsvector('simple',
        coalesce(v_slug, '') || ' ' || coalesce(v_domain, '') || ' ' ||
        coalesce(v_title, '') || ' ' || coalesce(v_sum, '') || ' ' ||
        coalesce(v_tags, '') || ' ' || coalesce(v_task, '') || ' ' ||
        coalesce(v_cat, '') || ' ' || coalesce(left(v_readme, 8000), '')
    )
    WHERE id = p_did;
END;
$$ LANGUAGE plpgsql;

-- Backfill existing datasets
DO $$
DECLARE
    rec RECORD;
BEGIN
    FOR rec IN SELECT id FROM dataset LOOP
        PERFORM harnessdg_refresh_dataset_tsv(rec.id);
    END LOOP;
END $$;

CREATE INDEX IF NOT EXISTS dataset_search_tsv_idx ON dataset USING GIN (search_tsv);

-- Incremental triggers (UPDATE OF excludes search_tsv to prevent recursion)
CREATE OR REPLACE FUNCTION harnessdg_dataset_tsv_trg() RETURNS trigger AS $$
BEGIN
    PERFORM harnessdg_refresh_dataset_tsv(NEW.id);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_dataset_search_tsv ON dataset;
CREATE TRIGGER trg_dataset_search_tsv
AFTER INSERT OR UPDATE OF slug, master_domain, default_revision_id ON dataset
FOR EACH ROW EXECUTE FUNCTION harnessdg_dataset_tsv_trg();

CREATE OR REPLACE FUNCTION harnessdg_revision_tsv_trg() RETURNS trigger AS $$
BEGIN
    PERFORM harnessdg_refresh_dataset_tsv(NEW.dataset_id);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_revision_search_tsv ON revision;
CREATE TRIGGER trg_revision_search_tsv
AFTER INSERT OR UPDATE OF title, summary, tags, task, category, readme_md, state ON revision
FOR EACH ROW EXECUTE FUNCTION harnessdg_revision_tsv_trg();

-- 2. Optional extensions probed gracefully (zero migration failure if unavailable)
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'pg_trgm') THEN
        CREATE EXTENSION IF NOT EXISTS pg_trgm;
    END IF;
EXCEPTION WHEN OTHERS THEN
    RAISE NOTICE 'pg_trgm extension not available or skipped: %', SQLERRM;
END $$;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'vector') THEN
        CREATE EXTENSION IF NOT EXISTS vector;
    END IF;
EXCEPTION WHEN OTHERS THEN
    RAISE NOTICE 'pgvector extension not available or skipped: %', SQLERRM;
END $$;

-- 3. Multi-version, multi-model, multi-dim embedding table (never hardcoded to 1024 dim)
CREATE TABLE IF NOT EXISTS dataset_embedding (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id   bigint       NOT NULL REFERENCES workspace ON DELETE CASCADE,
    dataset_id     bigint       NOT NULL REFERENCES dataset ON DELETE CASCADE,
    revision_id    bigint       NOT NULL REFERENCES revision ON DELETE CASCADE,
    model          varchar(128) NOT NULL,
    dim            int          NOT NULL CHECK (dim > 0),
    chunk_index    int          NOT NULL DEFAULT 0,
    content_text   text         NOT NULL DEFAULT '',
    embedding_json jsonb        NOT NULL DEFAULT '[]'::jsonb,
    created_at     timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (dataset_id, revision_id, model, dim, chunk_index)
);
CREATE INDEX IF NOT EXISTS dataset_embedding_lookup_idx
    ON dataset_embedding(workspace_id, model, dim, dataset_id);
