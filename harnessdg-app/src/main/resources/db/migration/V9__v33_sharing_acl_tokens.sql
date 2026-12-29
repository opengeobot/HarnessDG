-- HarnessDG V3.0 Phase 3: Dataset ACL, Service Accounts, Dual-Mode Share Views,
-- Unified Scoped Access Tokens (PAT/SA/SHARE/CONTRIB), DUA Acceptance & Multi-Actor Upload Tasks.
-- Strictly additive.

-- 1. Extend workspace_member role CHECK to include workspace_admin
DO $$
DECLARE
    cname text;
BEGIN
    FOR cname IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class t ON t.oid = c.conrelid
        WHERE t.relname = 'workspace_member' AND c.contype = 'c'
          AND pg_get_constraintdef(c.oid) LIKE '%role%'
    LOOP
        EXECUTE format('ALTER TABLE workspace_member DROP CONSTRAINT %I', cname);
    END LOOP;
END $$;
ALTER TABLE workspace_member ADD CONSTRAINT workspace_member_role_check
    CHECK (role IN ('workspace_admin','dict_admin','editor','reviewer','reader'));

-- 2. Relax upload_task for multi-actor identity (external contrib & service accounts never borrow admin)
ALTER TABLE upload_task ALTER COLUMN created_by DROP NOT NULL;

DO $$
DECLARE
    cname text;
BEGIN
    FOR cname IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class t ON t.oid = c.conrelid
        WHERE t.relname = 'upload_task' AND c.contype = 'c'
          AND pg_get_constraintdef(c.oid) LIKE '%client_type%'
    LOOP
        EXECUTE format('ALTER TABLE upload_task DROP CONSTRAINT %I', cname);
    END LOOP;
END $$;
ALTER TABLE upload_task ADD CONSTRAINT upload_task_client_type_check
    CHECK (client_type IN ('WEB','SDK','CONTRIB','SA'));
ALTER TABLE upload_task ADD CONSTRAINT upload_task_actor_present
    CHECK (created_by IS NOT NULL OR actor_token_id IS NOT NULL);

CREATE UNIQUE INDEX IF NOT EXISTS upload_task_token_idem_idx
    ON upload_task(workspace_id, actor_token_id, revision_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL AND actor_token_id IS NOT NULL;

-- 3. Service accounts
CREATE TABLE service_account (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint       NOT NULL REFERENCES workspace ON DELETE CASCADE,
    code         varchar(64)  NOT NULL,
    name         varchar(120) NOT NULL,
    description  text         NOT NULL DEFAULT '',
    status       varchar(16)  NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISABLED')),
    created_by   bigint REFERENCES app_user,
    created_at   timestamptz  NOT NULL DEFAULT now(),
    updated_at   timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, code)
);
CREATE INDEX service_account_ws_idx ON service_account(workspace_id, status);

-- 4. Dual-mode share views (DYNAMIC_SQL whitelist AST or MATERIALIZED_BRANCH)
CREATE TABLE share_view (
    id                     bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id              varchar(64)  UNIQUE NOT NULL,
    workspace_id           bigint       NOT NULL REFERENCES workspace ON DELETE CASCADE,
    dataset_id             bigint       NOT NULL REFERENCES dataset ON DELETE CASCADE,
    branch_id              bigint       NOT NULL,
    revision_id            bigint,
    name                   varchar(160) NOT NULL,
    description            text         NOT NULL DEFAULT '',
    mode                   varchar(24)  NOT NULL CHECK (mode IN ('DYNAMIC_SQL','MATERIALIZED_BRANCH')),
    materialized_branch_id bigint,
    materialized_rev_id    bigint,
    row_filters_json       jsonb        NOT NULL DEFAULT '[]'::jsonb,
    allowed_columns_json   jsonb        NOT NULL DEFAULT '[]'::jsonb,
    masking_rules_json     jsonb        NOT NULL DEFAULT '{}'::jsonb,
    allow_download         boolean      NOT NULL DEFAULT true,
    allow_query            boolean      NOT NULL DEFAULT true,
    auth_mode              varchar(24)  NOT NULL DEFAULT 'TOKEN_ONLY' CHECK (auth_mode IN ('TOKEN_ONLY','LOGIN_REQUIRED')),
    require_dua            boolean      NOT NULL DEFAULT false,
    dua_version            varchar(32)  NOT NULL DEFAULT '1.0',
    dua_text_md            text         NOT NULL DEFAULT '',
    rule_version           varchar(16)  NOT NULL DEFAULT 'v3.0',
    status                 varchar(16)  NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','REVOKED')),
    created_by             bigint REFERENCES app_user,
    created_at             timestamptz  NOT NULL DEFAULT now(),
    updated_at             timestamptz  NOT NULL DEFAULT now(),
    FOREIGN KEY (dataset_id, branch_id) REFERENCES dataset_branch(dataset_id, id),
    FOREIGN KEY (dataset_id, revision_id) REFERENCES revision(dataset_id, id),
    FOREIGN KEY (dataset_id, materialized_branch_id) REFERENCES dataset_branch(dataset_id, id),
    FOREIGN KEY (dataset_id, materialized_rev_id) REFERENCES revision(dataset_id, id)
);
CREATE INDEX share_view_ds_idx ON share_view(workspace_id, dataset_id, status);

