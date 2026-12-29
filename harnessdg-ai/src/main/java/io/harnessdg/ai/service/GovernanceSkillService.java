package io.harnessdg.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.repository.GovernanceSkillRepository;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class GovernanceSkillService {
    private static final Set<String> VALID_MODES = Set.of("DERIVED_DATASET", "MASTER_DATA", "BOTH");
    private static final Set<String> VALID_VISIBILITY = Set.of("WORKSPACE", "PLATFORM");
    private static final Set<String> VALID_STATES = Set.of("DRAFT", "PUBLISHED", "DEPRECATED");

    private final GovernanceSkillRepository repo;
    private final AuthService auth;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public GovernanceSkillService(GovernanceSkillRepository repo, AuthService auth, AuditService audit, ObjectMapper mapper) {
        this.repo = repo;
        this.auth = auth;
        this.audit = audit;
        this.mapper = mapper;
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

    private void requireManager(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!roles.contains("editor") && !roles.contains("dict_admin") && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "需要 editor / dict_admin / reviewer 权限以管理治理 SKILL");
        }
    }

    private Map<String, Object> normalize(Map<String, Object> raw, long viewerWid) {
        var m = new LinkedHashMap<>(raw);
        m.put("pipeline_template", parseJson(m.get("pipeline_template"), Map.of()));
        m.put("supported_modalities", parseJson(m.get("supported_modalities"), List.of("tabular")));
        m.put("etl_steps_template", parseJson(m.get("etl_steps_template"), List.of()));
        long ownerWid = ((Number) m.get("workspace_id")).longValue();
        m.put("is_owner_workspace", ownerWid == viewerWid);
        return m;
    }

    public List<Map<String, Object>> listSkills(Principal actor, long wid, String q, String category,
                                                String mode, String state, String scope) {
        auth.requireWorkspaceMember(actor, wid);
        String kw = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        String cat = category == null ? "" : category.strip();
        String md = mode == null ? "" : mode.strip().toUpperCase(Locale.ROOT);
        String st = state == null ? "" : state.strip().toUpperCase(Locale.ROOT);
        String sc = scope == null ? "all" : scope.strip().toLowerCase(Locale.ROOT);

        return repo.listAccessibleSkills(wid).stream()
                .map(r -> normalize(r, wid))
                .filter(m -> {
                    if ("workspace".equals(sc) && !Boolean.TRUE.equals(m.get("is_owner_workspace"))) return false;
                    if ("platform".equals(sc) && !"PLATFORM".equals(m.get("visibility"))) return false;
                    if (!cat.isEmpty() && !cat.equals(m.get("category"))) return false;
                    if (!md.isEmpty() && !md.equals(m.get("applicable_mode")) && !"BOTH".equals(m.get("applicable_mode"))) return false;
                    if (!st.isEmpty() && !st.equals(m.get("state"))) return false;
                    if (!kw.isEmpty()) {
                        String hay = (Objects.toString(m.get("name"), "") + " "
                                + Objects.toString(m.get("code"), "") + " "
                                + Objects.toString(m.get("summary"), "") + " "
                                + Objects.toString(m.get("tags"), "")).toLowerCase(Locale.ROOT);
                        if (!hay.contains(kw)) return false;
                    }
                    return true;
                })
                .toList();
    }

    public Map<String, Object> getSkill(Principal actor, long wid, long sid) {
        auth.requireWorkspaceMember(actor, wid);
        var rows = repo.findAccessibleSkill(sid, wid);
        if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND", "找不到该治理 SKILL 或无权查看");
        var out = normalize(rows.get(0), wid);
        out.put("recent_jobs", repo.listRecentJobsForSkill(wid, sid));
        return out;
    }

    @Transactional
    public Map<String, Object> createSkill(Principal actor, long wid, Map<String, Object> body) {
        requireManager(actor, wid);
        String code = Card.clean(Objects.toString(body.get("code"), ""), 64).toLowerCase(Locale.ROOT);
        String name = Card.clean(Objects.toString(body.get("name"), ""), 120);
        String category = Card.clean(Objects.toString(body.get("category"), "通用治理"), 64);
        String mode = Objects.toString(body.get("applicable_mode"), "BOTH").strip().toUpperCase(Locale.ROOT);
        String visibility = Objects.toString(body.get("visibility"), "WORKSPACE").strip().toUpperCase(Locale.ROOT);
        String tags = Card.clean(Objects.toString(body.get("tags"), ""), 255);
        String summary = Card.clean(Objects.toString(body.get("summary"), ""), 1000);
        String skillMd = Card.clean(Objects.toString(body.get("skill_md"), ""), 64000);
        String recProvider = Card.clean(Objects.toString(body.get("recommended_provider"), "llm_ai_agent"), 64);
        boolean publishNow = Boolean.TRUE.equals(body.get("publish_now"));
        String state = publishNow ? "PUBLISHED" : "DRAFT";
        UUID sourceJobId = null;
        if (body.get("source_job_id") != null && !String.valueOf(body.get("source_job_id")).isBlank()) {
            try { sourceJobId = UUID.fromString(String.valueOf(body.get("source_job_id"))); } catch (Exception ignored) {}
        }

        check(code.matches("[a-z][a-z0-9_-]{1,63}"), "SKILL 编码需以小写字母开头，仅含小写字母/数字/下划线/短横线，长度 2–64");
        check(!name.isEmpty(), "请输入 SKILL 名称");
        check(VALID_MODES.contains(mode), "适用模式无效");
        check(VALID_VISIBILITY.contains(visibility), "共享范围无效");

        if (repo.countSkillByCode(wid, code) > 0) {
            throw new ApiError(409, "SKILL_CODE_EXISTS", "SKILL 编码已存在：" + code);
        }

        String tplJson = toJson(body.get("pipeline_template") instanceof Map<?, ?> m ? m : Map.of());
        String modalitiesJson = toJson(body.get("supported_modalities") instanceof List<?> ml && !ml.isEmpty() ? ml : List.of("tabular"));
        String etlStepsJson = toJson(body.get("etl_steps_template") instanceof List<?> el ? el : List.of());
        long sid = repo.insertSkill(wid, code, name, category, mode, visibility, 1, state,
                tags, summary, skillMd, tplJson, modalitiesJson, etlStepsJson, recProvider, sourceJobId, actor.userId());

        audit.record(wid, null, null, actor, "skill_create", "ai_governance_skill",
                String.valueOf(sid), null, "SUCCESS", code + " · " + name + " (" + visibility + ")",
                Map.of("applicable_mode", mode, "state", state));
        return getSkill(actor, wid, sid);
    }

    @Transactional
    public Map<String, Object> updateSkill(Principal actor, long wid, long sid, Map<String, Object> body) {
        requireManager(actor, wid);
        var cur = repo.lockSkill(sid, wid);
        String name = body.containsKey("name") ? Card.clean(Objects.toString(body.get("name"), ""), 120) : (String) cur.get("name");
        check(!name.isEmpty(), "SKILL 名称不能为空");
        String category = body.containsKey("category") ? Card.clean(Objects.toString(body.get("category"), "通用治理"), 64) : (String) cur.get("category");
        String mode = body.containsKey("applicable_mode")
                ? Objects.toString(body.get("applicable_mode"), "BOTH").strip().toUpperCase(Locale.ROOT)
                : (String) cur.get("applicable_mode");
        check(VALID_MODES.contains(mode), "适用模式无效");
        String visibility = body.containsKey("visibility")
                ? Objects.toString(body.get("visibility"), "WORKSPACE").strip().toUpperCase(Locale.ROOT)
                : (String) cur.get("visibility");
        check(VALID_VISIBILITY.contains(visibility), "共享范围无效");
        String tags = body.containsKey("tags") ? Card.clean(Objects.toString(body.get("tags"), ""), 255) : Objects.toString(cur.get("tags"), "");
        String summary = body.containsKey("summary") ? Card.clean(Objects.toString(body.get("summary"), ""), 1000) : Objects.toString(cur.get("summary"), "");
        String skillMd = body.containsKey("skill_md") ? Card.clean(Objects.toString(body.get("skill_md"), ""), 64000) : Objects.toString(cur.get("skill_md"), "");
        String recProvider = body.containsKey("recommended_provider")
                ? Card.clean(Objects.toString(body.get("recommended_provider"), "llm_ai_agent"), 64)
                : Objects.toString(cur.get("recommended_provider"), "llm_ai_agent");
        String oldTpl = Objects.toString(cur.get("pipeline_template"), "{}");
        String newTpl = body.get("pipeline_template") instanceof Map<?, ?> m ? toJson(m) : oldTpl;
        String oldMods = Objects.toString(cur.get("supported_modalities"), "[\"tabular\"]");
        String newMods = body.get("supported_modalities") instanceof List<?> ml ? toJson(ml) : oldMods;
        String oldSteps = Objects.toString(cur.get("etl_steps_template"), "[]");
        String newSteps = body.get("etl_steps_template") instanceof List<?> el ? toJson(el) : oldSteps;

        int nextVer = ((Number) cur.get("version")).intValue();
        boolean bodyChanged = !skillMd.equals(Objects.toString(cur.get("skill_md"), ""))
                || !newTpl.equals(oldTpl) || !newSteps.equals(oldSteps);
        if ("PUBLISHED".equals(cur.get("state")) && bodyChanged) {
            nextVer += 1;
        }

        repo.updateSkill(sid, name, category, mode, visibility, nextVer, tags, summary, skillMd, newTpl,
                newMods, newSteps, recProvider, actor.userId());
        audit.record(wid, null, null, actor, "skill_update", "ai_governance_skill",
                String.valueOf(sid), null, "SUCCESS", cur.get("code") + " v" + nextVer, Map.of("visibility", visibility));
        return getSkill(actor, wid, sid);
    }

    @Transactional
    public Map<String, Object> changeState(Principal actor, long wid, long sid, String nextState) {
        requireManager(actor, wid);
        check(VALID_STATES.contains(nextState), "状态无效");
        var cur = repo.lockSkill(sid, wid);
        repo.updateSkillState(sid, nextState, actor.userId());
        String act = "PUBLISHED".equals(nextState) ? "skill_publish" : "skill_deprecate";
        audit.record(wid, null, null, actor, act, "ai_governance_skill",
                String.valueOf(sid), null, "SUCCESS", cur.get("code") + " -> " + nextState, Map.of());
        return getSkill(actor, wid, sid);
    }

    @Transactional
    public Map<String, Object> cloneSkill(Principal actor, long wid, long sid, Map<String, Object> body) {
        requireManager(actor, wid);
        var src = getSkill(actor, wid, sid);
        String baseCode = Objects.toString(src.get("code"), "skill").replaceAll("[^a-z0-9_-]", "");
        if (baseCode.length() > 48) baseCode = baseCode.substring(0, 48);
        String newCode = Card.clean(Objects.toString(body.get("code"),
                baseCode + "-" + UUID.randomUUID().toString().substring(0, 6)), 64).toLowerCase(Locale.ROOT);
        String newName = Card.clean(Objects.toString(body.get("name"), src.get("name") + "（副本）"), 120);
        String visibility = Objects.toString(body.get("visibility"), "WORKSPACE").toUpperCase(Locale.ROOT);
        check(VALID_VISIBILITY.contains(visibility), "共享范围无效");

        long newId = repo.insertSkill(wid, newCode, newName, (String) src.get("category"),
                (String) src.get("applicable_mode"), visibility, 1, "DRAFT",
                (String) src.get("tags"), (String) src.get("summary"), (String) src.get("skill_md"),
                toJson(src.get("pipeline_template") instanceof Map<?, ?> m ? m : Map.of()),
                toJson(src.get("supported_modalities") instanceof List<?> ml ? ml : List.of("tabular")),
                toJson(src.get("etl_steps_template") instanceof List<?> el ? el : List.of()),
                (String) src.get("recommended_provider"), null, actor.userId());
        audit.record(wid, null, null, actor, "skill_clone", "ai_governance_skill",
                String.valueOf(newId), null, "SUCCESS", src.get("code") + " -> " + newCode, Map.of("source_skill_id", sid));
        return getSkill(actor, wid, newId);
    }

    @Transactional
    public Map<String, Object> deleteSkill(Principal actor, long wid, long sid) {
        requireManager(actor, wid);
        var cur = repo.lockSkill(sid, wid);
        check(!"PUBLISHED".equals(cur.get("state")), "已发布的 SKILL 请先停用后再删除");
        repo.unlinkSkillFromJobs(sid);
        repo.deleteSkill(sid);
        audit.record(wid, null, null, actor, "skill_delete", "ai_governance_skill",
                String.valueOf(sid), null, "SUCCESS", String.valueOf(cur.get("code")), Map.of());
        return Map.of("ok", true, "deleted_id", sid);
    }

    public String exportSkillMarkdown(Principal actor, long wid, long sid) {
        var s = getSkill(actor, wid, sid);
        String tplPretty;
        String stepsPretty;
        try {
            tplPretty = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(s.get("pipeline_template"));
            stepsPretty = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(s.get("etl_steps_template"));
        } catch (Exception e) {
            tplPretty = "{}";
            stepsPretty = "[]";
        }
        return "---\n"
                + "name: " + Objects.toString(s.get("name"), "") + "\n"
                + "code: " + Objects.toString(s.get("code"), "") + "\n"
                + "version: v" + Objects.toString(s.get("version"), "1") + "\n"
                + "category: " + Objects.toString(s.get("category"), "") + "\n"
                + "applicable_mode: " + Objects.toString(s.get("applicable_mode"), "BOTH") + "\n"
                + "supported_modalities: " + Objects.toString(s.get("supported_modalities"), "[\"tabular\"]") + "\n"
                + "visibility: " + Objects.toString(s.get("visibility"), "WORKSPACE") + "\n"
                + "recommended_provider: " + Objects.toString(s.get("recommended_provider"), "multimodal_etl_engine") + "\n"
                + "tags: " + Objects.toString(s.get("tags"), "") + "\n"
                + "---\n\n"
                + Objects.toString(s.get("skill_md"), "")
                + "\n\n## 预设治理参数模板 (`pipeline_template`)\n\n```json\n"
                + tplPretty + "\n```\n"
                + "\n## 预设 ETL 加工步骤模板 (`etl_steps_template`)\n\n```json\n"
                + stepsPretty + "\n```\n";
    }

    public Map<String, Object> resolveAccessibleSkillSpec(long wid, long sid) {
        var rows = repo.findAccessibleSkillRaw(sid, wid);
        if (rows.isEmpty()) throw new ApiError(404, "SKILL_NOT_FOUND", "找不到引用的治理 SKILL：" + sid);
        return normalize(rows.get(0), wid);
    }

    public void incrementUsage(long sid) {
        repo.incrementUsage(sid);
    }
}
