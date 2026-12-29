package io.harnessdg.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.repository.MasterDataModelRepository;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.LlmService;
import io.harnessdg.common.spi.WorkspaceSeedContributor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class MasterDataModelService implements WorkspaceSeedContributor {
    private static final Set<String> VALID_TYPES = Set.of("string", "integer", "float", "boolean", "date", "datetime", "json");
    private static final Set<String> VALID_STRATEGIES = Set.of("latest_non_null", "first_non_null", "most_complete");

    private final MasterDataModelRepository repo;
    private final AuthService auth;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final LlmService llm;

    public MasterDataModelService(MasterDataModelRepository repo, AuthService auth, AuditService audit,
                                  ObjectMapper mapper, LlmService llm) {
        this.repo = repo;
        this.auth = auth;
        this.audit = audit;
        this.mapper = mapper;
        this.llm = llm;
    }

    @Override
    public void onWorkspaceCreated(long workspaceId, Long creatorId) {
        seedDefaultModels(workspaceId, creatorId);
    }

    private String toJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Object parseJson(Object raw, Object fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Map<?, ?> || raw instanceof List<?>) return raw;
        try {
            return mapper.readValue(raw.toString(), Object.class);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean canManage(Set<String> roles) {
        return roles.contains("editor") || roles.contains("dict_admin") || roles.contains("reviewer");
    }

    private void requireManager(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canManage(roles)) {
            throw new ApiError(403, "FORBIDDEN", "需要 editor / dict_admin / reviewer 权限以维护主数据模型");
        }
    }

    @Transactional
    public void seedDefaultModels(long wid, Long creatorId) {
        seedOne(wid, creatorId, "subject_master", "受试者标准主数据模型", "subject", "subject_id",
                "面向临床队列、认知实验与生物医学研究的受试者黄金主数据规范。",
                List.of(
                        attr("subject_id", "受试者唯一标识", "string", true, true, List.of("participant_id", "patient_id", "sub_id", "sample_id"), "跨队列全局唯一受试者编号"),
                        attr("age", "年龄", "integer", false, false, List.of("patient_age", "years"), "入组时周岁年龄"),
                        attr("sex", "性别", "string", false, false, List.of("gender"), "受试者性别编码"),
                        attr("cohort", "所属队列", "string", false, false, List.of("group", "cohort_name"), "研究队列或实验分组标识"),
                        attr("site_code", "中心编码", "string", false, false, List.of("center", "hospital_code", "site"), "入组中心编码"),
                        attr("diagnosis", "基线诊断/标签", "string", false, false, List.of("label", "group_label", "condition"), "基线诊断或表型分组"),
                        attr("enrolled_at", "入组日期", "date", false, false, List.of("enroll_date", "visit_date"), "首次入组或建档日期")
                ));
        seedOne(wid, creatorId, "device_master", "科研设备标准主数据模型", "device", "device_id",
                "面向实验室仪器、观测台站传感器与采集终端的黄金设备主数据规范。",
                List.of(
                        attr("device_id", "设备唯一标识", "string", true, true, List.of("instrument_id", "sensor_id", "equipment_id", "asset_id"), "跨平台全局唯一设备编号"),
                        attr("device_name", "设备名称", "string", false, false, List.of("instrument_name", "name"), "设备标准名称"),
                        attr("model", "型号规格", "string", false, false, List.of("device_model", "spec"), "厂商产品型号"),
                        attr("vendor", "生产厂商", "string", false, false, List.of("manufacturer", "brand"), "设备制造商名称"),
                        attr("category", "设备类别", "string", false, false, List.of("device_type", "type"), "设备分类"),
                        attr("location", "部署位置/站点", "string", false, false, List.of("site", "lab_room", "station"), "实验室或台站位置"),
                        attr("calibration_date", "最近校准日期", "date", false, false, List.of("last_calibrated", "calibrated_at"), "最近计量校准日期"),
                        attr("status", "运行状态", "string", false, false, List.of("device_status", "state"), "在用/维护/停用")
                ));
    }

    private void seedOne(long wid, Long creatorId, String code, String name, String domain, String keyField,
                         String desc, List<Map<String, Object>> attrs) {
        if (repo.countModelByCode(wid, code) > 0) return;
        long mid = repo.insertModel(wid, code, name, domain, keyField, desc, creatorId);
        String matching = toJson(Map.of("trim_whitespace", true, "normalize_case", "upper", "duplicate_action", "merge"));
        String survivorship = toJson(Map.of("default_strategy", "latest_non_null", "field_strategies", Map.of()));
        String quality = toJson(Map.of("require_entity_key", true, "max_null_rate", 0.5));
        String attrsJson = toJson(attrs);
        String digest = sha256Hex(code + ":v1:" + keyField + ":" + attrsJson);
        repo.insertPublishedVersion(mid, 1, keyField, attrsJson, matching, survivorship, quality, "系统预置模型 v1", digest, creatorId);
    }

    private static Map<String, Object> attr(String name, String label, String dataType, boolean isKey,
                                            boolean required, List<String> aliases, String description) {
        var m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("label", label);
        m.put("data_type", dataType);
        m.put("is_key", isKey);
        m.put("required", required);
        m.put("dict_code", "");
        m.put("aliases", aliases);
        m.put("description", description);
        return m;
    }

    private Map<String, Object> normalizeVersion(Map<String, Object> raw) {
        var out = new LinkedHashMap<>(raw);
        out.put("attributes", parseJson(out.get("attributes"), List.of()));
        out.put("matching_rules", parseJson(out.get("matching_rules"), Map.of()));
        out.put("survivorship_rules", parseJson(out.get("survivorship_rules"), Map.of()));
        out.put("quality_rules", parseJson(out.get("quality_rules"), Map.of()));
        return out;
    }

    public List<Map<String, Object>> listModels(Principal actor, long wid) {
        return listModels(actor, wid, "");
    }

    public List<Map<String, Object>> listModels(Principal actor, long wid, String q) {
        auth.requireWorkspaceMember(actor, wid);
        String kw = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        return repo.listModels(wid).stream().map(raw -> {
            var m = new LinkedHashMap<>(raw);
            Object attrObj = m.get("published_attributes") != null ? m.get("published_attributes") : m.get("draft_attributes");
            Object parsed = parseJson(attrObj, List.of());
            m.put("attribute_count", parsed instanceof List<?> l ? l.size() : 0);
            m.put("published_attributes", parseJson(m.get("published_attributes"), List.of()));
            m.remove("draft_attributes");
            return (Map<String, Object>) m;
        }).filter(m -> {
            if (kw.isEmpty()) return true;
            String hay = (Objects.toString(m.get("name"), "") + " "
                    + Objects.toString(m.get("code"), "") + " "
                    + Objects.toString(m.get("master_domain"), "") + " "
                    + Objects.toString(m.get("entity_key_field"), "") + " "
                    + Objects.toString(m.get("description"), "")).toLowerCase(Locale.ROOT);
            return hay.contains(kw);
        }).toList();
    }

    public Map<String, Object> getModel(Principal actor, long wid, long mid) {
        auth.requireWorkspaceMember(actor, wid);
        var model = repo.findModelWithOwner(mid, wid);
        var versions = repo.listModelVersions(mid).stream().map(this::normalizeVersion).toList();
        var datasets = repo.listBoundDatasets(wid, mid);
        var jobs = repo.listBoundJobs(wid, mid);
        var out = new LinkedHashMap<String, Object>();
        out.put("model", model);
        out.put("versions", versions);
        out.put("datasets", datasets);
        out.put("jobs", jobs);
        return out;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> createModel(Principal actor, long wid, Map<String, Object> body) {
        requireManager(actor, wid);
        String code = Card.clean(Objects.toString(body.get("code"), ""), 64).toLowerCase(Locale.ROOT);
        String name = Card.clean(Objects.toString(body.get("name"), ""), 120);
        String domain = Card.clean(Objects.toString(body.get("master_domain"), ""), 64);
        String keyField = Card.clean(Objects.toString(body.get("entity_key_field"), ""), 64);
        String desc = Card.clean(Objects.toString(body.get("description"), ""), 1000);
        check(code.matches("[a-z][a-z0-9_-]{1,63}"), "模型编码需以小写字母开头，仅含小写字母/数字/下划线/短横线，长度 2–64");
        check(!name.isEmpty(), "请输入主数据模型名称");
        check(!domain.isEmpty(), "请选择主数据主题域");
        check(keyField.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"), "实体主键字段名无效");

        if (repo.countModelByCode(wid, code) > 0) {
            throw new ApiError(409, "MODEL_CODE_EXISTS", "模型编码已存在：" + code);
        }

        List<Map<String, Object>> attrs = body.get("attributes") instanceof List<?> list && !list.isEmpty()
                ? validateAttributes((List<Map<String, Object>>) list, keyField)
                : List.of(attr(keyField, name + "主键", "string", true, true, List.of(), "唯一实体标识主键字段"));

        long mid = repo.insertModel(wid, code, name, domain, keyField, desc, actor.userId());
        String matching = toJson(body.get("matching_rules") instanceof Map<?, ?> m ? m
                : Map.of("trim_whitespace", true, "normalize_case", "upper", "duplicate_action", "merge"));
        String survivorship = toJson(body.get("survivorship_rules") instanceof Map<?, ?> s ? s
                : Map.of("default_strategy", "latest_non_null", "field_strategies", Map.of()));
        String quality = toJson(body.get("quality_rules") instanceof Map<?, ?> q ? q
                : Map.of("require_entity_key", true, "max_null_rate", 0.5));
        String attrsJson = toJson(attrs);
        String digest = sha256Hex(code + ":v1:" + keyField + ":" + attrsJson + ":" + matching + ":" + survivorship + ":" + quality);
        long vid = repo.insertDraftVersion(mid, 1, keyField, attrsJson, matching, survivorship, quality, "初始草稿", digest, actor.userId());

        audit.record(wid, null, null, actor, "mdm_model_create", "master_data_model",
                String.valueOf(mid), null, "SUCCESS", code + " · " + name, Map.of("version_id", vid, "domain", domain));
        return getModel(actor, wid, mid);
    }

    @Transactional
    public Map<String, Object> updateModelMeta(Principal actor, long wid, long mid, Map<String, Object> body) {
        requireManager(actor, wid);
        var model = repo.lockModel(mid, wid);
        String name = body.containsKey("name") ? Card.clean(Objects.toString(body.get("name"), ""), 120) : (String) model.get("name");
        check(!name.isEmpty(), "模型名称不能为空");
        String desc = body.containsKey("description") ? Card.clean(Objects.toString(body.get("description"), ""), 1000) : (String) model.get("description");
        String status = body.containsKey("status") ? Objects.toString(body.get("status"), "ACTIVE").toUpperCase(Locale.ROOT) : (String) model.get("status");
        check(Set.of("ACTIVE", "DEPRECATED").contains(status), "模型状态无效");
        repo.updateModelMeta(mid, name, desc, status);
        audit.record(wid, null, null, actor, "mdm_model_save", "master_data_model",
                String.valueOf(mid), null, "SUCCESS", model.get("code") + " 元信息更新", Map.of("status", status));
        return getModel(actor, wid, mid);
    }

    public static List<Map<String, Object>> validateAttributes(List<Map<String, Object>> rawAttrs, String keyField) {
        check(!rawAttrs.isEmpty(), "主数据模型至少需定义 1 个属性");
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        boolean hasKey = false;
        for (var raw : rawAttrs) {
            String name = Card.clean(Objects.toString(raw.get("name"), ""), 64);
            check(name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"), "属性字段名无效：" + name);
            check(seen.add(name), "属性字段名重复：" + name);
            String label = Card.clean(Objects.toString(raw.get("label"), name), 80);
            String type = Objects.toString(raw.get("data_type"), "string").strip().toLowerCase(Locale.ROOT);
            check(VALID_TYPES.contains(type), "属性类型无效：" + type);
            boolean isKey = Boolean.TRUE.equals(raw.get("is_key")) || name.equals(keyField);
            if (name.equals(keyField)) hasKey = true;
            boolean required = isKey || Boolean.TRUE.equals(raw.get("required"));
            String dictCode = Card.clean(Objects.toString(raw.get("dict_code"), ""), 64);
            String description = Card.clean(Objects.toString(raw.get("description"), ""), 300);
            List<String> aliases = new ArrayList<>();
            Object rawAliases = raw.get("aliases");
            if (rawAliases instanceof List<?> al) {
                for (Object a : al) {
                    String s = Card.clean(String.valueOf(a), 64);
                    if (!s.isEmpty() && !s.equals(name) && !aliases.contains(s)) aliases.add(s);
                }
            } else if (rawAliases instanceof String s && !s.isBlank()) {
                for (String p : s.split("[,，;|]")) {
                    String t = Card.clean(p, 64);
                    if (!t.isEmpty() && !t.equals(name) && !aliases.contains(t)) aliases.add(t);
                }
            }
            var clean = new LinkedHashMap<String, Object>();
            clean.put("name", name);
            clean.put("label", label);
            clean.put("data_type", type);
            clean.put("is_key", isKey);
            clean.put("required", required);
            clean.put("dict_code", dictCode);
            clean.put("aliases", aliases);
            clean.put("description", description);
            out.add(clean);
        }
        check(hasKey, "属性列表中必须包含实体主键字段：" + keyField);
        return out;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> saveVersionDraft(Principal actor, long wid, long mid, long vid, Map<String, Object> body) {
        requireManager(actor, wid);
        var model = repo.lockModel(mid, wid);
        var ver = repo.lockVersion(vid, mid);
        check("DRAFT".equals(ver.get("state")), "仅草稿版本可编辑，已发布版本请先派生新版本");

        String keyField = body.containsKey("entity_key_field")
                ? Card.clean(Objects.toString(body.get("entity_key_field"), ""), 64)
                : (String) ver.get("entity_key_field");
        check(keyField.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"), "实体主键字段名无效");

        List<Map<String, Object>> attrs = body.get("attributes") instanceof List<?> list
                ? validateAttributes((List<Map<String, Object>>) list, keyField)
                : (List<Map<String, Object>>) parseJson(ver.get("attributes"), List.of());

        Map<String, Object> matching = body.get("matching_rules") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>((Map<String, Object>) parseJson(ver.get("matching_rules"), Map.of()));
        Map<String, Object> survivorship = body.get("survivorship_rules") instanceof Map<?, ?> s
                ? new LinkedHashMap<>((Map<String, Object>) s)
                : new LinkedHashMap<>((Map<String, Object>) parseJson(ver.get("survivorship_rules"), Map.of()));
        String defStrat = Objects.toString(survivorship.getOrDefault("default_strategy", "latest_non_null"), "latest_non_null");
        check(VALID_STRATEGIES.contains(defStrat), "默认冲突融合策略无效：" + defStrat);
        Map<String, Object> quality = body.get("quality_rules") instanceof Map<?, ?> q
                ? new LinkedHashMap<>((Map<String, Object>) q)
                : new LinkedHashMap<>((Map<String, Object>) parseJson(ver.get("quality_rules"), Map.of()));
        String note = body.containsKey("change_note")
                ? Card.clean(Objects.toString(body.get("change_note"), ""), 500)
                : Objects.toString(ver.get("change_note"), "");

        String attrsJson = toJson(attrs);
        String matchingJson = toJson(matching);
        String survJson = toJson(survivorship);
        String qualJson = toJson(quality);
        String digest = sha256Hex(model.get("code") + ":v" + ver.get("version") + ":" + keyField + ":"
                + attrsJson + ":" + matchingJson + ":" + survJson + ":" + qualJson);

        repo.updateVersionDraft(vid, keyField, attrsJson, matchingJson, survJson, qualJson, note, digest);
        repo.touchModel(mid);
        audit.record(wid, null, null, actor, "mdm_model_save", "master_data_model_version",
                String.valueOf(vid), null, "SUCCESS", model.get("code") + " v" + ver.get("version") + " 草稿保存",
                Map.of("attr_count", attrs.size(), "spec_digest", digest.substring(0, 12)));
        return getModel(actor, wid, mid);
    }

    @Transactional
    public Map<String, Object> publishVersion(Principal actor, long wid, long mid, long vid, Map<String, Object> body) {
        requireManager(actor, wid);
        var model = repo.lockModel(mid, wid);
        var ver = repo.lockVersion(vid, mid);
        check("DRAFT".equals(ver.get("state")), "仅草稿版本可发布");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> attrs = (List<Map<String, Object>>) parseJson(ver.get("attributes"), List.of());
        String keyField = (String) ver.get("entity_key_field");
        validateAttributes(attrs, keyField);
        String note = body.containsKey("change_note")
                ? Card.clean(Objects.toString(body.get("change_note"), ""), 500)
                : Objects.toString(ver.get("change_note"), "");
        String digest = sha256Hex(model.get("code") + ":v" + ver.get("version") + ":" + keyField + ":"
                + toJson(attrs) + ":" + Objects.toString(ver.get("matching_rules"), "{}") + ":"
                + Objects.toString(ver.get("survivorship_rules"), "{}") + ":"
                + Objects.toString(ver.get("quality_rules"), "{}"));

        repo.publishVersion(vid, note, digest, actor.userId());
        repo.updateModelKeyField(mid, keyField);
        audit.record(wid, null, null, actor, "mdm_model_publish", "master_data_model_version",
                String.valueOf(vid), null, "SUCCESS", model.get("code") + " v" + ver.get("version") + " 发布",
                Map.of("spec_digest", digest));
        return getModel(actor, wid, mid);
    }

    @Transactional
    public Map<String, Object> forkVersion(Principal actor, long wid, long mid, Map<String, Object> body) {
        requireManager(actor, wid);
        var model = repo.lockModel(mid, wid);
        if (repo.countDraftVersions(mid) > 0) {
            throw new ApiError(409, "DRAFT_EXISTS", "当前模型已存在草稿版本，请先编辑或发布现有草稿");
        }
        Long baseVid = body.get("base_version_id") instanceof Number n ? n.longValue() : null;
        var base = baseVid != null ? repo.findVersion(baseVid, mid) : repo.findLatestVersion(mid);
        int nextVer = repo.nextVersionNumber(mid);
        String note = Card.clean(Objects.toString(body.get("change_note"), "基于 v" + base.get("version") + " 派生草稿"), 500);
        long newVid = repo.insertDraftVersion(mid, nextVer, (String) base.get("entity_key_field"),
                base.get("attributes").toString(), base.get("matching_rules").toString(),
                base.get("survivorship_rules").toString(), base.get("quality_rules").toString(),
                note, (String) base.get("spec_digest"), actor.userId());
        repo.touchModel(mid);
        audit.record(wid, null, null, actor, "mdm_model_fork", "master_data_model_version",
                String.valueOf(newVid), null, "SUCCESS", model.get("code") + " 派生 v" + nextVer,
                Map.of("base_version", base.get("version")));
        return getModel(actor, wid, mid);
    }

    public Map<String, Object> aiSuggestAttributes(Principal actor, long wid, long mid, long vid, Map<String, Object> body) {
        requireManager(actor, wid);
        var model = repo.findModel(mid, wid);
        var ver = repo.findVersion(vid, mid);
        String hint = Card.clean(Objects.toString(body.get("hint"), ""), 1000);
        String domain = Objects.toString(model.get("master_domain"), "");
        String keyField = Objects.toString(ver.get("entity_key_field"), "");

        if (llm.isConfigured()) {
            try {
                String sys = "你是资深科研主数据建模架构师（AI for Science MDM）。请严格输出一个合法 JSON 对象，不要附加任何解释或 Markdown。";
                String usr = """
                        请为以下主数据模型设计标准字段规范（含主键与常见同义词别名，方便多源 AI 对齐融合）。
                        模型名称：%s
                        模型编码：%s
                        主题域：%s
                        实体主键字段：%s
                        模型说明：%s
                        补充需求：%s

                        输出 JSON 格式：
                        {
                          "attributes": [
                            {"name":"snake_case_field","label":"中文显示名","data_type":"string|integer|float|boolean|date|datetime|json","is_key":false,"required":false,"dict_code":"","aliases":["alias1","alias2"],"description":"字段说明"}
                          ],
                          "rationale": "简要设计说明"
                        }
                        要求：必须包含主键字段 %s 且 is_key=true, required=true；给出 6 到 10 个实用字段。
                        """.formatted(model.get("name"), model.get("code"), domain, keyField,
                        model.get("description"), hint.isEmpty() ? "无" : hint, keyField);
                var reply = llm.chat(sys, usr, 0.2, 1400);
                String jsonStr = LlmService.extractJsonObject(reply.content());
                if (!jsonStr.isEmpty()) {
                    Map<String, Object> parsed = mapper.readValue(jsonStr, new TypeReference<>() {});
                    if (parsed.get("attributes") instanceof List<?> rawList && !rawList.isEmpty()) {
                        @SuppressWarnings("unchecked")
                        var cleaned = validateAttributes((List<Map<String, Object>>) rawList, keyField);
                        return Map.of("llm_used", true, "model", reply.resolvedModel(), "latency_ms", reply.latencyMs(),
                                "attributes", cleaned, "rationale", Objects.toString(parsed.get("rationale"), "由 AI 模型结合主题域规范生成"));
                    }
                }
            } catch (Exception ex) {
                return Map.of("llm_used", false, "model", llm.getModel(), "latency_ms", 0,
                        "fallback_reason", ex.getMessage() == null ? "LLM响应解析失败" : ex.getMessage(),
                        "attributes", buildFallbackAttributes(domain, keyField),
                        "rationale", "大模型暂不可用或输出异常，已提供推荐模板属性供人工调整");
            }
        }
        return Map.of("llm_used", false, "model", "", "latency_ms", 0, "fallback_reason", "尚未配置大模型",
                "attributes", buildFallbackAttributes(domain, keyField), "rationale", "已根据主题域生成标准推荐属性");
    }

    private List<Map<String, Object>> buildFallbackAttributes(String domain, String keyField) {
        if ("specimen".equals(domain)) {
            return List.of(
                    attr(keyField, "标本唯一编号", "string", true, true, List.of("sample_id", "biosample_id"), "唯一标本标识"),
                    attr("specimen_type", "标本类型", "string", false, false, List.of("sample_type", "type"), "血液/组织/环境样本等"),
                    attr("collected_at", "采样日期", "date", false, false, List.of("collection_date", "sample_date"), "采样时间"),
                    attr("subject_id", "关联受试者编号", "string", false, false, List.of("patient_id", "participant_id"), "来源受试者"),
                    attr("storage_location", "保存位置", "string", false, false, List.of("freezer", "location"), "冷库/孔板位置"),
                    attr("quality_status", "质控状态", "string", false, false, List.of("qc_status", "status"), "合格/复检/作废")
            );
        }
        return List.of(
                attr(keyField, "实体唯一标识", "string", true, true, List.of("entity_id", "id", "code"), "跨源唯一实体键"),
                attr("name", "标准名称", "string", false, false, List.of("title", "label"), "实体标准显示名"),
                attr("category", "分类编码", "string", false, false, List.of("type", "class_code"), "实体所属分类"),
                attr("location", "位置/站点", "string", false, false, List.of("site", "site_code"), "归属站点或区域"),
                attr("status", "生命周期状态", "string", false, false, List.of("state"), "在用/归档/停用"),
                attr("updated_date", "更新日期", "date", false, false, List.of("modified_at", "date"), "最近维护日期")
        );
    }

    public Map<String, Object> getPublishedVersionSpec(long wid, long versionId) {
        var rows = repo.findPublishedVersionSpec(wid, versionId);
        if (rows.isEmpty()) {
            throw new ApiError(422, "MDM_VERSION_NOT_PUBLISHED", "指定的主数据模型版本不存在或尚未发布");
        }
        return normalizeVersion(rows.get(0));
    }
}
