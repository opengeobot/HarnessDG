package io.harnessdg.dataset.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.CasService;
import io.harnessdg.common.service.LocalLakeStore;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.repository.BranchAndMrRepository;
import io.harnessdg.dataset.repository.DatasetRepository;
import io.harnessdg.dataset.repository.ShareAndAclRepository;
import io.harnessdg.dataset.repository.TransferRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.common.exception.ApiError.check;

/**
 * Dataset ACL, Service Accounts, Unified Access Tokens (PAT/SA/SHARE/CONTRIB),
 * Dual-mode Share Views (DYNAMIC_SQL whitelist AST / MATERIALIZED_BRANCH),
 * DUA acceptance, atomic download quota reservation & isolated external contribution.
 */
@Service
public class ShareAndAclService {
    public record ShareDownloadPayload(byte[] bytes, String filename, String contentType,
                                       UUID receiptId, String receiptHash, long rowCount) {}

    private static final Set<String> VALID_MASK_OPS = Set.of(
            "MASK_PHONE", "MASK_EMAIL", "MASK_ID_CARD", "HASH_SHA256_SALT",
            "REDACT", "BUCKET_RANGE", "GENERALIZE_DATE"
    );

    private final ShareAndAclRepository repo;
    private final BranchAndMrRepository branchRepo;
    private final DatasetRepository datasetRepo;
    private final TransferRepository transferRepo;
    private final DatasetService datasets;
    private final MergeRequestService mergeRequests;
    private final QualityGateService qualityGate;
    private final StructuredRowReader rowReader;
    private final StorageService store;
    private final CasService cas;
    private final WorkerRunner worker;
    private final AuthService auth;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public ShareAndAclService(ShareAndAclRepository repo, BranchAndMrRepository branchRepo,
                              DatasetRepository datasetRepo, TransferRepository transferRepo,
                              DatasetService datasets, MergeRequestService mergeRequests,
                              QualityGateService qualityGate, StructuredRowReader rowReader,
                              StorageService store, CasService cas, WorkerRunner worker,
                              AuthService auth, AuditService audit, ObjectMapper mapper) {
        this.repo = repo;
        this.branchRepo = branchRepo;
        this.datasetRepo = datasetRepo;
        this.transferRepo = transferRepo;
        this.datasets = datasets;
        this.mergeRequests = mergeRequests;
        this.qualityGate = qualityGate;
        this.rowReader = rowReader;
        this.store = store;
        this.cas = cas;
        this.worker = worker;
        this.auth = auth;
        this.audit = audit;
        this.mapper = mapper;
    }

    // ---- Pure unit-testable masking & policy helpers ----

    public static String stricterAuthMode(String viewMode, String tokenMode) {
        if ("LOGIN_REQUIRED".equalsIgnoreCase(viewMode) || "LOGIN_REQUIRED".equalsIgnoreCase(tokenMode)) {
            return "LOGIN_REQUIRED";
        }
        return "TOKEN_ONLY";
    }

