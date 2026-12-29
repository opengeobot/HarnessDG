-- HarnessDG V2.1: AI for Science Foundation Data Platform migration

-- 1. Extend dataset & revision for auto-slug, category, Markdown README, dataset kind & master data domain
ALTER TABLE dataset ADD COLUMN dataset_kind varchar(32) NOT NULL DEFAULT 'RAW'
    CHECK (dataset_kind IN ('RAW', 'DERIVED', 'MASTER_DATA'));
ALTER TABLE dataset ADD COLUMN master_domain varchar(64) NOT NULL DEFAULT '';
ALTER TABLE dataset ADD COLUMN entity_key_field varchar(64) NOT NULL DEFAULT '';

ALTER TABLE revision ADD COLUMN category varchar(64) NOT NULL DEFAULT '';
ALTER TABLE revision ADD COLUMN readme_md text NOT NULL DEFAULT '';

CREATE INDEX dataset_ws_kind_idx ON dataset(workspace_id, dataset_kind);
CREATE INDEX revision_category_idx ON revision(category);

-- 2. AI Data Governance extension jobs (Mode 1: DERIVED_DATASET, Mode 2: MASTER_DATA)
CREATE TABLE ai_governance_job (
    id uuid PRIMARY KEY,
    code varchar(32) UNIQUE NOT NULL,
    workspace_id bigint NOT NULL REFERENCES workspace,
    job_type text NOT NULL CHECK (job_type IN ('DERIVED_DATASET', 'MASTER_DATA')),
    name varchar(120) NOT NULL,
    description text NOT NULL DEFAULT '',
    state text NOT NULL DEFAULT 'DRAFT'
        CHECK (state IN ('DRAFT', 'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    provider_key varchar(64) NOT NULL DEFAULT 'builtin_merge_clean',
    source_inputs jsonb NOT NULL DEFAULT '[]'::jsonb,
    target_dataset_id bigint REFERENCES dataset,
    target_revision_id bigint REFERENCES revision,
    master_domain varchar(64) NOT NULL DEFAULT '',
    entity_key_field varchar(64) NOT NULL DEFAULT '',
    pipeline_spec jsonb NOT NULL DEFAULT '{}'::jsonb,
    result_summary jsonb NOT NULL DEFAULT '{}'::jsonb,
    error_message text NOT NULL DEFAULT '',
    created_by bigint NOT NULL REFERENCES app_user,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);
CREATE INDEX ai_gov_job_ws_idx ON ai_governance_job(workspace_id, created_at DESC);

-- 3. Dataset lineage DAG (upstream source -> derived / master dataset)
CREATE TABLE dataset_lineage (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id bigint NOT NULL REFERENCES workspace,
    source_dataset_id bigint NOT NULL REFERENCES dataset,
    source_revision_id bigint REFERENCES revision,
    target_dataset_id bigint NOT NULL REFERENCES dataset,
    target_revision_id bigint REFERENCES revision,
    job_id uuid REFERENCES ai_governance_job,
    relation_type text NOT NULL CHECK (relation_type IN ('DERIVED_FROM', 'MASTER_ENTITY_MERGE')),
    transform_summary text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX dataset_lineage_edge_uniq
    ON dataset_lineage(source_dataset_id, coalesce(source_revision_id, 0), target_dataset_id, coalesce(target_revision_id, 0), relation_type);
CREATE INDEX dataset_lineage_target_idx ON dataset_lineage(workspace_id, target_dataset_id);
CREATE INDEX dataset_lineage_source_idx ON dataset_lineage(workspace_id, source_dataset_id);

-- 4. Rebuild catalog view with V2.1 metadata & lineage counts
DROP VIEW IF EXISTS catalog;
CREATE VIEW catalog AS
SELECT d.workspace_id, d.slug, d.owner_name, d.owner_id, d.archived, d.default_revision_id,
       d.dataset_kind, d.master_domain, d.entity_key_field,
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

-- 5. Seed 8 built-in AI for Science dictionaries into every existing workspace
DO $$
DECLARE
    ws RECORD;
    d_id bigint;
    v_id bigint;
    admin_id bigint;
BEGIN
    SELECT id INTO admin_id FROM app_user WHERE is_platform_admin = true AND status = 'ACTIVE' ORDER BY id LIMIT 1;

    FOR ws IN SELECT id FROM workspace LOOP
        -- ds_modality
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_modality', '数据模态', '系统内置', '控制数据集创建与筛选的主要模态下拉选项', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_modality';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, '表格', '表格', 10, 'ACTIVE', 'CSV / JSON / JSONL 结构化表数据'),
                (v_id, '图像', '图像', 20, 'ACTIVE', '影像与显微图像数据'),
                (v_id, '文本', '文本', 30, 'ACTIVE', '文献、报告与记录文本'),
                (v_id, '音频', '音频', 40, 'ACTIVE', '声学与波形音频数据'),
                (v_id, '视频', '视频', 50, 'ACTIVE', '实验与监测视频流'),
                (v_id, '多模态', '多模态', 60, 'ACTIVE', '跨模态联合数据集'),
                (v_id, '光谱/遥感', '光谱/遥感', 70, 'ACTIVE', '高光谱、遥感与波谱数据'),
                (v_id, '生物/组学', '生物/组学', 80, 'ACTIVE', '基因、蛋白与临床组学数据'),
                (v_id, '点云/空间', '点云/空间', 90, 'ACTIVE', '三维点云与空间矢量数据'),
                (v_id, '其他', '其他', 100, 'ACTIVE', '其他科学数据模态');
        END IF;

        -- ds_category
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_category', '数据分类', '系统内置', '控制数据集目录分类与筛选下拉选项', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_category';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, '基础观测', '基础观测', 10, 'ACTIVE', '原始台站与传感器观测数据'),
                (v_id, '实验记录', '实验记录', 20, 'ACTIVE', '湿实验或台架实验记录'),
                (v_id, '遥感影像', '遥感影像', 30, 'ACTIVE', '卫星与无人机遥感数据'),
                (v_id, '生命科学', '生命科学', 40, 'ACTIVE', '生物医学与分子科学数据'),
                (v_id, '临床受试者', '临床受试者', 50, 'ACTIVE', '临床队列与受试者记录'),
                (v_id, '设备监测', '设备监测', 60, 'ACTIVE', '科研仪器与设备运行遥测'),
                (v_id, '仿真合成', '仿真合成', 70, 'ACTIVE', '物理模拟与合成基准数据'),
                (v_id, '基准评测', '基准评测', 80, 'ACTIVE', 'AI 模型评测基准集'),
                (v_id, '主题主数据', '主题主数据', 90, 'ACTIVE', '跨数据集融合生成的黄金主数据');
        END IF;

        -- ds_task
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_task', '研究任务', '系统内置', '控制数据集研究任务下拉选项', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_task';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, '地物分类', '地物分类', 10, 'ACTIVE', '遥感或地表分类任务'),
                (v_id, '回归预测', '回归预测', 20, 'ACTIVE', '连续物理量预测任务'),
                (v_id, '目标检测', '目标检测', 30, 'ACTIVE', '定位与检测任务'),
                (v_id, '语义分割', '语义分割', 40, 'ACTIVE', '像素级或体素级分割'),
                (v_id, '多模态对齐', '多模态对齐', 50, 'ACTIVE', '跨模态表征与对齐'),
                (v_id, '实体主数据融合', '实体主数据融合', 60, 'ACTIVE', '多源实体对齐与黄金主数据构建'),
                (v_id, '时序预测', '时序预测', 70, 'ACTIVE', '观测序列预测与重构'),
                (v_id, '科学问答与检索', '科学问答与检索', 80, 'ACTIVE', '面向科学文献与数据的 RAG 检索'),
                (v_id, '异常检测', '异常检测', 90, 'ACTIVE', '仪器故障或离群观测检测'),
                (v_id, '其他', '其他', 100, 'ACTIVE', '其他研究任务');
        END IF;

        -- ds_source
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_source', '数据来源', '系统内置', '控制数据集来源下拉选项', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_source';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, '实验室仪器采集', '实验室仪器采集', 10, 'ACTIVE', '本机构实验室原始采集'),
                (v_id, '合作科研机构共享', '合作科研机构共享', 20, 'ACTIVE', '合作单位授权共享'),
                (v_id, '公开科研库整理', '公开科研库整理', 30, 'ACTIVE', '公开科学数据集清洗整理'),
                (v_id, '历史系统迁移', '历史系统迁移', 40, 'ACTIVE', '存量业务系统迁移归档'),
                (v_id, '本地仿真合成', '本地仿真合成', 50, 'ACTIVE', '本地脚本或物理仿真生成'),
                (v_id, 'AI治理派生', 'AI治理派生', 60, 'ACTIVE', '由平台 AI 数据治理任务生成');
        END IF;

        -- ds_license
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_license', '授权协议', '系统内置', '控制数据集授权条件与使用范围下拉选项', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_license';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, '仅限内部科研', '仅限内部科研', 10, 'ACTIVE', '仅限工作区授权成员科研使用'),
                (v_id, 'CC-BY-4.0', 'CC-BY-4.0', 20, 'ACTIVE', '署名 4.0 国际许可协议'),
                (v_id, 'CC0-1.0', 'CC0-1.0', 30, 'ACTIVE', '公共领域贡献声明'),
                (v_id, 'MIT', 'MIT', 40, 'ACTIVE', 'MIT 开源许可协议'),
                (v_id, 'Apache-2.0', 'Apache-2.0', 50, 'ACTIVE', 'Apache 2.0 许可协议'),
                (v_id, '受控审批使用', '受控审批使用', 60, 'ACTIVE', '需单独审批并签署使用协议');
        END IF;

        -- ds_tag
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_tag', '数据标签', '系统内置', '控制数据集快捷打标签多选候选字典', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_tag';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, '高质量基准', '高质量基准', 10, 'ACTIVE', '已通过人工与自动质检的基准集'),
                (v_id, '需脱敏', '需脱敏', 20, 'ACTIVE', '含敏感信息，使用前需脱敏处理'),
                (v_id, '含时空坐标', '含时空坐标', 30, 'ACTIVE', '记录包含时间戳或空间经纬度'),
                (v_id, '多源融合', '多源融合', 40, 'ACTIVE', '由多个来源数据集融合构建'),
                (v_id, 'AI治理产物', 'AI治理产物', 50, 'ACTIVE', '经 AI 治理流水线清洗或生成'),
                (v_id, '主题主数据', '主题主数据', 60, 'ACTIVE', '面向核心实体的主题主数据集'),
                (v_id, '持续更新', '持续更新', 70, 'ACTIVE', '持续采集与迭代的版本化数据集'),
                (v_id, '已校准', '已校准', 80, 'ACTIVE', '完成仪器标定或标准编码映射');
        END IF;

        -- ds_kind
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'ds_kind', '数据集形态', '系统内置', '区分原始数据、AI治理派生数据与主题主数据', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'ds_kind';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, 'RAW', '原始数据集', 10, 'ACTIVE', '直接采集或导入的原始数据集'),
                (v_id, 'DERIVED', 'AI治理派生数据集', 20, 'ACTIVE', '经 AI 治理流水线加工生成的新数据集'),
                (v_id, 'MASTER_DATA', '主题主数据集', 30, 'ACTIVE', '按核心实体融合构建的主题主数据集');
        END IF;

        -- master_domain
        INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
        VALUES (ws.id, 'master_domain', '主数据主题域', '系统内置', '定义主题主数据集所属实体域，支持持续扩展', 'FLAT', admin_id)
        ON CONFLICT (workspace_id, code) DO NOTHING;
        SELECT id INTO d_id FROM dictionary WHERE workspace_id = ws.id AND code = 'master_domain';
        IF NOT EXISTS (SELECT 1 FROM dict_version WHERE dictionary_id = d_id) THEN
            INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
            VALUES (d_id, 1, 'PUBLISHED', 'V2.1 系统预置', admin_id, now()) RETURNING id INTO v_id;
            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description) VALUES
                (v_id, 'subject', '受试者主数据', 10, 'ACTIVE', '以受试者唯一标识为核心的主数据集'),
                (v_id, 'device', '设备主数据', 20, 'ACTIVE', '以设备/仪器标识为核心的主数据集'),
                (v_id, 'specimen', '样本/标本主数据', 30, 'ACTIVE', '以标本或样本编号为核心的主数据集'),
                (v_id, 'site', '观测站点主数据', 40, 'ACTIVE', '以台站/采样点为核心的主数据集'),
                (v_id, 'experiment', '实验批次主数据', 50, 'ACTIVE', '以实验批次为主线的主数据集');
        END IF;
    END LOOP;
END $$;
