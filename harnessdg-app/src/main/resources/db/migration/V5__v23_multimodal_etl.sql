-- HarnessDG V2.3: AI-Assisted No-Code Multimodal ETL & Data Governance Studio

-- 1. Extend ai_governance_job for multimodal ETL steps, output format, quality scoring & preview snapshots
ALTER TABLE ai_governance_job ADD COLUMN source_modalities jsonb NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE ai_governance_job ADD COLUMN etl_steps jsonb NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE ai_governance_job ADD COLUMN output_format varchar(20) NOT NULL DEFAULT 'csv';
ALTER TABLE ai_governance_job ADD COLUMN quality_score numeric(5,2);
ALTER TABLE ai_governance_job ADD COLUMN quality_report jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE ai_governance_job ADD COLUMN preview_snapshot jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE ai_governance_job ADD COLUMN target_schema_version_id bigint REFERENCES schema_version;

CREATE INDEX ai_gov_job_quality_idx ON ai_governance_job(workspace_id, quality_score DESC NULLS LAST);

-- 2. Extend ai_governance_skill for supported modalities & reusable no-code ETL step templates
ALTER TABLE ai_governance_skill ADD COLUMN supported_modalities jsonb NOT NULL DEFAULT '["tabular"]'::jsonb;
ALTER TABLE ai_governance_skill ADD COLUMN etl_steps_template jsonb NOT NULL DEFAULT '[]'::jsonb;

-- 3. Backfill V2.2 seeded skills with structured ETL step templates & modalities
UPDATE ai_governance_skill
SET supported_modalities = '["tabular"]'::jsonb,
    etl_steps_template = '[
      {"id":"s1","op":"clean_text","title":"清理空白与异常字符","enabled":true,"params":{"trim":true,"collapse_whitespace":true,"normalize_null_tokens":true}},
      {"id":"s2","op":"filter_rows","title":"过滤全空无效记录","enabled":true,"params":{"drop_empty_rows":true}},
      {"id":"s3","op":"deduplicate","title":"记录去重","enabled":true,"params":{"keys":[],"keep":"first"}}
    ]'::jsonb
WHERE code = 'multi-source-clean-dedup' AND etl_steps_template = '[]'::jsonb;

UPDATE ai_governance_skill
SET supported_modalities = '["tabular"]'::jsonb,
    etl_steps_template = '[
      {"id":"s1","op":"clean_text","title":"清理空白与空值占位符","enabled":true,"params":{"trim":true,"collapse_whitespace":true,"normalize_null_tokens":true}},
      {"id":"s2","op":"mdm_entity_merge","title":"受试者实体对齐与黄金记录融合","enabled":true,"params":{"entity_key_field":"subject_id","conflict_strategy":"latest_non_null","normalize_case":"upper"}}
    ]'::jsonb
WHERE code = 'mdm-subject-golden-record' AND etl_steps_template = '[]'::jsonb;

UPDATE ai_governance_skill
SET supported_modalities = '["tabular"]'::jsonb,
    etl_steps_template = '[
      {"id":"s1","op":"clean_text","title":"清理设备字段空白","enabled":true,"params":{"trim":true,"collapse_whitespace":true,"normalize_null_tokens":true}},
      {"id":"s2","op":"mdm_entity_merge","title":"科研设备主数据融合","enabled":true,"params":{"entity_key_field":"device_id","conflict_strategy":"most_complete","normalize_case":"upper"}}
    ]'::jsonb
WHERE code = 'mdm-device-registry-harmonize' AND etl_steps_template = '[]'::jsonb;

UPDATE ai_governance_skill
SET supported_modalities = '["tabular","text","image","audio","video","multimodal"]'::jsonb,
    etl_steps_template = '[
      {"id":"s1","op":"clean_text","title":"统一空白与缺失占位符","enabled":true,"params":{"trim":true,"collapse_whitespace":true,"normalize_null_tokens":true}},
      {"id":"s2","op":"filter_rows","title":"剔除全空无效记录","enabled":true,"params":{"drop_empty_rows":true}},
      {"id":"s3","op":"deduplicate","title":"跨源去重","enabled":true,"params":{"keys":[],"keep":"first"}}
    ]'::jsonb
