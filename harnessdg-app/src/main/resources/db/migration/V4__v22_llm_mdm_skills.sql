-- HarnessDG V2.2: LLM Integration, Master Data Modeling (MDM) & Versioning, and AI Governance SKILL Module

-- 1. Master Data Models & Versions (MDM规范建模与版本管理)
CREATE TABLE master_data_model (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint NOT NULL REFERENCES workspace,
    code varchar(64) NOT NULL,
    name varchar(120) NOT NULL,
    master_domain varchar(64) NOT NULL,
    entity_key_field varchar(64) NOT NULL,
    description text NOT NULL DEFAULT '',
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DEPRECATED')),
    owner_id bigint REFERENCES app_user,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, code)
);
CREATE INDEX mdm_model_ws_idx ON master_data_model(workspace_id, master_domain);

CREATE TABLE master_data_model_version (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    model_id bigint NOT NULL REFERENCES master_data_model ON DELETE CASCADE,
    version int NOT NULL,
    state text NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT', 'PUBLISHED', 'DEPRECATED')),
    entity_key_field varchar(64) NOT NULL,
    attributes jsonb NOT NULL DEFAULT '[]'::jsonb,
    matching_rules jsonb NOT NULL DEFAULT '{}'::jsonb,
    survivorship_rules jsonb NOT NULL DEFAULT '{}'::jsonb,
    quality_rules jsonb NOT NULL DEFAULT '{}'::jsonb,
    change_note text NOT NULL DEFAULT '',
    spec_digest varchar(64) NOT NULL DEFAULT '',
    published_by bigint REFERENCES app_user,
    published_at timestamptz,
    created_by bigint REFERENCES app_user,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (model_id, version)
);
CREATE INDEX mdm_model_ver_model_idx ON master_data_model_version(model_id, version DESC);

-- 2. AI Governance SKILL Library (AI 数据治理技能沉淀与共享)
CREATE TABLE ai_governance_skill (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint NOT NULL REFERENCES workspace,
    code varchar(64) NOT NULL,
    name varchar(120) NOT NULL,
    category varchar(64) NOT NULL DEFAULT '通用治理',
    applicable_mode text NOT NULL DEFAULT 'BOTH'
        CHECK (applicable_mode IN ('DERIVED_DATASET', 'MASTER_DATA', 'BOTH')),
    visibility text NOT NULL DEFAULT 'WORKSPACE'
        CHECK (visibility IN ('WORKSPACE', 'PLATFORM')),
    version int NOT NULL DEFAULT 1,
    state text NOT NULL DEFAULT 'DRAFT'
        CHECK (state IN ('DRAFT', 'PUBLISHED', 'DEPRECATED')),
    tags varchar(255) NOT NULL DEFAULT '',
    summary text NOT NULL DEFAULT '',
    skill_md text NOT NULL DEFAULT '',
    pipeline_template jsonb NOT NULL DEFAULT '{}'::jsonb,
    recommended_provider varchar(64) NOT NULL DEFAULT 'llm_ai_agent',
    usage_count int NOT NULL DEFAULT 0,
    source_job_id uuid REFERENCES ai_governance_job ON DELETE SET NULL,
    created_by bigint REFERENCES app_user,
    updated_by bigint REFERENCES app_user,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, code)
);
CREATE INDEX ai_gov_skill_ws_idx ON ai_governance_skill(workspace_id, state);
CREATE INDEX ai_gov_skill_vis_idx ON ai_governance_skill(visibility, state);

-- 3. Extend dataset & ai_governance_job for MDM binding, SKILL reuse, AI prompt & trace
ALTER TABLE dataset ADD COLUMN master_model_id bigint REFERENCES master_data_model;
ALTER TABLE dataset ADD COLUMN master_model_version_id bigint REFERENCES master_data_model_version;

ALTER TABLE ai_governance_job ADD COLUMN skill_id bigint REFERENCES ai_governance_skill ON DELETE SET NULL;
ALTER TABLE ai_governance_job ADD COLUMN master_model_id bigint REFERENCES master_data_model;
ALTER TABLE ai_governance_job ADD COLUMN master_model_version_id bigint REFERENCES master_data_model_version;
ALTER TABLE ai_governance_job ADD COLUMN ai_prompt text NOT NULL DEFAULT '';
ALTER TABLE ai_governance_job ADD COLUMN execution_log jsonb NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE ai_governance_job ADD COLUMN run_count int NOT NULL DEFAULT 0;

