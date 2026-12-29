package io.harnessdg.ai.etl;

import java.util.*;

public final class EtlOperatorCatalog {
    private EtlOperatorCatalog() {}

    public record OperatorDef(
            String op,
            String name,
            String category,
            List<String> modalities,
            String description,
            Map<String, Object> defaultParams,
            Map<String, Object> paramSchema
    ) {}

    public record RecipeDef(
            String key,
            String name,
            String description,
            String jobType,
            String outputFormat,
            List<String> modalities,
            String defaultGoal,
            List<Map<String, Object>> steps
    ) {}

    private static final List<OperatorDef> OPERATORS = List.of(
            new OperatorDef("rename_align", "列名语义对齐", "结构规范",
                    List.of("tabular", "multimodal"),
                    "将不同来源数据集的同义列名映射为统一标准字段名（如 participant_id → subject_id）。",
                    Map.of("mappings", Map.of()),
                    Map.of("mappings", "json_map: {原列名: 标准列名}")),
            new OperatorDef("clean_text", "空白与空值清洗", "通用清洗",
                    List.of("tabular", "text", "multimodal"),
                    "裁剪首尾空白、折叠连续空格，并将 N/A、null、- 等占位符统一归一化为空值。",
                    Map.of("fields", List.of(), "trim", true, "collapse_whitespace", true, "normalize_null_tokens", true),
                    Map.of("fields", "fields: 留空表示全部文本字段", "trim", "boolean", "collapse_whitespace", "boolean", "normalize_null_tokens", "boolean")),
            new OperatorDef("filter_rows", "条件与空行过滤", "通用清洗",
                    List.of("tabular", "text", "image", "audio", "video", "multimodal"),
                    "剔除全空无效记录或按指定字段条件筛选高质量数据。",
                    Map.of("drop_empty_rows", true, "field", "", "op", "not_null", "value", ""),
                    Map.of("drop_empty_rows", "boolean", "field", "string", "op", "eq|neq|contains|gt|gte|lt|lte|not_null|is_null", "value", "string")),
            new OperatorDef("deduplicate", "智能去重", "质量提升",
                    List.of("tabular", "text", "image", "audio", "video", "multimodal"),
                    "按业务主键、正文内容或文件 SHA-256 哈希去重，消除重复记录与重复媒体。",
                    Map.of("keys", List.of(), "keep", "first"),
                    Map.of("keys", "fields: 去重键（留空则按整行/sha256）", "keep", "first|last")),
            new OperatorDef("fill_missing", "缺失值填充", "质量提升",
                    List.of("tabular"),
                    "对缺失单元格按指定默认值、均值或众数执行稳健填充。",
                    Map.of("field_defaults", Map.of(), "strategy", "none", "fields", List.of()),
                    Map.of("strategy", "none|mean|mode", "fields", "fields", "field_defaults", "json_map: {字段名: 默认值}")),
            new OperatorDef("dict_normalize", "字典编码标准化", "标准合规",
                    List.of("tabular", "multimodal"),
                    "依据工作区已发布的数据字典，将中文显示名或别名自动转换为标准字典编码。",
                    Map.of("field_dicts", Map.of()),
                    Map.of("field_dicts", "json_map: {字段名: 字典编码}")),
            new OperatorDef("pii_mask", "敏感信息脱敏 (PII)", "安全合规",
                    List.of("tabular", "text", "multimodal"),
                    "自动识别并脱敏手机号、电子邮箱、18 位身份证号及指定的敏感字段。",
                    Map.of("fields", List.of(), "mask_phone", true, "mask_email", true, "mask_id_card", true),
                    Map.of("fields", "fields: 留空扫描全部文本字段", "mask_phone", "boolean", "mask_email", "boolean", "mask_id_card", "boolean")),
            new OperatorDef("derive_field", "衍生字段与公式", "特征加工",
                    List.of("tabular", "text", "image", "audio", "video", "multimodal"),
                    "基于规则拼接模板、提取字符长度或大小写标准化生成新字段。",
                    Map.of("target_field", "derived_value", "source_field", "", "transform", "upper", "template", ""),
                    Map.of("target_field", "string", "source_field", "string", "transform", "upper|lower|length|word_count|template", "template", "string: 如 {a}-{b}")),
            new OperatorDef("text_chunk_clean", "文本降噪与切块", "文本模态",
                    List.of("text", "multimodal"),
                    "去除 HTML 标签与冗余换行，按窗口大小与重叠度切分长文本并过滤过短碎片。",
                    Map.of("source_field", "content", "chunk_size", 1000, "overlap", 100, "min_length", 20, "strip_html", true),
                    Map.of("source_field", "string", "chunk_size", "number", "overlap", "number", "min_length", "number", "strip_html", "boolean")),
            new OperatorDef("llm_extract_tag", "AI 语义摘要与打标", "文本模态",
                    List.of("text", "tabular", "multimodal"),
                    "调用大模型（DeepSeek）基于正文内容提炼关键词标签与主题分类，不可用时自动平滑回退规则。",
                    Map.of("source_field", "content", "target_tag_field", "ai_tags", "instruction", "提取 2-4 个核心科学主题标签"),
                    Map.of("source_field", "string", "target_tag_field", "string", "instruction", "string")),
            new OperatorDef("image_quality_filter", "图像分辨率与质量筛选", "图像模态",
                    List.of("image", "multimodal"),
                    "过滤损坏文件、低分辨率图像、非法格式及极端长宽比图像，保留合格原图零拷贝关联。",
                    Map.of("min_width", 128, "min_height", 128, "allowed_formats", List.of("png", "jpeg", "webp", "gif", "tiff"), "max_aspect_ratio", 4.0, "drop_corrupted", true),
                    Map.of("min_width", "number", "min_height", "number", "allowed_formats", "list", "max_aspect_ratio", "number", "drop_corrupted", "boolean")),
            new OperatorDef("audio_video_filter", "音视频时长与采样率质检", "音视频模态",
                    List.of("audio", "video", "multimodal"),
                    "按有效时长范围、最小采样率与允许格式筛选音视频资产，原件零拷贝关联。",
                    Map.of("min_duration_sec", 0.5, "max_duration_sec", 3600.0, "min_sample_rate", 8000, "allowed_formats", List.of()),
                    Map.of("min_duration_sec", "number", "max_duration_sec", "number", "min_sample_rate", "number", "allowed_formats", "list")),
            new OperatorDef("multimodal_align", "多模态样本对齐关联", "多模态融合",
                    List.of("multimodal", "image", "audio", "video", "text", "tabular"),
                    "按 sample_id 或文件主干名将结构化标注与图像/音视频/文本资产对齐为统一多模态训练样本。",
                    Map.of("join_key", "sample_id", "fallback_by_stem", true, "keep_unmatched", true),
                    Map.of("join_key", "string", "fallback_by_stem", "boolean", "keep_unmatched", "boolean")),
            new OperatorDef("mdm_entity_merge", "主数据实体融合 (MDM)", "主数据建模",
                    List.of("tabular", "multimodal"),
                    "按实体主键跨源合并冲突属性，支持最新非空、先入非空与最完整记录优先策略。",
                    Map.of("entity_key_field", "subject_id", "conflict_strategy", "latest_non_null", "normalize_case", "upper"),
                    Map.of("entity_key_field", "string", "conflict_strategy", "latest_non_null|first_non_null|most_complete", "normalize_case", "none|upper|lower"))
    );