WHERE code = 'ai4s-anomaly-missing-repair' AND etl_steps_template = '[]'::jsonb;

-- 4. Seed 4 platform-shared multimodal ETL skills into the first workspace
DO $$
DECLARE
    first_ws_id bigint;
    admin_id bigint;
BEGIN
    SELECT id INTO first_ws_id FROM workspace ORDER BY id LIMIT 1;
    SELECT id INTO admin_id FROM app_user WHERE is_platform_admin = true AND status = 'ACTIVE' ORDER BY id LIMIT 1;

    IF first_ws_id IS NOT NULL THEN
        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, supported_modalities, etl_steps_template,
            recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'etl-text-corpus-curate',
            '文本语料清洗切块与脱敏标签化',
            '多模态对齐',
            'DERIVED_DATASET',
            'PLATFORM',
            1,
            'PUBLISHED',
            '文本语料,ETL,切块,PII脱敏,AI打标',
            '面向科研文献、实验日志与 Markdown 报告，执行文本清洗切块、敏感信息脱敏、去重与 AI 语义标签提取，输出标准 JSONL 语料。',
            E'# 文本语料清洗切块与脱敏标签化\n\n## 适用模态\n- `text` / `tabular`\n\n## 加工流程\n1. **文本切块与降噪**：按设定字符窗口切分长文档并剔除过短碎片。\n2. **PII 敏感脱敏**：自动识别并脱敏手机号、邮箱与 18 位身份证号。\n3. **内容去重**：按标准化正文去除重复语料。\n4. **AI 摘要与打标**：调用大模型提炼关键词与主题分类。',
            '{"output_format":"jsonl"}'::jsonb,
            '["text","tabular"]'::jsonb,
            '[
              {"id":"s1","op":"text_chunk_clean","title":"文本降噪与智能切块","enabled":true,"params":{"source_field":"content","chunk_size":1000,"overlap":100,"min_length":20,"strip_html":true}},
              {"id":"s2","op":"pii_mask","title":"敏感信息自动脱敏","enabled":true,"params":{"fields":[],"mask_phone":true,"mask_email":true,"mask_id_card":true}},
              {"id":"s3","op":"deduplicate","title":"正文去重","enabled":true,"params":{"keys":["content"],"keep":"first"}},
              {"id":"s4","op":"llm_extract_tag","title":"AI 自动主题打标","enabled":true,"params":{"source_field":"content","target_tag_field":"ai_tags","instruction":"提取 2-4 个核心科学主题标签"}}
            ]'::jsonb,
            'multimodal_etl_engine',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;

        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, supported_modalities, etl_steps_template,
            recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'etl-image-quality-dedup',
            '图像质量筛选去重与多模态对齐',
            '多模态对齐',
            'DERIVED_DATASET',
            'PLATFORM',
            1,
            'PUBLISHED',
            '图像治理,ETL,去重,分辨率筛选,多模态对齐',
            '自动过滤损坏或低分辨率图像，按 SHA-256 哈希去重，并与结构化标注按 sample_id 或文件名对齐，零拷贝关联原图资产。',
            E'# 图像质量筛选去重与多模态对齐\n\n## 适用模态\n- `image` / `multimodal`\n\n## 加工流程\n1. **图像质检筛选**：过滤低分辨率、损坏或极端长宽比图像。\n2. **哈希去重**：依据 SHA-256 去除完全重复图像资产。\n3. **多模态对齐**：将图像元数据与标注表按 `sample_id` 关联绑定。',
            '{"output_format":"jsonl"}'::jsonb,
            '["image","multimodal"]'::jsonb,
            '[
              {"id":"s1","op":"image_quality_filter","title":"过滤低分与异常图像","enabled":true,"params":{"min_width":128,"min_height":128,"allowed_formats":["png","jpeg","webp","gif","tiff"],"max_aspect_ratio":4.0,"drop_corrupted":true}},
              {"id":"s2","op":"deduplicate","title":"图像哈希去重","enabled":true,"params":{"keys":["sha256"],"keep":"first"}},
              {"id":"s3","op":"multimodal_align","title":"图文样本对齐","enabled":true,"params":{"join_key":"sample_id","fallback_by_stem":true,"keep_unmatched":true}}
            ]'::jsonb,
            'multimodal_etl_engine',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;

        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, supported_modalities, etl_steps_template,
            recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'etl-audio-video-curate',
            '音视频时长质检与去重入湖',
            '多模态对齐',
            'DERIVED_DATASET',
            'PLATFORM',
            1,
            'PUBLISHED',
            '音频,视频,ETL,时长质检,去重',
            '筛选有效时长与采样率合格的音频/视频文件，去除重复文件并输出规范 JSONL 索引清单，原件零拷贝关联。',
            E'# 音视频时长质检与去重入湖\n\n## 适用模态\n- `audio` / `video` / `multimodal`\n\n## 加工流程\n1. **音视频质检**：过滤过短、过长或采样率过低的媒体文件。\n2. **哈希去重**：基于 SHA-256 消除重复媒体。\n3. **索引输出**：生成标准化 JSONL 索引并保留合格媒体原件链接。',
            '{"output_format":"jsonl"}'::jsonb,
            '["audio","video","multimodal"]'::jsonb,
            '[
              {"id":"s1","op":"audio_video_filter","title":"音视频时长与采样率质检","enabled":true,"params":{"min_duration_sec":0.5,"max_duration_sec":3600,"min_sample_rate":8000,"allowed_formats":[]}},
              {"id":"s2","op":"deduplicate","title":"媒体哈希去重","enabled":true,"params":{"keys":["sha256"],"keep":"first"}}
            ]'::jsonb,
            'multimodal_etl_engine',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;

        INSERT INTO ai_governance_skill(
            workspace_id, code, name, category, applicable_mode, visibility, version, state,
            tags, summary, skill_md, pipeline_template, supported_modalities, etl_steps_template,
            recommended_provider, created_by, updated_by
        ) VALUES (
            first_ws_id,
            'etl-tabular-pii-standardize',
            '表格数据清洗脱敏与字典标准化',
            '数据清洗',
            'DERIVED_DATASET',
            'PLATFORM',
            1,
            'PUBLISHED',
            '表格,ETL,PII脱敏,字典标准化,缺失值填充',
            '面向业务台账、临床队列与实验记录表，执行空白清理、空行过滤、敏感字段脱敏、缺失值填充与去重，显著提升数据质量评分。',
            E'# 表格数据清洗脱敏与字典标准化\n\n## 适用模态\n- `tabular`\n\n## 加工流程\n1. **文本规范清理**：去掉首尾空白、折叠多空格、统一 null/N/A 占位符。\n2. **过滤空行**：移除全空无效记录。\n3. **PII 敏感脱敏**：识别并脱敏手机号、邮箱与身份证号。\n4. **缺失值填充**：对数值或分类字段执行稳健填充。\n5. **记录去重**：保留唯一高质量观测。',
            '{"output_format":"csv"}'::jsonb,
            '["tabular"]'::jsonb,
            '[
              {"id":"s1","op":"clean_text","title":"清理空白与占位空值","enabled":true,"params":{"trim":true,"collapse_whitespace":true,"normalize_null_tokens":true}},
              {"id":"s2","op":"filter_rows","title":"过滤全空行","enabled":true,"params":{"drop_empty_rows":true}},
              {"id":"s3","op":"pii_mask","title":"PII 敏感信息脱敏","enabled":true,"params":{"fields":[],"mask_phone":true,"mask_email":true,"mask_id_card":true}},
              {"id":"s4","op":"fill_missing","title":"缺失值统一填充","enabled":true,"params":{"field_defaults":{},"strategy":"none"}},
              {"id":"s5","op":"deduplicate","title":"记录去重","enabled":true,"params":{"keys":[],"keep":"first"}}
            ]'::jsonb,
            'multimodal_etl_engine',
            admin_id,
            admin_id
        ) ON CONFLICT (workspace_id, code) DO NOTHING;
    END IF;
END $$;