CREATE INDEX ai_gov_job_skill_idx ON ai_governance_job(skill_id);
CREATE INDEX ai_gov_job_mdm_idx ON ai_governance_job(master_model_version_id);

-- 4. Rebuild catalog view to expose MDM model bindings
DROP VIEW IF EXISTS catalog;
CREATE VIEW catalog AS
SELECT d.workspace_id, d.slug, d.owner_name, d.owner_id, d.archived, d.default_revision_id,
       d.dataset_kind, d.master_domain, d.entity_key_field,
       d.master_model_id, d.master_model_version_id,
       r.*,
       stats.files, stats.bytes, stats.rows, stats.missing_rows, stats.duplicate_rows, stats.samples,
       coalesce(lin.upstream_count, 0) AS upstream_count,
       coalesce(lin.downstream_count, 0) AS downstream_count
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
) stats
CROSS JOIN LATERAL (
    SELECT
        (SELECT count(DISTINCT l.source_dataset_id) FROM dataset_lineage l WHERE l.target_dataset_id = d.id) AS upstream_count,
        (SELECT count(DISTINCT l.target_dataset_id) FROM dataset_lineage l WHERE l.source_dataset_id = d.id) AS downstream_count
) lin;

-- 5. Seed built-in MDM models into every existing workspace & 4 platform-shared SKILLs into first workspace
DO $$
DECLARE
    ws RECORD;
    first_ws_id bigint;
    m_id bigint;
    admin_id bigint;