    private static final Map<String, OperatorDef> OP_MAP;
    static {
        Map<String, OperatorDef> m = new LinkedHashMap<>();
        for (OperatorDef d : OPERATORS) m.put(d.op(), d);
        OP_MAP = Collections.unmodifiableMap(m);
    }

    private static final List<RecipeDef> RECIPES = List.of(
            new RecipeDef("tabular_clean_dedup", "表格清洗去重", "快速清理空白、占位空值、空行与重复观测记录",
                    "DERIVED_DATASET", "csv", List.of("tabular"),
                    "清理空白与异常占位符，剔除全空无效记录并完成智能去重",
                    List.of(
                            step("s1", "clean_text", "清理空白与占位空值", Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)),
                            step("s2", "filter_rows", "过滤全空记录", Map.of("drop_empty_rows", true)),
                            step("s3", "deduplicate", "记录去重", Map.of("keys", List.of(), "keep", "first"))
                    )),
            new RecipeDef("mdm_golden_merge", "主数据实体融合", "绑定 MDM 模型规范，跨源去重对齐生成黄金主数据",
                    "MASTER_DATA", "csv", List.of("tabular"),
                    "按主数据模型对齐同义词字段，归一化主键并消解跨源属性冲突",
                    List.of(
                            step("s1", "clean_text", "清理字段空白与占位符", Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)),
                            step("s2", "mdm_entity_merge", "实体主键对齐与冲突融合", Map.of("entity_key_field", "subject_id", "conflict_strategy", "latest_non_null", "normalize_case", "upper"))
                    )),
            new RecipeDef("tabular_pii_dict", "台账脱敏与字典规范", "一键完成 PII 脱敏、缺失值稳健填充与数据字典标准化",
                    "DERIVED_DATASET", "csv", List.of("tabular"),
                    "自动脱敏手机号/邮箱/身份证号，填充缺失值并按字典编码标准化",
                    List.of(
                            step("s1", "clean_text", "清理空白与占位空值", Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)),
                            step("s2", "filter_rows", "剔除全空无效记录", Map.of("drop_empty_rows", true)),
                            step("s3", "pii_mask", "PII 敏感信息脱敏", Map.of("fields", List.of(), "mask_phone", true, "mask_email", true, "mask_id_card", true)),
                            step("s4", "fill_missing", "缺失值统一填充", Map.of("field_defaults", Map.of(), "strategy", "mode")),
                            step("s5", "deduplicate", "记录去重", Map.of("keys", List.of(), "keep", "first"))
                    )),
            new RecipeDef("text_corpus_curate", "文本语料切块打标", "将科研文本与报告清洗切块、脱敏、去重并自动 AI 打标",
                    "DERIVED_DATASET", "jsonl", List.of("text"),
                    "对长文本去噪切块、脱敏敏感信息、去重并由 AI 提取主题标签",
                    List.of(
                            step("s1", "text_chunk_clean", "文本降噪与智能切块", Map.of("source_field", "content", "chunk_size", 1000, "overlap", 100, "min_length", 20, "strip_html", true)),
                            step("s2", "pii_mask", "敏感信息自动脱敏", Map.of("fields", List.of("content"), "mask_phone", true, "mask_email", true, "mask_id_card", true)),
                            step("s3", "deduplicate", "语料内容去重", Map.of("keys", List.of("content"), "keep", "first")),
                            step("s4", "llm_extract_tag", "AI 自动提取主题标签", Map.of("source_field", "content", "target_tag_field", "ai_tags", "instruction", "提取 2-4 个核心科学主题标签"))
                    )),
            new RecipeDef("image_quality_curate", "图像质检去重", "自动剔除低分辨率/损坏图像，并按 SHA-256 去重保留原图",
                    "DERIVED_DATASET", "jsonl", List.of("image"),
                    "过滤低分辨率与损坏图像，去除重复图像并输出标准 JSONL 清单",
                    List.of(
                            step("s1", "image_quality_filter", "过滤低分辨率与异常图像", Map.of("min_width", 128, "min_height", 128, "allowed_formats", List.of("png", "jpeg", "webp", "gif", "tiff"), "max_aspect_ratio", 4.0, "drop_corrupted", true)),
                            step("s2", "deduplicate", "图像 SHA-256 哈希去重", Map.of("keys", List.of("sha256"), "keep", "first"))
                    )),
            new RecipeDef("multimodal_align_pack", "多模态对齐入湖", "联合清洗表格、文本与媒体文件，按样本 ID 对齐输出训练索引",
                    "DERIVED_DATASET", "jsonl", List.of("tabular", "text", "image", "audio", "video", "multimodal"),
                    "对表格、文本与媒体执行联合质检脱敏并按 sample_id 对齐生成多模态索引",
                    List.of(
                            step("s1", "clean_text", "清理空白与异常占位符", Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)),
                            step("s2", "pii_mask", "敏感信息自动脱敏", Map.of("fields", List.of(), "mask_phone", true, "mask_email", true, "mask_id_card", true)),
                            step("s3", "image_quality_filter", "图像分辨率与质量筛选", Map.of("min_width", 128, "min_height", 128, "allowed_formats", List.of("png", "jpeg", "webp", "gif", "tiff"), "max_aspect_ratio", 4.0, "drop_corrupted", true)),
                            step("s4", "audio_video_filter", "音视频时长与采样率质检", Map.of("min_duration_sec", 0.5, "max_duration_sec", 3600.0, "min_sample_rate", 8000, "allowed_formats", List.of())),
                            step("s5", "deduplicate", "跨模态去重", Map.of("keys", List.of(), "keep", "first")),
                            step("s6", "multimodal_align", "多模态样本对齐", Map.of("join_key", "sample_id", "fallback_by_stem", true, "keep_unmatched", true))
                    ))
    );

    public static Map<String, Object> step(String id, String op, String title, Map<String, Object> params) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("op", op);
        m.put("title", title);
        m.put("enabled", true);
        m.put("params", new LinkedHashMap<>(params));
        return m;
    }

    public static Set<String> validOps() {
        return OP_MAP.keySet();
    }

    public static OperatorDef getOperator(String op) {
        return OP_MAP.get(op);
    }

    public static List<OperatorDef> operators() {
        return OPERATORS;
    }

    public static List<RecipeDef> recipes() {
        return RECIPES;
    }

    public static RecipeDef getRecipe(String key) {
        if (key == null || key.isBlank()) return null;
        return RECIPES.stream().filter(r -> r.key().equals(key)).findFirst().orElse(null);
    }

    public static Map<String, Object> catalogPayload() {
        var ops = OPERATORS.stream().map(d -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("op", d.op());
            m.put("name", d.name());
            m.put("category", d.category());
            m.put("modalities", d.modalities());
            m.put("description", d.description());
            m.put("default_params", d.defaultParams());
            m.put("param_schema", d.paramSchema());
            return (Map<String, Object>) m;
        }).toList();
        var recs = RECIPES.stream().map(r -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("key", r.key());
            m.put("name", r.name());
            m.put("description", r.description());
            m.put("job_type", r.jobType());
            m.put("output_format", r.outputFormat());
            m.put("modalities", r.modalities());
            m.put("default_goal", r.defaultGoal());
            m.put("steps", r.steps());
            return (Map<String, Object>) m;
        }).toList();
        return Map.of("operators", ops, "recipes", recs);
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> sanitizeSteps(Object rawSteps) {
        if (!(rawSteps instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        int idx = 1;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String op = Objects.toString(m.get("op"), "").strip();
            OperatorDef def = OP_MAP.get(op);
            if (def == null) continue;
            String id = Objects.toString(m.get("id"), "").strip();
            if (id.isEmpty()) id = "s" + idx;
            String title = Objects.toString(m.get("title"), "").strip();
            if (title.isEmpty()) title = def.name();
            boolean enabled = !(m.get("enabled") instanceof Boolean b) || b;
            Map<String, Object> params = new LinkedHashMap<>(def.defaultParams());
            if (m.get("params") instanceof Map<?, ?> pm) {
                for (var e : pm.entrySet()) {
                    params.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
            var clean = new LinkedHashMap<String, Object>();
            clean.put("id", id);
            clean.put("op", op);
            clean.put("title", title);
            clean.put("enabled", enabled);
            clean.put("params", params);
            out.add(clean);
            idx++;
            if (out.size() >= 25) break;
        }
        return out;
    }
}
