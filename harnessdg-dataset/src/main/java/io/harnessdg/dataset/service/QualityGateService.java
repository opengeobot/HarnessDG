package io.harnessdg.dataset.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.repository.QualityGateRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tiered quality gate service (PRD §36.3):
 * - ERROR: strictly non-waivable, blocks submit/publish (corruption, cross-split leakage,
 *          cross-file duplicate unique keys, invalid media metadata, disallowed modalities).
 * - WARNING: waivable by reviewer with audit trail; waiver bound to (revision_id, generation)
 *            so any edit incrementing generation invalidates prior waivers.
 * - Freezes immutable quality_report on publish.
 */
@Service
public class QualityGateService {
    public static final String RULE_VERSION = "v3.0";

    private final QualityGateRepository repo;
    private final StructuredRowReader rowReader;
    private final AuthService auth;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public QualityGateService(QualityGateRepository repo, StructuredRowReader rowReader,
                              AuthService auth, AuditService audit, ObjectMapper mapper) {
        this.repo = repo;
        this.rowReader = rowReader;
        this.auth = auth;
        this.audit = audit;
        this.mapper = mapper;
    }

    @Transactional
    public Map<String, Object> evaluateRevision(Principal actor, long wid, long did, long rid, boolean freeze) {
        auth.requireWorkspaceMember(actor, wid);
        return doEvaluate(actor, wid, did, rid, freeze);
    }