-- 5. Dataset ACL (explicit DENY overrides ALLOW & workspace role; supports cross-workspace subscription)
CREATE TABLE dataset_acl (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id        bigint      NOT NULL REFERENCES workspace ON DELETE CASCADE,
    dataset_id          bigint      NOT NULL REFERENCES dataset ON DELETE CASCADE,
    subject_type        varchar(24) NOT NULL CHECK (subject_type IN ('USER','WORKSPACE','SERVICE_ACCOUNT')),
    subject_id          bigint      NOT NULL,
    effect              varchar(8)  NOT NULL DEFAULT 'ALLOW' CHECK (effect IN ('ALLOW','DENY')),
    permission          varchar(24) NOT NULL CHECK (permission IN ('READ','QUERY','DOWNLOAD','CONTRIBUTE','WRITE','REVIEW','ADMIN')),
    share_view_id       bigint REFERENCES share_view ON DELETE SET NULL,
    subscription_status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (subscription_status IN ('PENDING','ACTIVE','REVOKED')),
    granted_by          bigint REFERENCES app_user,
    expires_at          timestamptz,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX dataset_acl_lookup_idx ON dataset_acl(dataset_id, subject_type, subject_id, effect, subscription_status);

-- 6. Unified scoped access tokens (PAT / SA / SHARE / CONTRIB)
CREATE TABLE access_token (
    id                 bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id       bigint       NOT NULL REFERENCES workspace ON DELETE CASCADE,
    token_type         varchar(16)  NOT NULL CHECK (token_type IN ('PAT','SA','SHARE','CONTRIB')),
    name               varchar(160) NOT NULL,
    token_prefix       varchar(32)  NOT NULL,
    token_hash         char(64)     UNIQUE NOT NULL,
    user_id            bigint REFERENCES app_user ON DELETE CASCADE,
    service_account_id bigint REFERENCES service_account ON DELETE CASCADE,
    dataset_id         bigint REFERENCES dataset ON DELETE CASCADE,
    target_branch_id   bigint,
    share_view_id      bigint REFERENCES share_view ON DELETE CASCADE,
    scopes             text         NOT NULL DEFAULT '',
    auth_mode          varchar(24)  NOT NULL DEFAULT 'TOKEN_ONLY' CHECK (auth_mode IN ('TOKEN_ONLY','LOGIN_REQUIRED')),
    passcode_hash      text,
    max_downloads      int          CHECK (max_downloads IS NULL OR max_downloads >= 0),
    used_downloads     int          NOT NULL DEFAULT 0 CHECK (used_downloads >= 0),
    max_bytes          bigint       CHECK (max_bytes IS NULL OR max_bytes >= 0),
    used_bytes         bigint       NOT NULL DEFAULT 0 CHECK (used_bytes >= 0),
    rate_limit_per_min int          NOT NULL DEFAULT 120 CHECK (rate_limit_per_min > 0),
    created_by         bigint REFERENCES app_user,
    expires_at         timestamptz,
    revoked_at         timestamptz,
    last_used_at       timestamptz,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    FOREIGN KEY (dataset_id, target_branch_id) REFERENCES dataset_branch(dataset_id, id),
    CHECK (
        (token_type = 'PAT'     AND user_id IS NOT NULL AND service_account_id IS NULL AND share_view_id IS NULL)
     OR (token_type = 'SA'      AND service_account_id IS NOT NULL AND user_id IS NULL AND share_view_id IS NULL)
     OR (token_type = 'SHARE'   AND share_view_id IS NOT NULL AND dataset_id IS NOT NULL AND service_account_id IS NULL)
     OR (token_type = 'CONTRIB' AND dataset_id IS NOT NULL AND target_branch_id IS NOT NULL AND share_view_id IS NULL AND service_account_id IS NULL)
    )
);
CREATE INDEX access_token_ws_idx ON access_token(workspace_id, token_type, id DESC);
CREATE INDEX access_token_user_idx ON access_token(user_id) WHERE user_id IS NOT NULL AND revoked_at IS NULL;

-- 7. DUA acceptance audit
CREATE TABLE dua_acceptance (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    share_view_id    bigint       NOT NULL REFERENCES share_view ON DELETE CASCADE,
    dua_version      varchar(32)  NOT NULL,
    actor_type       varchar(24)  NOT NULL,
    actor_user_id    bigint REFERENCES app_user,
    actor_token_id   bigint REFERENCES access_token ON DELETE SET NULL,
    actor_identifier varchar(160) NOT NULL,
    accepted_ip      varchar(64)  NOT NULL DEFAULT '',
    accepted_at      timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (share_view_id, dua_version, actor_identifier)
);

-- 8. Share download receipts
CREATE TABLE share_download_receipt (
    id             uuid        PRIMARY KEY,
    workspace_id   bigint      NOT NULL REFERENCES workspace ON DELETE CASCADE,
    dataset_id     bigint      NOT NULL REFERENCES dataset ON DELETE CASCADE,
    revision_id    bigint      NOT NULL REFERENCES revision ON DELETE CASCADE,
    share_view_id  bigint      NOT NULL REFERENCES share_view ON DELETE CASCADE,
    token_id       bigint REFERENCES access_token ON DELETE SET NULL,
    actor_label    text        NOT NULL DEFAULT '',
    reserved_bytes bigint      NOT NULL DEFAULT 0,
    actual_bytes   bigint      NOT NULL DEFAULT 0,
    row_count      bigint      NOT NULL DEFAULT 0,
    receipt_hash   char(64)    NOT NULL DEFAULT '',
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX share_dl_receipt_sv_idx ON share_download_receipt(share_view_id, created_at DESC);