    public static Object applyMask(String op, Object rawValue, String salt) {
        if (rawValue == null) return null;
        String s = String.valueOf(rawValue);
        if (s.isEmpty()) return "";
        String norm = op == null ? "" : op.strip().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "MASK_PHONE" -> {
                String digits = s.replaceAll("\\s+", "");
                if (digits.length() >= 7) {
                    yield digits.substring(0, 3) + "****" + digits.substring(digits.length() - 4);
                }
                yield "***";
            }
            case "MASK_EMAIL" -> {
                int at = s.indexOf('@');
                if (at <= 0) yield "***";
                String prefix = at == 1 ? s.substring(0, 1) : s.substring(0, 1) + "***";
                yield prefix + s.substring(at);
            }
            case "MASK_ID_CARD" -> {
                if (s.length() >= 10) {
                    yield s.substring(0, 4) + "**********" + s.substring(s.length() - 4);
                }
                yield "****";
            }
            case "HASH_SHA256_SALT" -> sha256Hex((salt == null ? "hdg-salt:" : salt) + s).substring(0, 16);
            case "REDACT" -> "[REDACTED]";
            case "BUCKET_RANGE" -> {
                try {
                    double v = Double.parseDouble(s);
                    long base = ((long) Math.floor(v / 10.0)) * 10L;
                    yield base + "-" + (base + 9);
                } catch (Exception e) {
                    yield "[BUCKET]";
                }
            }
            case "GENERALIZE_DATE" -> {
                if (s.length() >= 7 && s.matches("^\\d{4}-\\d{2}.*")) {
                    yield s.substring(0, 7);
                }
                yield s.length() >= 4 && s.matches("^\\d{4}.*") ? s.substring(0, 4) : s;
            }
            default -> throw new ApiError(422, "INVALID_MASK_OP", "不支持的脱敏算子：" + op);
        };
    }

    public static boolean matchesFilter(Map<String, Object> row, Map<String, Object> filter) {
        String field = Objects.toString(filter.get("field"), "");
        String op = Objects.toString(filter.get("op"), "eq").strip().toLowerCase(Locale.ROOT);
        Object expected = filter.get("value");
        Object actual = row.get(field);
        return switch (op) {
            case "is_null" -> actual == null || String.valueOf(actual).isEmpty();
            case "not_null" -> actual != null && !String.valueOf(actual).isEmpty();
            case "eq" -> actual != null && String.valueOf(actual).equals(String.valueOf(expected));
            case "neq" -> actual == null || !String.valueOf(actual).equals(String.valueOf(expected));
            case "contains" -> actual != null && expected != null
                    && String.valueOf(actual).toLowerCase(Locale.ROOT).contains(String.valueOf(expected).toLowerCase(Locale.ROOT));
            case "in" -> {
                if (actual == null || !(expected instanceof List<?> list)) yield false;
                String av = String.valueOf(actual);
                yield list.stream().anyMatch(x -> av.equals(String.valueOf(x)));
            }
            case "gt", "gte", "lt", "lte" -> {
                if (actual == null || expected == null) yield false;
                try {
                    double a = Double.parseDouble(String.valueOf(actual));
                    double e = Double.parseDouble(String.valueOf(expected));
                    yield switch (op) {
                        case "gt" -> a > e;
                        case "gte" -> a >= e;
                        case "lt" -> a < e;
                        default -> a <= e;
                    };
                } catch (Exception ex) {
                    int cmp = String.valueOf(actual).compareTo(String.valueOf(expected));
                    yield switch (op) {
                        case "gt" -> cmp > 0;
                        case "gte" -> cmp >= 0;
                        case "lt" -> cmp < 0;
                        default -> cmp <= 0;
                    };
                }
            }
            default -> false;
        };
    }

    public static Map<String, Object> projectAndMaskRow(
            Map<String, Object> rawRow,
            List<String> allowedColumns,
            List<String> requestedSelect,
            Map<String, String> maskingRules,
            String salt
    ) {
        Collection<String> effectiveCols;
        if (requestedSelect != null && !requestedSelect.isEmpty()) {
            if (allowedColumns != null && !allowedColumns.isEmpty()) {
                Set<String> allowedSet = new LinkedHashSet<>(allowedColumns);
                for (String c : requestedSelect) {
                    if (!allowedSet.contains(c)) {
                        throw new ApiError(403, "COLUMN_NOT_ALLOWED", "无权查询未授权列：" + c);
                    }
                }
            }
            effectiveCols = requestedSelect;
        } else if (allowedColumns != null && !allowedColumns.isEmpty()) {
            effectiveCols = allowedColumns;
        } else {
            effectiveCols = rawRow.keySet();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String col : effectiveCols) {
            Object val = rawRow.get(col);
            String maskOp = maskingRules == null ? null : maskingRules.get(col);
            out.put(col, (maskOp != null && !maskOp.isBlank()) ? applyMask(maskOp, val, salt) : val);
        }
        return out;
    }

    // ---- Dataset ACL management ----

    public List<Map<String, Object>> listAcl(Principal actor, long wid, long did) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "workspace_admin");
        branchRepo.findDataset(wid, did);
        return repo.listAcl(wid, did);
    }

    @Transactional
    public Map<String, Object> upsertAcl(Principal actor, long wid, long did, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "workspace_admin");
        branchRepo.findDataset(wid, did);
        String subjectType = Objects.toString(body.get("subject_type"), "USER").strip().toUpperCase(Locale.ROOT);
        check(Set.of("USER", "WORKSPACE", "SERVICE_ACCOUNT").contains(subjectType), "主体类型无效");
        check(body.get("subject_id") instanceof Number, "缺少 subject_id");
        long subjectId = ((Number) body.get("subject_id")).longValue();
        String effect = Objects.toString(body.get("effect"), "ALLOW").strip().toUpperCase(Locale.ROOT);
        check(Set.of("ALLOW", "DENY").contains(effect), "effect 仅支持 ALLOW 或 DENY");
        String permission = Objects.toString(body.get("permission"), "READ").strip().toUpperCase(Locale.ROOT);
        check(Set.of("READ", "QUERY", "DOWNLOAD", "CONTRIBUTE", "WRITE", "REVIEW", "ADMIN").contains(permission), "权限值无效");
        Long svId = body.get("share_view_id") instanceof Number n ? n.longValue() : null;
        String subStatus = "WORKSPACE".equals(subjectType)
                ? Objects.toString(body.get("subscription_status"), "PENDING").strip().toUpperCase(Locale.ROOT)
                : "ACTIVE";
        check(Set.of("PENDING", "ACTIVE", "REVOKED").contains(subStatus), "订阅状态无效");
        Instant exp = body.get("expires_at") instanceof String s && !s.isBlank() ? Instant.parse(s.strip()) : null;
        long id = repo.insertAcl(wid, did, subjectType, subjectId, effect, permission, svId, subStatus, actor.userId(), exp);
        audit.record(wid, did, null, actor, "acl_create", "dataset_acl", String.valueOf(id),
                null, "SUCCESS", effect + " " + permission + " " + subjectType + ":" + subjectId, Map.of());
        return Map.of("id", id, "dataset_id", did, "subject_type", subjectType, "subject_id", subjectId,
                "effect", effect, "permission", permission, "subscription_status", subStatus);
    }

    @Transactional
    public Map<String, Object> updateAclSubscription(Principal actor, long wid, long did, long aclId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "workspace_admin");
        String status = Objects.toString(body.get("subscription_status"), "").strip().toUpperCase(Locale.ROOT);
        check(Set.of("PENDING", "ACTIVE", "REVOKED").contains(status), "订阅状态无效");
        int updated = repo.updateAclSubscriptionStatus(wid, did, aclId, status);
        if (updated == 0) throw new ApiError(404, "NOT_FOUND", "ACL 规则不存在");
        return Map.of("id", aclId, "subscription_status", status);
    }

    @Transactional
    public Map<String, Object> deleteAcl(Principal actor, long wid, long did, long aclId) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "workspace_admin");
        int deleted = repo.deleteAcl(wid, did, aclId);
        if (deleted == 0) throw new ApiError(404, "NOT_FOUND", "ACL 规则不存在");
        audit.record(wid, did, null, actor, "acl_delete", "dataset_acl", String.valueOf(aclId), null, "SUCCESS", "删除 ACL", Map.of());
        return Map.of("ok", true);
    }

    // ---- Service accounts ----

    @Transactional
    public Map<String, Object> createServiceAccount(Principal actor, long wid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "workspace_admin", "reviewer");
        String code = Objects.toString(body.get("code"), "").strip();
        String name = Objects.toString(body.get("name"), code).strip();
        String desc = Objects.toString(body.get("description"), "").strip();
        check(code.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{1,62}"), "服务账号编码格式无效");
        long id = repo.insertServiceAccount(wid, code, name, desc, actor.userId() > 0 ? actor.userId() : null);
        audit.record(wid, null, null, actor, "sa_create", "service_account", String.valueOf(id), null, "SUCCESS", code, Map.of());
        return Map.of("id", id, "workspace_id", wid, "code", code, "name", name, "status", "ACTIVE");
    }

    public List<Map<String, Object>> listServiceAccounts(Principal actor, long wid) {
        auth.requireWorkspaceRole(actor, wid, "workspace_admin", "reviewer");
        return repo.listServiceAccounts(wid);
    }

    @Transactional
    public Map<String, Object> updateServiceAccountStatus(Principal actor, long wid, long saId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "workspace_admin", "reviewer");
        String status = Objects.toString(body.get("status"), "").strip().toUpperCase(Locale.ROOT);
        check(Set.of("ACTIVE", "DISABLED").contains(status), "状态仅支持 ACTIVE 或 DISABLED");
        int updated = repo.updateServiceAccountStatus(wid, saId, status);
        if (updated == 0) throw new ApiError(404, "NOT_FOUND", "服务账号不存在");
        audit.record(wid, null, null, actor, "sa_status", "service_account", String.valueOf(saId), null, "SUCCESS", status, Map.of());
        return Map.of("id", saId, "status", status);
    }

    // ---- Access tokens (PAT / SA / SHARE / CONTRIB) ----

    @Transactional
    public Map<String, Object> createToken(Principal actor, long wid, Map<String, Object> body) {
        String tokenType = Objects.toString(body.get("token_type"), "PAT").strip().toUpperCase(Locale.ROOT);
        check(Set.of("PAT", "SA", "SHARE", "CONTRIB").contains(tokenType), "令牌类型仅支持 PAT/SA/SHARE/CONTRIB");
        if ("PAT".equals(tokenType)) {
            auth.requireWorkspaceMember(actor, wid);
            check(actor.userId() > 0, 403, "FORBIDDEN", "仅个人账号可签发 PAT");
        } else {
            auth.requireWorkspaceRole(actor, wid, "workspace_admin", "reviewer", "editor");
        }
        String name = Objects.toString(body.get("name"), tokenType + "-token").strip();
        String scopesStr = normalizeScopes(body.get("scopes"));
        String authMode = Objects.toString(body.get("auth_mode"), "TOKEN_ONLY").strip().toUpperCase(Locale.ROOT);
        check(Set.of("TOKEN_ONLY", "LOGIN_REQUIRED").contains(authMode), "auth_mode 无效");

        Long userId = "PAT".equals(tokenType) ? actor.userId() : null;
        Long saId = body.get("service_account_id") instanceof Number n ? n.longValue() : null;
        Long datasetId = body.get("dataset_id") instanceof Number n ? n.longValue() : null;
        Long targetBranchId = body.get("target_branch_id") instanceof Number n ? n.longValue() : null;
        Long shareViewId = body.get("share_view_id") instanceof Number n ? n.longValue() : null;

        if ("SA".equals(tokenType)) {
            check(saId != null, "SA 令牌必须指定 service_account_id");
            repo.findServiceAccount(wid, saId).orElseThrow(() -> new ApiError(404, "NOT_FOUND", "服务账号不存在"));
        } else if ("SHARE".equals(tokenType)) {
            check(shareViewId != null && datasetId != null, "SHARE 令牌必须指定 dataset_id 与 share_view_id");
            repo.findShareViewById(wid, datasetId, shareViewId).orElseThrow(() -> new ApiError(404, "NOT_FOUND", "分享视图不存在"));
        } else if ("CONTRIB".equals(tokenType)) {
            check(datasetId != null, "CONTRIB 令牌必须指定 dataset_id");
            if (targetBranchId == null) {
                targetBranchId = ((Number) branchRepo.findDefaultBranch(datasetId).get("id")).longValue();
            }
            branchRepo.findBranch(datasetId, targetBranchId);
            if (scopesStr.isEmpty()) scopesStr = "contrib:upload";
        }

        String rawPasscode = body.get("passcode") instanceof String ps && !ps.isBlank() ? ps.strip() : null;
        String passcodeHash = rawPasscode == null ? null : auth.hashPassword(rawPasscode);
        Integer maxDownloads = body.get("max_downloads") instanceof Number n ? n.intValue() : null;
        Long maxBytes = body.get("max_bytes") instanceof Number n ? n.longValue() : null;
        int rateLimit = body.get("rate_limit_per_min") instanceof Number n ? Math.max(1, n.intValue()) : 120;
        Instant expiresAt = null;
        if (body.get("expires_in_days") instanceof Number d && d.intValue() > 0) {
            expiresAt = Instant.now().plus(Duration.ofDays(d.intValue()));
        } else if (body.get("expires_at") instanceof String s && !s.isBlank()) {
            expiresAt = Instant.parse(s.strip());
        }

        String typePrefix = switch (tokenType) {
            case "PAT" -> "hdg_pat_";
            case "SA" -> "hdg_sa_";
            case "SHARE" -> "hdg_shr_";
            default -> "hdg_ctb_";
        };
        String secret = typePrefix + AuthService.randomToken(24);
        String prefix = secret.substring(0, Math.min(14, secret.length()));
        String tokenHash = AuthService.sha256Hex(secret);

        long id = repo.insertAccessToken(wid, tokenType, name, prefix, tokenHash,
                userId, saId, datasetId, targetBranchId, shareViewId,
                scopesStr, authMode, passcodeHash, maxDownloads, maxBytes, rateLimit,
                actor.userId() > 0 ? actor.userId() : null, expiresAt);
        audit.record(wid, datasetId, null, actor, "token_create", "access_token", String.valueOf(id),
                null, "SUCCESS", tokenType + " " + prefix + " scopes=" + scopesStr, Map.of());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("token_type", tokenType);
        out.put("name", name);
        out.put("token_prefix", prefix);
        out.put("token", secret); // Returned ONCE on creation
        out.put("scopes", scopesStr);
        out.put("auth_mode", authMode);
        out.put("dataset_id", datasetId);
        out.put("target_branch_id", targetBranchId);
        out.put("share_view_id", shareViewId);
        out.put("max_downloads", maxDownloads);
        out.put("max_bytes", maxBytes);
        out.put("expires_at", expiresAt);
        return out;
    }

    public List<Map<String, Object>> listTokens(Principal actor, long wid, String tokenType) {
        auth.requireWorkspaceMember(actor, wid);
        return repo.listTokens(wid, tokenType);
    }

    @Transactional
    public Map<String, Object> revokeToken(Principal actor, long wid, long tokenId) {
        auth.requireWorkspaceMember(actor, wid);
        var tok = repo.findTokenById(tokenId).orElseThrow(() -> new ApiError(404, "NOT_FOUND", "令牌不存在"));
        boolean isOwner = actor.userId() > 0 && Objects.equals(asLong(tok.get("user_id")), actor.userId());
        if (!isOwner && !actor.platformAdmin()) {
            auth.requireWorkspaceRole(actor, wid, "workspace_admin", "reviewer");
        }
        repo.revokeToken(wid, tokenId);
        audit.record(wid, asLong(tok.get("dataset_id")), null, actor, "token_revoke", "access_token",
                String.valueOf(tokenId), null, "SUCCESS", "已吊销令牌 " + tok.get("token_prefix"), Map.of());
        return Map.of("ok", true, "id", tokenId, "revoked", true);
    }

    // ---- Share view admin ----

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> createShareView(Principal actor, long wid, long did, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "editor", "workspace_admin");
        branchRepo.findDataset(wid, did);
        String name = Objects.toString(body.get("name"), "").strip();
        check(!name.isEmpty(), "请输入分享视图名称");
        String desc = Objects.toString(body.get("description"), "").strip();
        String mode = Objects.toString(body.get("mode"), "DYNAMIC_SQL").strip().toUpperCase(Locale.ROOT);
        check(Set.of("DYNAMIC_SQL", "MATERIALIZED_BRANCH").contains(mode), "视图模式无效");

        long branchId = body.get("branch_id") instanceof Number n
                ? n.longValue()
                : ((Number) branchRepo.findDefaultBranch(did).get("id")).longValue();
        branchRepo.findBranch(did, branchId);
        Long revId = body.get("revision_id") instanceof Number n ? n.longValue() : null;
        if (revId != null) branchRepo.findRevision(did, revId);

        List<String> allowedCols = body.get("allowed_columns") instanceof List<?> l
                ? l.stream().map(String::valueOf).map(String::strip).filter(s -> !s.isEmpty()).toList()
                : List.of();
        List<Map<String, Object>> rowFilters = body.get("row_filters") instanceof List<?> l
                ? l.stream().filter(Map.class::isInstance)
                    .<Map<String, Object>>map(m -> new LinkedHashMap<>((Map<String, Object>) m)).toList()
                : List.of();
        Map<String, String> maskingRules = new LinkedHashMap<>();
        if (body.get("masking_rules") instanceof Map<?, ?> mr) {
            mr.forEach((k, v) -> {
                String op = String.valueOf(v).strip().toUpperCase(Locale.ROOT);
                check(VALID_MASK_OPS.contains(op), "不支持的脱敏算子：" + op);
                maskingRules.put(String.valueOf(k).strip(), op);
            });
        }
        boolean allowDownload = body.get("allow_download") == null || Boolean.TRUE.equals(body.get("allow_download"));
        boolean allowQuery = body.get("allow_query") == null || Boolean.TRUE.equals(body.get("allow_query"));
        String authMode = Objects.toString(body.get("auth_mode"), "TOKEN_ONLY").strip().toUpperCase(Locale.ROOT);
        check(Set.of("TOKEN_ONLY", "LOGIN_REQUIRED").contains(authMode), "auth_mode 无效");
        boolean requireDua = Boolean.TRUE.equals(body.get("require_dua"));
        String duaVersion = Objects.toString(body.get("dua_version"), "1.0").strip();
        String duaTextMd = Objects.toString(body.get("dua_text_md"), "").strip();

        String publicId = "sv_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long svId = repo.insertShareView(publicId, wid, did, branchId, revId, name, desc, mode,
                toJson(rowFilters), toJson(allowedCols), toJson(maskingRules),
                allowDownload, allowQuery, authMode, requireDua, duaVersion, duaTextMd,
                actor.userId() > 0 ? actor.userId() : null);

        if ("MATERIALIZED_BRANCH".equals(mode)) {
            materializeShareViewInternal(actor, wid, did, svId, publicId);
        }
        audit.record(wid, did, revId, actor, "share_view_create", "share_view", String.valueOf(svId),
                null, "SUCCESS", publicId + " (" + mode + ")", Map.of("public_id", publicId));
        return repo.findShareViewById(wid, did, svId).orElseThrow();
    }

    @Transactional
    public Map<String, Object> materializeShareView(Principal actor, long wid, long did, long svId) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "editor", "workspace_admin");
        var sv = repo.findShareViewById(wid, did, svId).orElseThrow(() -> new ApiError(404, "NOT_FOUND", "分享视图不存在"));
        materializeShareViewInternal(actor, wid, did, svId, String.valueOf(sv.get("public_id")));
        return repo.findShareViewById(wid, did, svId).orElseThrow();
    }

    private void materializeShareViewInternal(Principal actor, long wid, long did, long svId, String publicId) {
        var sv = repo.findShareViewById(wid, did, svId).orElseThrow();
        Long sourceRevId = asLong(sv.get("revision_id"));
        if (sourceRevId == null) sourceRevId = asLong(sv.get("branch_head_rev_id"));
        if (sourceRevId == null) throw new ApiError(422, "EMPTY_REVISION", "分享源分支尚无已发布版本");

        List<String> allowedCols = parseStringList(sv.get("allowed_columns_json"));
        List<Map<String, Object>> rowFilters = parseListMap(sv.get("row_filters_json"));
        Map<String, String> maskingRules = parseStringMap(sv.get("masking_rules_json"));

        List<Map<String, Object>> maskedRows = collectMaskedRows(sourceRevId, allowedCols, rowFilters, maskingRules, List.of(), publicId);
        List<String> cols = determineColumns(maskedRows, allowedCols);
        byte[] csvBytes = renderCsv(cols, maskedRows);

        StorageService.StoredObject stored = store.storeDirect(wid, new ByteArrayInputStream(csvBytes), csvBytes.length);
        Path rawPath = store.resolveVerified(stored.storageKey(), stored.sha256());
        datasetRepo.insertAsset(stored.assetId(), wid, stored.storageKey(), stored.sha256(), stored.bytes(), "csv");
        cas.registerAssetInCas(wid, stored.assetId(), stored.storageKey(), stored.sha256());
        var inspected = worker.inspectStructuredAndStageRows(stored.assetId(), rawPath, "csv", "{}", "", null);
        datasetRepo.updateAssetCounts(stored.assetId(), inspected.rows(), inspected.missing(), inspected.duplicates());
        if (inspected.rows() > 0) {
            cas.materializeParquetForAsset(wid, stored.assetId(), stored.storageKey(), stored.sha256(), "csv", inspected.rows());
        }

        String matBranchName = "share/" + publicId;
        long matBranchId = branchRepo.findBranchByName(did, matBranchName)
                .map(m -> asLong(m.get("id")))
                .orElseGet(() -> branchRepo.insertBranch(did, matBranchName, null, false, false, false, "{}",
                        actor.userId() > 0 ? actor.userId() : null));
        int nextNum = branchRepo.maxRevisionNumber(did) + 1;
        long matRevId = branchRepo.createEmptyDraftRevisionOnBranch(did, matBranchId, nextNum,
                "物化脱敏视图 " + sv.get("name"), "share_view=" + publicId,
                actor.userId() > 0 ? actor.userId() : null);
        branchRepo.insertManifestEntryDirect(matRevId, stored.assetId(), "default", "other",
                "shared/" + publicId + ".csv", "csv", "");
        String commitDigest = DatasetService.computeCommitDigest(did, nextNum, null, stored.sha256(), "", publicId);
        branchRepo.publishRevisionDirect(matRevId, stored.sha256(), commitDigest,
                actor.userId() > 0 ? actor.userId() : null);
        branchRepo.updateBranchHeadCas(matBranchId, asLong(branchRepo.findBranch(did, matBranchId).get("head_revision_id")), matRevId);
        repo.updateShareViewMaterialized(svId, matBranchId, matRevId);
    }

    public List<Map<String, Object>> listShareViews(Principal actor, long wid, long did) {
        auth.requireWorkspaceMember(actor, wid);
        branchRepo.findDataset(wid, did);
        return repo.listShareViews(wid, did);
    }

    @Transactional
    public Map<String, Object> revokeShareView(Principal actor, long wid, long did, long svId) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "workspace_admin");
        repo.findShareViewById(wid, did, svId).orElseThrow(() -> new ApiError(404, "NOT_FOUND", "分享视图不存在"));
        repo.revokeShareView(svId);
        audit.record(wid, did, null, actor, "share_view_revoke", "share_view", String.valueOf(svId),
                null, "SUCCESS", "已撤销视图及关联令牌/物化版", Map.of());
        return Map.of("ok", true, "id", svId, "status", "REVOKED");
    }

    // ---- Public secret-free share access (/api/v3/shares/{shareId}/...) ----

    private record VerifiedShare(Map<String, Object> view, Map<String, Object> token,
                                 String effectiveAuthMode, String actorIdentifier, long effectiveRevisionId) {}

    private VerifiedShare verifyShareAccess(Principal actor, String shareId, String passcode,
                                            String requiredScope, boolean requireDuaAccepted) {
        var sv = repo.findShareViewByPublicId(shareId)
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "分享视图不存在"));
        if (!"ACTIVE".equals(String.valueOf(sv.get("status")))) {
            throw new ApiError(403, "SHARE_REVOKED", "该分享视图已撤销");
        }
        if (Boolean.TRUE.equals(sv.get("dataset_archived"))) {
            throw new ApiError(403, "DATASET_ARCHIVED", "所属数据集已归档，分享已停止");
        }
        long svId = asLong(sv.get("id"));
        long wid = asLong(sv.get("workspace_id"));
        long did = asLong(sv.get("dataset_id"));

        Map<String, Object> tokenRow = null;
        String tokenAuthMode = "TOKEN_ONLY";
        if ("SHARE".equals(actor.actorType())) {
            if (!Objects.equals(actor.boundShareViewId(), svId)) {
                throw new ApiError(403, "SCOPE_DENIED", "分享令牌与目标视图不匹配");
            }
            if (requiredScope != null && !actor.hasScope(requiredScope) && !actor.hasScope("share:all")) {
                throw new ApiError(403, "SCOPE_DENIED", "分享令牌缺少权限：" + requiredScope);
            }
            tokenRow = repo.findTokenById(actor.actorTokenId())
                    .orElseThrow(() -> new ApiError(401, "UNAUTHORIZED", "分享令牌无效"));
            if (tokenRow.get("revoked_at") != null) {
                throw new ApiError(401, "UNAUTHORIZED", "分享令牌已吊销");
            }
            tokenAuthMode = Objects.toString(tokenRow.get("auth_mode"), "TOKEN_ONLY");
            String passcodeHash = (String) tokenRow.get("passcode_hash");
            if (passcodeHash != null && !passcodeHash.isBlank()) {
                if (passcode == null || !auth.matchesPassword(passcode, passcodeHash)) {
                    throw new ApiError(403, "PASSCODE_INVALID", "提取码错误或缺失");
                }
            }
        } else {
            auth.requireWorkspaceMember(actor, wid);
            auth.assertDatasetAcl(actor, wid, did, "READ");
        }

        String effectiveAuthMode = stricterAuthMode(String.valueOf(sv.get("auth_mode")), tokenAuthMode);
        if ("LOGIN_REQUIRED".equals(effectiveAuthMode) && actor.userId() <= 0) {
            throw new ApiError(401, "LOGIN_REQUIRED", "该分享视图要求登录身份验证（请附带会话 Cookie 或 X-User-Authorization）");
        }

        // Resolve effective revision
        long effectiveRevId;
        if ("MATERIALIZED_BRANCH".equals(String.valueOf(sv.get("mode")))) {
            Long matRev = asLong(sv.get("materialized_rev_id"));
            if (matRev == null || !"PUBLISHED".equals(Objects.toString(sv.get("mat_rev_state"), ""))) {
                throw new ApiError(409, "SHARE_UNAVAILABLE", "物化分享视图尚不可用或已撤回");
            }
            effectiveRevId = matRev;
        } else {
            Long revId = asLong(sv.get("revision_id"));
            if (revId == null) revId = asLong(sv.get("branch_head_rev_id"));
            if (revId == null || !"PUBLISHED".equals(Objects.toString(sv.get("target_rev_state"), ""))) {
                throw new ApiError(409, "SHARE_UNAVAILABLE", "分享源修订不可用或已撤回");
            }
            datasets.assertNoWithdrawnDirectUpstream(wid, did);
            effectiveRevId = revId;
        }

        String actorIdentifier = actor.userId() > 0 ? "user:" + actor.userId() : "token:" + actor.actorTokenId();
        if (requireDuaAccepted && Boolean.TRUE.equals(sv.get("require_dua"))) {
            String duaVer = String.valueOf(sv.get("dua_version"));
            if (!repo.hasDuaAcceptance(svId, duaVer, actorIdentifier)) {
                throw new ApiError(403, "DUA_REQUIRED", "访问前须签署数据使用协议 (DUA) v" + duaVer, false,
                        Map.of("dua_version", duaVer, "dua_text_md", Objects.toString(sv.get("dua_text_md"), "")));
            }
        }
        return new VerifiedShare(sv, tokenRow, effectiveAuthMode, actorIdentifier, effectiveRevId);
    }

    public Map<String, Object> getShareInfo(Principal actor, String shareId, String passcode) {
        var vs = verifyShareAccess(actor, shareId, passcode, "share:read", false);
        var sv = vs.view();
        long svId = asLong(sv.get("id"));
        String duaVer = String.valueOf(sv.get("dua_version"));
        boolean requireDua = Boolean.TRUE.equals(sv.get("require_dua"));
        boolean duaAccepted = !requireDua || repo.hasDuaAcceptance(svId, duaVer, vs.actorIdentifier());
        // Strictly zero raw storage keys, asset IDs, or internal paths
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("share_id", sv.get("public_id"));
        out.put("name", sv.get("name"));
        out.put("description", sv.get("description"));
        out.put("mode", sv.get("mode"));
        out.put("dataset_slug", sv.get("dataset_slug"));
        out.put("allowed_columns", parseStringList(sv.get("allowed_columns_json")));
        out.put("allow_query", sv.get("allow_query"));
        out.put("allow_download", sv.get("allow_download"));
        out.put("effective_auth_mode", vs.effectiveAuthMode());
        out.put("require_dua", requireDua);
        out.put("dua_version", duaVer);
        out.put("dua_text_md", requireDua ? Objects.toString(sv.get("dua_text_md"), "") : "");
        out.put("dua_accepted", duaAccepted);
        out.put("rule_version", sv.get("rule_version"));
        return out;
    }

    @Transactional
    public Map<String, Object> acceptDua(Principal actor, String shareId, String passcode, String remoteIp) {
        var vs = verifyShareAccess(actor, shareId, passcode, "share:read", false);
        var sv = vs.view();
        long svId = asLong(sv.get("id"));
        String duaVer = String.valueOf(sv.get("dua_version"));
        repo.insertDuaAcceptance(svId, duaVer, actor.actorType(),
                actor.userId() > 0 ? actor.userId() : null,
                actor.actorTokenId(), vs.actorIdentifier(), remoteIp);
        audit.record(asLong(sv.get("workspace_id")), asLong(sv.get("dataset_id")), vs.effectiveRevisionId(),
                actor, "dua_accept", "share_view", String.valueOf(svId),
                null, "SUCCESS", shareId + " v" + duaVer, Map.of("actor", vs.actorIdentifier()));
        return Map.of("ok", true, "share_id", shareId, "dua_version", duaVer, "dua_accepted", true);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> queryShareView(Principal actor, String shareId, String passcode, Map<String, Object> body) {
        var vs = verifyShareAccess(actor, shareId, passcode, "share:query", true);
        var sv = vs.view();
        check(Boolean.TRUE.equals(sv.get("allow_query")), 403, "FORBIDDEN", "该视图未开放查询能力");
        List<String> allowedCols = parseStringList(sv.get("allowed_columns_json"));
        List<Map<String, Object>> viewFilters = parseListMap(sv.get("row_filters_json"));
        Map<String, String> maskingRules = parseStringMap(sv.get("masking_rules_json"));

        List<String> requestedSelect = body.get("select") instanceof List<?> l
                ? l.stream().map(String::valueOf).map(String::strip).filter(s -> !s.isEmpty()).toList()
                : List.of();
        List<Map<String, Object>> extraFilters = body.get("filters") instanceof List<?> l
                ? l.stream().filter(Map.class::isInstance)
                    .<Map<String, Object>>map(m -> new LinkedHashMap<>((Map<String, Object>) m)).toList()
                : List.of();
        if (!allowedCols.isEmpty()) {
            Set<String> allowedSet = new LinkedHashSet<>(allowedCols);
            for (String c : requestedSelect) {
                if (!allowedSet.contains(c)) throw new ApiError(403, "COLUMN_NOT_ALLOWED", "无权投影未授权列：" + c);
            }
            for (var f : extraFilters) {
                String fld = Objects.toString(f.get("field"), "");
                if (!allowedSet.contains(fld)) throw new ApiError(403, "COLUMN_NOT_ALLOWED", "无权过滤未授权列：" + fld);
            }
        }
        List<Map<String, Object>> allFilters = new ArrayList<>(viewFilters);
        allFilters.addAll(extraFilters);

        boolean alreadyMaterialized = "MATERIALIZED_BRANCH".equals(String.valueOf(sv.get("mode")));
        List<Map<String, Object>> rows = collectMaskedRows(
                vs.effectiveRevisionId(),
                alreadyMaterialized ? List.of() : allowedCols,
                alreadyMaterialized ? extraFilters : allFilters,
                alreadyMaterialized ? Map.of() : maskingRules,
                requestedSelect,
                shareId
        );
        int limit = body.get("limit") instanceof Number n ? Math.max(1, Math.min(200, n.intValue())) : 50;
        int offset = body.get("offset") instanceof Number n ? Math.max(0, n.intValue()) : 0;
        int end = Math.min(rows.size(), offset + limit);
        List<Map<String, Object>> pageRows = offset >= rows.size() ? List.of() : rows.subList(offset, end);
        List<String> outCols = determineColumns(pageRows.isEmpty() ? rows : pageRows,
                requestedSelect.isEmpty() ? allowedCols : requestedSelect);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("share_id", shareId);
        out.put("rule_version", sv.get("rule_version"));
        out.put("total", rows.size());
        out.put("columns", outCols);
        out.put("rows", pageRows);
        return out;
    }

    @Transactional
    public ShareDownloadPayload downloadShareView(Principal actor, String shareId, String passcode, String format) {
        var vs = verifyShareAccess(actor, shareId, passcode, "share:download", true);
        var sv = vs.view();
        check(Boolean.TRUE.equals(sv.get("allow_download")), 403, "FORBIDDEN", "该视图未开放下载能力");

        boolean alreadyMaterialized = "MATERIALIZED_BRANCH".equals(String.valueOf(sv.get("mode")));
        List<String> allowedCols = parseStringList(sv.get("allowed_columns_json"));
        List<Map<String, Object>> viewFilters = parseListMap(sv.get("row_filters_json"));
        Map<String, String> maskingRules = parseStringMap(sv.get("masking_rules_json"));

        List<Map<String, Object>> rows = collectMaskedRows(
                vs.effectiveRevisionId(),
                alreadyMaterialized ? List.of() : allowedCols,
                alreadyMaterialized ? List.of() : viewFilters,
                alreadyMaterialized ? Map.of() : maskingRules,
                List.of(),
                shareId
        );
        List<String> cols = determineColumns(rows, allowedCols);
        boolean isJsonl = "jsonl".equalsIgnoreCase(format);
        byte[] bytes = isJsonl ? renderJsonl(rows) : renderCsv(cols, rows);

        if (vs.token() != null) {
            long tokenId = asLong(vs.token().get("id"));
            int reserved = repo.reserveDownloadQuota(tokenId, bytes.length);
            if (reserved != 1) {
                throw new ApiError(429, "QUOTA_EXCEEDED", "分享令牌下载次数或流量配额已耗尽");
            }
        }

        UUID receiptId = UUID.randomUUID();
        String receiptHash = sha256Hex(receiptId + "|" + shareId + "|" + vs.actorIdentifier() + "|" + bytes.length + "|" + sha256Hex(bytes));
        repo.insertDownloadReceipt(receiptId, asLong(sv.get("workspace_id")), asLong(sv.get("dataset_id")),
                vs.effectiveRevisionId(), asLong(sv.get("id")),
                actor.actorTokenId(), vs.actorIdentifier(), bytes.length, bytes.length, rows.size(), receiptHash);
        audit.record(asLong(sv.get("workspace_id")), asLong(sv.get("dataset_id")), vs.effectiveRevisionId(),
                actor, "share_download", "share_view", shareId,
                null, "SUCCESS", "bytes=" + bytes.length + " rows=" + rows.size(),
                Map.of("receipt_id", receiptId.toString()));

        String ext = isJsonl ? ".jsonl" : ".csv";
        String ctype = isJsonl ? "application/x-ndjson; charset=utf-8" : "text/csv; charset=utf-8";
        return new ShareDownloadPayload(bytes, shareId + ext, ctype, receiptId, receiptHash, rows.size());
    }

    // ---- Isolated External Contribution (/api/v3/contrib/...) ----

    @Transactional
    public Map<String, Object> createContribSession(Principal actor, Map<String, Object> body) {
        check("CONTRIB".equals(actor.actorType()) && actor.actorTokenId() != null, 403, "SCOPE_DENIED", "仅限外部投稿令牌调用");
        check(actor.hasScope("contrib:upload"), 403, "SCOPE_DENIED", "投稿令牌缺少 contrib:upload 权限");
        long wid = actor.tokenWorkspaceId();
        long did = actor.boundDatasetId();
        long targetBranchId = actor.boundBranchId();

        var ds = branchRepo.findDataset(wid, did);
        if (Boolean.TRUE.equals(ds.get("archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "目标数据集已归档，停止接收投稿");
        }
        String batchCode = "CTB-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
        String tokPrefix = actor.username().replace("contrib:", "").replaceAll("[^a-zA-Z0-9_-]", "");
        String branchName = "contrib/" + tokPrefix + "/" + batchCode;

        branchRepo.lockDataset(wid, did);
        long contribBranchId = branchRepo.insertBranch(did, branchName, null, false, false, true, "{}", null);
        int nextNum = branchRepo.maxRevisionNumber(did) + 1;
        String title = Objects.toString(body.get("title"), "外部投稿 " + batchCode).strip();
        String note = Objects.toString(body.get("note"), "").strip();
        long contribRevId = branchRepo.createEmptyDraftRevisionOnBranch(did, contribBranchId, nextNum, title, note, null);

        UUID taskId = UUID.randomUUID();
        transferRepo.insertContribTask(taskId, batchCode, wid, did, contribRevId,
                actor.actorTokenId(), actor.username(), "append", 1L, note,
                Timestamp.from(Instant.now().plus(Duration.ofDays(7))));
        audit.record(wid, did, contribRevId, actor, "contrib_session_create", "upload_task", taskId.toString(),
                taskId, "SUCCESS", branchName, Map.of("target_branch_id", targetBranchId));

        // Zero source dataset file listing returned!
        return Map.of(
                "session_id", taskId.toString(),
                "batch_code", batchCode,
                "branch_name", branchName,
                "revision_id", contribRevId,
                "target_branch_id", targetBranchId
        );
    }

    @Transactional
    public Map<String, Object> uploadContribFile(Principal actor, UUID sessionId, MultipartFile file,
                                                 String subset, String split, String relPath, String sampleId) throws IOException {
        check("CONTRIB".equals(actor.actorType()) && actor.actorTokenId() != null, 403, "SCOPE_DENIED", "仅限外部投稿令牌调用");
        var task = repo.findContribTask(sessionId, actor.actorTokenId())
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "投稿会话不存在或无权访问"));
        if (Boolean.TRUE.equals(task.get("dataset_archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "目标数据集已归档");
        }
        check("TRANSFERRING".equals(String.valueOf(task.get("state"))), 409, "CONFLICT", "当前投稿会话不可继续上传");
        check(!file.isEmpty(), "不接受空文件");

        // Atomically reserve byte quota on contrib token
        if (repo.reserveUploadQuota(actor.actorTokenId(), file.getSize()) != 1) {
            throw new ApiError(429, "QUOTA_EXCEEDED", "投稿令牌流量配额已耗尽");
        }

        long wid = asLong(task.get("workspace_id"));
        long did = asLong(task.get("dataset_id"));
        long rid = asLong(task.get("revision_id"));
        String cleanSubset = (subset == null || subset.isBlank()) ? "default" : subset.strip();
        String cleanSplit = (split == null || split.isBlank()) ? "other" : split.strip();
        String name = (relPath != null && !relPath.isBlank())
                ? LocalLakeStore.normalizeEntryPath(relPath)
                : LocalLakeStore.normalizeEntryPath(Objects.toString(file.getOriginalFilename(), "upload.bin"));
        check(LocalLakeStore.isSafeRelativePath(name), "文件名或相对路径无效");
        check(Set.of("train", "validation", "test", "other").contains(cleanSplit), "分片无效");

        String kind = WorkerRunner.classifyKind(name);
        StorageService.StoredObject stored = store.storeDirect(wid, file.getInputStream(), file.getSize());
        Path rawPath = store.resolveVerified(stored.storageKey(), stored.sha256());
        datasetRepo.insertAsset(stored.assetId(), wid, stored.storageKey(), stored.sha256(), stored.bytes(), kind);
        cas.registerAssetInCas(wid, stored.assetId(), stored.storageKey(), stored.sha256());
        int rows = 0;
        if (WorkerRunner.isStructured(kind)) {
            var res = worker.inspectStructuredAndStageRows(stored.assetId(), rawPath, kind, "{}", "", null);
            if (res.error() != null) throw new ApiError(422, "STRUCTURE_ERROR", res.error());
            rows = res.rows();
            datasetRepo.updateAssetCounts(stored.assetId(), rows, res.missing(), res.duplicates());
            if (rows > 0) cas.materializeParquetForAsset(wid, stored.assetId(), stored.storageKey(), stored.sha256(), kind, rows);
        }
        long entryId = datasetRepo.insertManifestEntry(rid, stored.assetId(), cleanSubset, cleanSplit, name, kind,
                sampleId == null ? "" : sampleId.strip());
        audit.record(wid, did, rid, actor, "contrib_upload", "manifest_entry", String.valueOf(entryId),
                sessionId, "SUCCESS", name + " (" + stored.bytes() + "B)", Map.of("rows", rows));
        return Map.of("ok", true, "entry_id", entryId, "path", name, "bytes", stored.bytes(), "rows", rows, "sha256", stored.sha256());
    }

    @Transactional
    public Map<String, Object> submitContribSession(Principal actor, UUID sessionId, Map<String, Object> body) {
        check("CONTRIB".equals(actor.actorType()) && actor.actorTokenId() != null, 403, "SCOPE_DENIED", "仅限外部投稿令牌调用");
        var task = repo.findContribTask(sessionId, actor.actorTokenId())
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "投稿会话不存在或无权访问"));
        if (Boolean.TRUE.equals(task.get("dataset_archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "目标数据集已归档");
        }
        check("TRANSFERRING".equals(String.valueOf(task.get("state"))), 409, "CONFLICT", "该投稿会话已提交");
        long wid = asLong(task.get("workspace_id"));
        long did = asLong(task.get("dataset_id"));
        long rid = asLong(task.get("revision_id"));
        check(repo.countRevisionFiles(rid) > 0, "请先上传至少一个文件后再提交投稿");

        var rev = branchRepo.findRevision(did, rid);
        long contribBranchId = asLong(rev.get("branch_id"));
        long targetBranchId = actor.boundBranchId();

        String manifestDigest = sha256Hex("contrib:" + rid + ":" + sessionId);
        repo.updateRevisionManifestDigest(rid, manifestDigest);
        qualityGate.evaluateAndFreezeForPublish(null, wid, did, rid);

        String commitDigest = DatasetService.computeCommitDigest(did, ((Number) rev.get("number")).intValue(),
                null, manifestDigest, "", Objects.toString(rev.get("title"), ""));
        branchRepo.publishRevisionDirect(rid, manifestDigest, commitDigest, actor.userId() > 0 ? actor.userId() : null);
        branchRepo.updateBranchHeadCas(contribBranchId, null, rid);
        repo.markContribTaskState(sessionId, "INGESTED");

        // Auto-open MR targeting configured branch with created_by = NULL (zero admin borrowing!)
        String mrTitle = Objects.toString(body.get("title"), "外部投稿 " + task.get("code")).strip();
        String mrDesc = Objects.toString(body.get("description"), "由隔离投稿令牌自动发起的合并请求").strip();
        var mr = mergeRequests.createMergeRequestFromContrib(wid, did, contribBranchId, targetBranchId,
                mrTitle, mrDesc, actor.username());
        audit.record(wid, did, rid, actor, "contrib_submit", "merge_request", String.valueOf(mr.get("id")),
                sessionId, "SUCCESS", "MR #" + mr.get("id") + " -> branch " + targetBranchId, Map.of());
        return Map.of(
                "ok", true,
                "session_id", sessionId.toString(),
                "contrib_revision_id", rid,
                "merge_request_id", mr.get("id"),
                "merge_request_state", mr.get("state")
        );
    }

    // ---- Helpers ----

    private List<Map<String, Object>> collectMaskedRows(long revId, List<String> allowedCols,
                                                        List<Map<String, Object>> filters,
                                                        Map<String, String> maskingRules,
                                                        List<String> requestedSelect,
                                                        String salt) {
        List<Map<String, Object>> out = new ArrayList<>();
        rowReader.streamRevisionRows(revId, 500, jsonLine -> {
            try {
                Map<String, Object> raw = mapper.readValue(jsonLine, new TypeReference<>() {});
                for (var f : filters) {
                    if (!matchesFilter(raw, f)) return;
                }
                out.add(projectAndMaskRow(raw, allowedCols, requestedSelect, maskingRules, salt));
            } catch (ApiError ae) {
                throw ae;
            } catch (Exception ignored) {}
        });
        return out;
    }

    private static List<String> determineColumns(List<Map<String, Object>> rows, List<String> fallback) {
        if (fallback != null && !fallback.isEmpty()) return fallback;
        Set<String> cols = new LinkedHashSet<>();
        for (var r : rows) cols.addAll(r.keySet());
        return new ArrayList<>(cols);
    }

    private static byte[] renderCsv(List<String> cols, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(",", cols.stream().map(ShareAndAclService::csvEscape).toList())).append('\n');
        for (var r : rows) {
            List<String> vals = new ArrayList<>(cols.size());
            for (String c : cols) {
                Object v = r.get(c);
                vals.add(csvEscape(v == null ? "" : String.valueOf(v)));
            }
            sb.append(String.join(",", vals)).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] renderJsonl(List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        for (var r : rows) {
            sb.append(toJson(r)).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csvEscape(String s) {
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static String normalizeScopes(Object raw) {
        if (raw == null) return "";
        if (raw instanceof List<?> list) {
            return String.join(",", list.stream().map(String::valueOf).map(String::strip).filter(s -> !s.isEmpty()).toList());
        }
        return String.valueOf(raw).strip();
    }

    private List<String> parseStringList(Object raw) {
        if (raw == null) return List.of();
        try { return mapper.readValue(raw.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private List<Map<String, Object>> parseListMap(Object raw) {
        if (raw == null) return List.of();
        try { return mapper.readValue(raw.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private Map<String, String> parseStringMap(Object raw) {
        if (raw == null) return Map.of();
        try { return mapper.readValue(raw.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }

    private String toJson(Object obj) {
        try { return mapper.writeValueAsString(obj); } catch (Exception e) { return "{}"; }
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    private static String sha256Hex(String s) {
        return sha256Hex(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