BEGIN
    SELECT id INTO admin_id FROM app_user WHERE is_platform_admin = true AND status = 'ACTIVE' ORDER BY id LIMIT 1;
    SELECT id INTO first_ws_id FROM workspace ORDER BY id LIMIT 1;

    FOR ws IN SELECT id FROM workspace LOOP
        -- subject_master
        INSERT INTO master_data_model(workspace_id, code, name, master_domain, entity_key_field, description, status, owner_id)
        VALUES (
            ws.id,
            'subject_master',
            '受试者标准主数据模型',
            'subject',
            'subject_id',
            '面向临床队列、认知实验与生物医学研究的受试者黄金主数据规范（含同义词别名、实体对齐与冲突消解规则）。',
            'ACTIVE',
            admin_id
        )
        ON CONFLICT (workspace_id, code) DO NOTHING;

        SELECT id INTO m_id FROM master_data_model WHERE workspace_id = ws.id AND code = 'subject_master';
        IF m_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM master_data_model_version WHERE model_id = m_id) THEN
            INSERT INTO master_data_model_version(
                model_id, version, state, entity_key_field, attributes,
                matching_rules, survivorship_rules, quality_rules,
                change_note, spec_digest, published_by, published_at, created_by
            ) VALUES (
                m_id,
                1,
                'PUBLISHED',
                'subject_id',
                '[
                  {"name":"subject_id","label":"受试者唯一标识","data_type":"string","is_key":true,"required":true,"dict_code":"","aliases":["participant_id","patient_id","sub_id","sample_id"],"description":"跨队列全局唯一的脱敏受试者编号"},
                  {"name":"age","label":"年龄","data_type":"integer","is_key":false,"required":false,"dict_code":"","aliases":["patient_age","years"],"description":"入组时周岁年龄"},
                  {"name":"sex","label":"性别","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["gender"],"description":"受试者性别编码"},
                  {"name":"cohort","label":"所属队列","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["group","cohort_name"],"description":"研究队列或实验分组标识"},
                  {"name":"site_code","label":"中心/站点编码","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["center","hospital_code","site"],"description":"入组医疗机构或实验中心编码"},
                  {"name":"diagnosis","label":"基线诊断/标签","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["label","group_label","condition"],"description":"基线临床诊断或表型分组"},
                  {"name":"enrolled_at","label":"入组日期","data_type":"date","is_key":false,"required":false,"dict_code":"","aliases":["enroll_date","visit_date"],"description":"首次入组采样或建档日期"}
                ]'::jsonb,
                '{"trim_whitespace":true,"normalize_case":"upper","duplicate_action":"merge"}'::jsonb,
                '{"default_strategy":"latest_non_null","field_strategies":{}}'::jsonb,
                '{"require_entity_key":true,"max_null_rate":0.5}'::jsonb,
                'V2.2 系统预置受试者主数据模型 v1',
                encode(sha256('subject_master:v1:subject_id'::bytea), 'hex'),
                admin_id,
                now(),
                admin_id
            );
        END IF;

        -- device_master
        INSERT INTO master_data_model(workspace_id, code, name, master_domain, entity_key_field, description, status, owner_id)
        VALUES (
            ws.id,
            'device_master',
            '科研设备标准主数据模型',
            'device',
            'device_id',
            '面向实验室仪器、观测台站传感器与采集终端的黄金设备主数据规范（含资产型号、校准周期与责任人治理）。',
            'ACTIVE',
            admin_id
        )
        ON CONFLICT (workspace_id, code) DO NOTHING;

        SELECT id INTO m_id FROM master_data_model WHERE workspace_id = ws.id AND code = 'device_master';
        IF m_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM master_data_model_version WHERE model_id = m_id) THEN
            INSERT INTO master_data_model_version(
                model_id, version, state, entity_key_field, attributes,
                matching_rules, survivorship_rules, quality_rules,
                change_note, spec_digest, published_by, published_at, created_by
            ) VALUES (
                m_id,
                1,
                'PUBLISHED',
                'device_id',
                '[
                  {"name":"device_id","label":"设备唯一标识","data_type":"string","is_key":true,"required":true,"dict_code":"","aliases":["instrument_id","sensor_id","equipment_id","asset_id"],"description":"跨平台全局唯一的设备/传感器编号"},
                  {"name":"device_name","label":"设备名称","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["instrument_name","name"],"description":"仪器或设备标准名称"},
                  {"name":"model","label":"型号规格","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["device_model","spec"],"description":"厂商产品型号"},
                  {"name":"vendor","label":"生产厂商","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["manufacturer","brand"],"description":"设备制造商名称"},
                  {"name":"category","label":"设备类别","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["device_type","type"],"description":"光谱、测序、影像或环境监测等类别"},
                  {"name":"location","label":"部署位置/站点","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["site","lab_room","station"],"description":"实验室房间或野外观测台站"},
                  {"name":"calibration_date","label":"最近校准日期","data_type":"date","is_key":false,"required":false,"dict_code":"","aliases":["last_calibrated","calibrated_at"],"description":"最近一次计量校准日期"},
                  {"name":"status","label":"运行状态","data_type":"string","is_key":false,"required":false,"dict_code":"","aliases":["device_status","state"],"description":"在用、维护、停用等生命周期状态"}
                ]'::jsonb,
                '{"trim_whitespace":true,"normalize_case":"upper","duplicate_action":"merge"}'::jsonb,
                '{"default_strategy":"latest_non_null","field_strategies":{}}'::jsonb,
                '{"require_entity_key":true,"max_null_rate":0.5}'::jsonb,
                'V2.2 系统预置设备主数据模型 v1',
                encode(sha256('device_master:v1:device_id'::bytea), 'hex'),
                admin_id,
                now(),
                admin_id
            );
        END IF;
    END LOOP;

    -- Seed 4 platform-shared SKILLs into first workspace
    IF first_ws_id IS NOT NULL THEN
        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'multi-source-clean-dedup',
            '多源结构化数据清洗与智能去重',
            '数据清洗',
            'DERIVED_DATASET',
            'PLATFORM',
            1,
            'PUBLISHED',
            '数据清洗,去重,多源融合,AI4S',
            '将多个同构或近似结构的数据集合并，自动对齐同义列名、清理空白与全空记录、按主键去重并生成血缘报告。',
            E'# 多源结构化数据清洗与智能去重\n\n## 适用场景\n- 多批次实验记录、多中心采集 CSV/JSONL 数据合并\n- 存在列名差异（大小写、下划线、同义词）、首尾空格、空行与重复记录\n\n## 治理流程\n1. **Schema 语义对齐**：分析各源数据集列名与采样值，输出统一目标列名映射表。\n2. **基础清洗**：裁剪字段首尾空白，剔除全空无效记录。\n3. **智能去重**：依据业务主键或组合特征去除重复观测，保留 `_source_dataset` 与 `_source_version` 溯源列。\n4. **质量核验**：统计清洗前后行数变化、去重数量与空值分布。\n\n## AI Agent 提示约束\n- 严禁丢弃具有唯一业务标识的有效观测行。\n- 优先保持数值精度与原始编码格式一致。',
            '{"drop_empty_rows":true,"trim_whitespace":true,"normalize_key_case":"none"}'::jsonb,
            'llm_ai_agent',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;

        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'mdm-subject-golden-record',
            '受试者黄金主数据对齐与融合 (MDM)',
            '主数据建模',
            'MASTER_DATA',
            'PLATFORM',
            1,
            'PUBLISHED',
            '主数据,MDM,受试者,临床队列',
            '依据受试者标准主数据模型，跨多个队列与随访表完成同义词映射、主键标准化与冲突属性消解。',
            E'# 受试者黄金主数据对齐与融合 (MDM)\n\n## 适用场景\n- 多个临床队列、基线表单与实验室检测结果中存在相同受试者（`subject_id` / `participant_id` / `patient_id`）\n- 需要沉淀唯一、权威、可追溯的受试者黄金主数据集\n\n## 治理流程\n1. **模型约束加载**：读取已发布的 `subject_master` 主数据模型属性与同义词别名。\n2. **主键标准化**：对实体主键执行去空白与大小写归一化。\n3. **跨源属性对齐**：利用 LLM 语义分析补全别名表未覆盖的列映射。\n4. **冲突消解（Survivorship）**：按 `latest_non_null` 或 `most_complete` 策略融合冲突字段，并输出 `_entity_sources` 与 `_source_count`。\n5. **模型合规核验**：检查主键唯一性、必填项完整率与空值阈值。',
            '{"conflict_strategy":"latest_non_null","trim_whitespace":true,"normalize_key_case":"upper","master_domain":"subject"}'::jsonb,
            'llm_ai_agent',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;

        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'mdm-device-registry-harmonize',
            '科研设备主数据标准化对齐 (MDM)',
            '主数据建模',
            'MASTER_DATA',
            'PLATFORM',
            1,
            'PUBLISHED',
            '主数据,MDM,设备,仪器校准',
            '融合实验室设备台账、物联网遥测元数据与校准记录，构建统一科研设备黄金主数据集。',
            E'# 科研设备主数据标准化对齐 (MDM)\n\n## 适用场景\n- 设备台账、传感器心跳日志与计量校准表分散在不同数据集\n- 需按 `device_id` 统一型号、厂商、站点位置与校准状态\n\n## 治理流程\n1. **别名映射**：识别 `instrument_id`、`sensor_id`、`equipment_id` 等同义主键。\n2. **信息补全**：遵循 `most_complete` 策略优先保留信息最完整的设备档案记录。\n3. **位置与状态核验**：标记缺失 `calibration_date` 或 `status` 的设备记录供人工复核。',
            '{"conflict_strategy":"most_complete","trim_whitespace":true,"normalize_key_case":"upper","master_domain":"device"}'::jsonb,
            'llm_ai_agent',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;

        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'ai4s-anomaly-missing-repair',
            'AI4S 科研观测缺失值与异常值质检治理',
            '质量修复',
            'BOTH',
            'PLATFORM',
            1,
            'PUBLISHED',
            '质量修复,异常检测,AI4S,观测数据',
            '面向科学实验与传感器观测数据，自动诊断空值率、异常格式与潜在重复并生成可审核的治理报告。',
            E'# AI4S 科研观测缺失值与异常值质检治理\n\n## 适用场景\n- 传感器、光谱或表型实验数据存在空值、格式不统一、首尾异常字符\n- 在进入模型训练或基准评测前需要可审计的质量治理报告\n\n## 治理流程\n1. **全量采样画像**：识别各列 inferred_type、缺失率与高频值。\n2. **规则校验与映射**：标准化字段命名并清理无效空白。\n3. **报告生成**：在目标数据集说明文档中列出质量风险项、修复建议与后续人工核查清单。',
            '{"drop_empty_rows":true,"trim_whitespace":true,"normalize_key_case":"none"}'::jsonb,
            'llm_ai_agent',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;
    END IF;
END $$;