    @Transactional
    public Map<String, Object> evaluateAndFreezeForPublish(Principal actor, long wid, long did, long rid) {
        Map<String, Object> report = doEvaluate(actor, wid, did, rid, true);
        if ("BLOCKED".equals(report.get("gate_status"))) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> blockers = (List<Map<String, Object>>) report.get("blockers");
            String msg = blockers.isEmpty() ? "质量门禁未通过" : Objects.toString(blockers.get(0).get("message"), "质量门禁未通过");
            throw new ApiError(422, "QUALITY_GATE_BLOCKED", "质量门禁阻断：" + msg, false, report);
        }
        return report;
    }

    public void assertGatePassedForSubmit(Principal actor, long wid, long did, long rid) {
        Map<String, Object> report = doEvaluate(actor, wid, did, rid, false);
        if ("BLOCKED".equals(report.get("gate_status"))) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> blockers = (List<Map<String, Object>>) report.get("blockers");
            String msg = blockers.isEmpty() ? "质量门禁未通过" : Objects.toString(blockers.get(0).get("message"), "质量门禁未通过");
            throw new ApiError(422, "QUALITY_GATE_BLOCKED", "质量门禁阻断：" + msg, false, report);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> doEvaluate(Principal actor, long wid, long did, long rid, boolean freeze) {
        var ctx = repo.findRevisionContext(wid, did, rid);
        long generation = ((Number) ctx.get("generation")).longValue();
        String specDigest = Objects.toString(ctx.get("spec_digest"), "").strip();
        String manifestDigest = Objects.toString(ctx.get("manifest_digest"), "").strip();
        String entityKeyField = Objects.toString(ctx.get("entity_key_field"), "").strip();
        Long parentRid = ctx.get("parent_revision_id") instanceof Number n ? n.longValue() : null;

        Map<String, Object> spec = parseJsonMap(ctx.get("spec_snapshot"));
        List<Map<String, Object>> entries = repo.listRevisionEntriesWithAssets(rid, wid);
        List<Map<String, Object>> activeWaivers = repo.listActiveWaivers(rid, generation);
        Set<String> waivedCodes = new HashSet<>();
        for (var w : activeWaivers) {
            waivedCodes.add(Objects.toString(w.get("rule_code"), ""));
        }

        List<Map<String, Object>> blockers = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();

        // 1. Check CAS corruption & media integrity + allowed modalities
        Set<String> allowedMods = new HashSet<>();
        if (spec.get("allowed_modalities") instanceof List<?> am) {
            for (Object m : am) allowedMods.add(String.valueOf(m).toLowerCase(Locale.ROOT));
        }
        Map<String, Set<String>> sampleIdSplits = new HashMap<>();
        Map<String, Set<String>> assetShaSplits = new HashMap<>();
        long totalRows = 0L;
        int corruptCount = 0;

        for (var e : entries) {
            String split = Objects.toString(e.get("split"), "other");
            String path = Objects.toString(e.get("path"), "");
            String kind = Objects.toString(e.get("kind"), "binary").toLowerCase(Locale.ROOT);
            String sha = Objects.toString(e.get("sha256"), "").strip();
            String sampleId = Objects.toString(e.get("sample_id"), "").strip();
            totalRows += e.get("row_count") instanceof Number n ? n.longValue() : 0L;

            if (Boolean.TRUE.equals(e.get("cas_corrupt"))) {
                corruptCount++;
                blockers.add(issue("ASSET_CORRUPTED", "ERROR", path, "原件在 CAS 中已被标记损坏，阻断发布与派生"));
            }
            if (!allowedMods.isEmpty() && !allowedMods.contains(kind)) {
                blockers.add(issue("DISALLOWED_MODALITY", "ERROR", path, "文件类型 " + kind + " 不在模板允许模态列表内"));
            }
            if (Set.of("train", "validation", "test").contains(split)) {
                if (!sampleId.isEmpty()) {
                    sampleIdSplits.computeIfAbsent(sampleId, k -> new LinkedHashSet<>()).add(split);
                }
                if (!sha.isEmpty()) {
                    assetShaSplits.computeIfAbsent(sha, k -> new LinkedHashSet<>()).add(split);
                }
            }
            Map<String, Object> meta = parseJsonMap(e.get("metadata"));
            if ("image".equals(kind)) {
                int w = toInt(meta.get("width"));
                int h = toInt(meta.get("height"));
                if (!meta.isEmpty() && (w <= 0 || h <= 0)) {
                    blockers.add(issue("MEDIA_INVALID", "ERROR", path, "图像分辨率无效（可能已损坏）"));
                }
            } else if ("audio".equals(kind)) {
                double d = toDouble(meta.get("duration_sec"));
                if (meta.containsKey("duration_sec") && d <= 0) {
                    warnings.add(issue("AUDIO_DURATION_UNKNOWN", "WARNING", path, "音频时长未知或为 0s"));
                }
            }
        }

        // 2. Cross-split leakage detection (sample_id + sha256 + entity_key_field)
        List<Map<String, Object>> leakDetails = new ArrayList<>();
        for (var en : sampleIdSplits.entrySet()) {
            if (en.getValue().size() > 1) {
                leakDetails.add(Map.of("kind", "sample_id", "key", en.getKey(), "splits", new ArrayList<>(en.getValue())));
            }
        }
        for (var en : assetShaSplits.entrySet()) {
            if (en.getValue().size() > 1) {
                leakDetails.add(Map.of("kind", "asset_sha256", "key", en.getKey(), "splits", new ArrayList<>(en.getValue())));
            }
        }
        if (!leakDetails.isEmpty()) {
            var first = leakDetails.get(0);
            blockers.add(issue("CROSS_SPLIT_LEAKAGE", "ERROR", String.valueOf(first.get("key")),
                    "检测到 " + leakDetails.size() + " 处跨 Split（train/validation/test）数据泄漏"));
        }

        // 3. Cross-file global uniqueness for unique_in_subset fields
        List<Map<String, Object>> uniqueViolations = new ArrayList<>();
        if (spec.get("fields") instanceof List<?> fields) {
            for (Object fo : fields) {
                if (!(fo instanceof Map<?, ?> fm)) continue;
                if (!Boolean.TRUE.equals(fm.get("unique_in_subset"))) continue;
                String fCode = Objects.toString(fm.get("code"), "");
                if (fCode.isEmpty()) continue;
                Map<String, String> seen = new HashMap<>();
                for (var fr : rowReader.findFieldRowsForValidation(rid, fCode)) {
                    String val = fr.value();
                    if (val == null || val.isBlank()) continue;
                    String prev = seen.putIfAbsent(val, fr.path());
                    if (prev != null && !prev.equals(fr.path())) {
                        uniqueViolations.add(Map.of("field", fCode, "value", val, "files", List.of(prev, fr.path())));
                        if (uniqueViolations.size() >= 20) break;
                    }
                }
            }
        }
        if (!uniqueViolations.isEmpty()) {
            blockers.add(issue("CROSS_FILE_DUPLICATE_KEY", "ERROR", String.valueOf(uniqueViolations.get(0).get("field")),
                    "跨文件唯一键冲突：" + uniqueViolations.size() + " 处"));
        }

        // 4. Cross-version drift vs parent revision (WARNING-only in Phase 2 to calibrate baselines)
        Map<String, Object> driftSummary = new LinkedHashMap<>();
        if (parentRid != null) {
            var prevOpt = repo.findLatestReport(parentRid);
            if (prevOpt.isPresent()) {
                Map<String, Object> prevStats = parseJsonMap(prevOpt.get().get("stats"));
                long prevRows = prevStats.get("total_rows") instanceof Number n ? n.longValue() : 0L;
                driftSummary.put("parent_revision_id", parentRid);
                driftSummary.put("parent_rows", prevRows);
                driftSummary.put("current_rows", totalRows);
                driftSummary.put("row_delta", totalRows - prevRows);
                if (prevRows > 0 && Math.abs(totalRows - prevRows) * 1.0 / prevRows >= 0.5) {
                    warnings.add(issue("ROW_COUNT_DRIFT", "WARNING", "dataset",
                            "相较父版本行数变化显著：" + prevRows + " -> " + totalRows));
                }
            }
        }

        // Apply WARNING waivers
        boolean hasUnwaivedWarning = false;
        int waivedCount = 0;
        for (var w : warnings) {
            String code = String.valueOf(w.get("code"));
            if (waivedCodes.contains(code)) {
                w.put("waived", true);
                waivedCount++;
            } else {
                w.put("waived", false);
                hasUnwaivedWarning = true;
            }
        }

        String gateStatus;
        if (!blockers.isEmpty()) {
            gateStatus = "BLOCKED";
        } else if (hasUnwaivedWarning) {
            gateStatus = "WARNING";
        } else if (waivedCount > 0) {
            gateStatus = "WAIVED";
        } else {
            gateStatus = "PASSED";
        }

        double score = Math.max(0.0, 100.0 - blockers.size() * 25.0 - (hasUnwaivedWarning ? 5.0 : 0.0));
        Map<String, Object> stats = Map.of(
                "file_count", entries.size(),
                "total_rows", totalRows,
                "corrupt_assets", corruptCount,
                "leak_count", leakDetails.size(),
                "cross_file_dup_keys", uniqueViolations.size(),
                "sample_links", repo.countSampleLinks(rid),
                "waived_warnings", waivedCount
        );
        Map<String, Object> leakSummary = Map.of("count", leakDetails.size(), "items", leakDetails.subList(0, Math.min(20, leakDetails.size())));
        String blockersJson = toJson(blockers);
        String warningsJson = toJson(warnings);
        String statsJson = toJson(stats);
        String driftJson = toJson(driftSummary);
        String leakJson = toJson(leakSummary);
        String reportDigest = sha256Hex(rid + "|" + generation + "|" + specDigest + "|" + manifestDigest
                + "|" + RULE_VERSION + "|" + gateStatus + "|" + blockersJson + "|" + warningsJson);

        long reportId = repo.insertReport(rid, generation, specDigest, manifestDigest, reportDigest,
                RULE_VERSION, score, gateStatus, blockersJson, warningsJson, statsJson, driftJson, leakJson, freeze);

        if (actor != null) {
            audit.record(wid, did, rid, actor, "quality_evaluate", "quality_report", String.valueOf(reportId),
                    null, "SUCCESS", "gate=" + gateStatus + " score=" + score,
                    Map.of("blockers", blockers.size(), "warnings", warnings.size(), "frozen", freeze));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", reportId);
        out.put("revision_id", rid);
        out.put("generation", generation);
        out.put("rule_version", RULE_VERSION);
        out.put("report_digest", reportDigest);
        out.put("manifest_digest", manifestDigest);
        out.put("overall_score", score);
        out.put("gate_status", gateStatus);
        out.put("is_frozen", freeze);
        out.put("blockers", blockers);
        out.put("warnings", warnings);
        out.put("stats", stats);
        out.put("drift_summary", driftSummary);
        out.put("leak_summary", leakSummary);
        out.put("waivers", activeWaivers);
        return out;
    }

    public Map<String, Object> getLatestReport(Principal actor, long wid, long did, long rid) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findRevisionContext(wid, did, rid);
        var opt = repo.findLatestReport(rid);
        if (opt.isEmpty()) {
            return doEvaluate(actor, wid, did, rid, false);
        }
        return opt.get();
    }

    @Transactional
    public Map<String, Object> createWaiver(Principal actor, long wid, long did, long rid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        var ctx = repo.findRevisionContext(wid, did, rid);
        long generation = ((Number) ctx.get("generation")).longValue();
        String severity = Objects.toString(body.get("severity"), "WARNING").strip().toUpperCase(Locale.ROOT);
        if (!"WARNING".equals(severity)) {
            throw new ApiError(422, "ERROR_NOT_WAIVABLE", "ERROR 级质量门禁严格不可豁免，请修复数据后再提交");
        }
        String ruleCode = Objects.toString(body.get("rule_code"), "").strip();
        String reason = Objects.toString(body.get("reason"), "").strip();
        String scopeKey = Objects.toString(body.get("scope_key"), "*").strip();
        if (ruleCode.isEmpty() || reason.isEmpty()) {
            throw new ApiError(422, "VALIDATION_ERROR", "rule_code 与豁免原因 reason 必填");
        }
        if (Set.of("ASSET_CORRUPTED", "CROSS_SPLIT_LEAKAGE", "CROSS_FILE_DUPLICATE_KEY", "DISALLOWED_MODALITY", "MEDIA_INVALID")
                .contains(ruleCode.toUpperCase(Locale.ROOT))) {
            throw new ApiError(422, "ERROR_NOT_WAIVABLE", "规则 " + ruleCode + " 属于 ERROR 阻断项，严禁豁免");
        }
        Instant expiresAt = null;
        if (body.get("expires_at") instanceof String s && !s.isBlank()) {
            expiresAt = Instant.parse(s.strip());
        }
        long id = repo.insertWaiver(rid, generation, ruleCode, scopeKey, reason, actor.userId(), expiresAt);
        audit.record(wid, did, rid, actor, "quality_waiver_create", "quality_waiver", String.valueOf(id),
                null, "SUCCESS", ruleCode + " (gen=" + generation + "): " + reason,
                Map.of("rule_code", ruleCode, "generation", generation, "scope_key", scopeKey));
        return Map.of("id", id, "revision_id", rid, "generation", generation,
                "rule_code", ruleCode, "scope_key", scopeKey, "severity", "WARNING", "reason", reason);
    }

    public List<Map<String, Object>> listWaivers(Principal actor, long wid, long did, long rid) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findRevisionContext(wid, did, rid);
        return repo.listAllWaivers(rid);
    }

    private static Map<String, Object> issue(String code, String severity, String scope, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("severity", severity);
        m.put("scope", scope);
        m.put("message", message);
        return m;
    }

    private Map<String, Object> parseJsonMap(Object raw) {
        if (raw == null) return Map.of();
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        try {
            return mapper.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String toJson(Object obj) {
        try { return mapper.writeValueAsString(obj); } catch (Exception e) { return "[]"; }
    }

    private static int toInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(v)); } catch (Exception e) { return 0; }
    }

    private static double toDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v)); } catch (Exception e) { return 0.0; }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            return "";
        }
    }
}
