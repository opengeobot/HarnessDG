package io.harnessdg.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.BranchService;
import io.harnessdg.dataset.service.MergeRequestService;
import io.harnessdg.dataset.service.QualityGateService;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * MCP 2025-11-25 Streamable HTTP service (PRD §38.3):
 * - Protocol negotiation, Origin validation, notifications -> 202, GET -> 405.
 * - Dual enforcement: BOTH MCP scope (mcp:read / mcp:govern) AND underlying workspace/dataset ACL.
 * - Strictly forbids AI Agents from approving, publishing, or merging protected branches.
 */
@Service
public class McpService {
    public static final String PROTOCOL_VERSION = "2025-11-25";

    public record McpHttpResult(int status, Map<String, Object> body) {}

    private final AuthService auth;
    private final SearchService search;
    private final AiQueryService aiQuery;
    private final BranchService branches;
    private final MergeRequestService mergeRequests;
    private final QualityGateService qualityGate;
    private final ObjectMapper mapper;
    private final boolean mcpEnabled;
    private final List<String> allowedOrigins;

    public McpService(
            AuthService auth, SearchService search, AiQueryService aiQuery,
            BranchService branches, MergeRequestService mergeRequests, QualityGateService qualityGate,
            ObjectMapper mapper,
            @Value("${dg.mcp.enabled:true}") boolean mcpEnabled,
            @Value("${dg.mcp.allowed-origins:http://localhost,http://127.0.0.1}") String allowedOriginsCsv
    ) {
        this.auth = auth;
        this.search = search;
        this.aiQuery = aiQuery;
        this.branches = branches;
        this.mergeRequests = mergeRequests;
        this.qualityGate = qualityGate;
        this.mapper = mapper;
        this.mcpEnabled = mcpEnabled;
        this.allowedOrigins = Arrays.stream(allowedOriginsCsv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    public boolean isOriginAllowed(String origin) {
        if (origin == null || origin.isBlank()) return true;
        String o = origin.strip();
        for (String prefix : allowedOrigins) {
            if (o.equals(prefix) || o.startsWith(prefix + ":") || o.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public McpHttpResult handle(Principal actor, String origin, Map<String, Object> req) {
        if (!mcpEnabled) {
            return new McpHttpResult(503, Map.of("code", "MCP_DISABLED", "message", "MCP 服务已关闭"));
        }
        if (!isOriginAllowed(origin)) {
            return new McpHttpResult(403, Map.of("code", "ORIGIN_FORBIDDEN", "message", "不允许的 Origin 来源：" + origin));
        }
        String method = Objects.toString(req.get("method"), "");
        Object id = req.get("id");

        // Notifications return 202 Accepted with empty body
        if (method.startsWith("notifications/") || (id == null && !method.isEmpty())) {
            return new McpHttpResult(202, null);
        }

        Map<String, Object> params = req.get("params") instanceof Map<?, ?> p
                ? (Map<String, Object>) p : Map.of();

        return switch (method) {
            case "initialize" -> new McpHttpResult(200, rpcOk(id, Map.of(
                    "protocolVersion", PROTOCOL_VERSION,
                    "capabilities", Map.of("tools", Map.of("listChanged", false)),
                    "serverInfo", Map.of("name", "harnessdg-mcp", "version", "3.0.0")
            )));
            case "ping" -> new McpHttpResult(200, rpcOk(id, Map.of()));
            case "tools/list" -> new McpHttpResult(200, rpcOk(id, Map.of("tools", toolDefinitions())));
            case "tools/call" -> handleToolCall(actor, id, params);
            default -> new McpHttpResult(200, rpcError(id, -32601, "Method not found: " + method));
        };
    }

    @SuppressWarnings("unchecked")
    private McpHttpResult handleToolCall(Principal actor, Object id, Map<String, Object> params) {
        String name = Objects.toString(params.get("name"), "").strip();
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> a
                ? new LinkedHashMap<>((Map<String, Object>) a) : new LinkedHashMap<>();

        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("approve") || lower.contains("merge_mr") || lower.equals("merge_merge_request")
                || lower.contains("publish") || lower.contains("withdraw")) {
            return new McpHttpResult(200, rpcError(id, -32003,
                    "MCP Agent 严禁直接批准、发布、撤回或合并保护分支"));
        }

        try {
            Object result;
            switch (name) {
                case "search_datasets" -> {
                    requireMcpScope(actor, "mcp:read");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    result = search.search(actor, wid, args);
                }
                case "get_dataset_profile" -> {
                    requireMcpScope(actor, "mcp:read");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    long did = reqLong(args, "dataset_id", null);
                    Long rid = args.get("revision_id") instanceof Number n ? n.longValue() : null;
                    result = aiQuery.datasetProfile(actor, wid, did, rid);
                }
                case "query_dataset" -> {
                    requireMcpScope(actor, "mcp:read");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    long did = reqLong(args, "dataset_id", null);
                    result = aiQuery.queryRows(actor, wid, did, args);
                }
                case "get_lineage" -> {
                    requireMcpScope(actor, "mcp:read");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    long did = reqLong(args, "dataset_id", null);
                    int depth = args.get("depth") instanceof Number n ? n.intValue() : 5;
                    result = branches.getMultiHopLineage(actor, wid, did, depth);
                }
                case "get_quality_report" -> {
                    requireMcpScope(actor, "mcp:read");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    long did = reqLong(args, "dataset_id", null);
                    long rid = reqLong(args, "revision_id", null);
                    result = qualityGate.getLatestReport(actor, wid, did, rid);
                }
                case "create_branch" -> {
                    requireMcpScope(actor, "mcp:govern");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    long did = reqLong(args, "dataset_id", null);
                    args.put("is_protected", false); // MCP Agent cannot create protected branches
                    result = branches.createBranch(actor, wid, did, args);
                }
                case "create_merge_request" -> {
                    requireMcpScope(actor, "mcp:govern");
                    long wid = reqLong(args, "workspace_id", actor.tokenWorkspaceId());
                    long did = reqLong(args, "dataset_id", null);
                    result = mergeRequests.createMergeRequest(actor, wid, did, args);
                }
                default -> {
                    return new McpHttpResult(200, rpcError(id, -32602, "Unknown tool: " + name));
                }
            }
            String text = mapper.writeValueAsString(result);
            return new McpHttpResult(200, rpcOk(id, Map.of(
                    "content", List.of(Map.of("type", "text", "text", text)),
                    "isError", false
            )));
        } catch (ApiError ae) {
            int code = ae.status == 403 || ae.status == 401 ? -32003 : -32000;
            if (ae.status == 403 || ae.status == 401) {
                return new McpHttpResult(ae.status, rpcError(id, code, ae.code + ": " + ae.getMessage()));
            }
            return new McpHttpResult(200, rpcError(id, code, ae.code + ": " + ae.getMessage()));
        } catch (Exception ex) {
            return new McpHttpResult(200, rpcError(id, -32603, "Internal error: " + ex.getMessage()));
        }
    }

    private void requireMcpScope(Principal actor, String needed) {
        if (actor == null) throw new ApiError(401, "UNAUTHORIZED", "请先认证");
        if (actor.isWeb()) return;
        if (actor.hasScope("admin:all") || actor.hasScope("*")) return;
        if (!actor.hasScope(needed)) {
            throw new ApiError(403, "SCOPE_DENIED", "MCP 工具需要令牌 Scope：" + needed);
        }
    }

    private static long reqLong(Map<String, Object> args, String key, Long fallback) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.longValue();
        if (fallback != null) return fallback;
        throw new ApiError(422, "VALIDATION_ERROR", "缺少参数：" + key);
    }

    private static List<Map<String, Object>> toolDefinitions() {
        return List.of(
                tool("search_datasets", "检索工作区数据集（遵循 ACL 过滤，支持中文与标识）", "mcp:read"),
                tool("get_dataset_profile", "获取数据集字段画像与统计信息", "mcp:read"),
                tool("query_dataset", "按条件、投影与聚合查询数据集记录", "mcp:read"),
                tool("get_lineage", "查询多跳上下游血缘及上游撤回状态", "mcp:read"),
                tool("get_quality_report", "查看指定版本质量门禁报告", "mcp:read"),
                tool("create_branch", "创建非保护实验分支（受控治理工具）", "mcp:govern"),
                tool("create_merge_request", "发起合并请求（禁止 Agent 直接批准或合并）", "mcp:govern")
        );
    }

    private static Map<String, Object> tool(String name, String desc, String scope) {
        return Map.of(
                "name", name,
                "description", desc + " [required scope: " + scope + "]",
                "inputSchema", Map.of("type", "object", "properties", Map.of())
        );
    }

    private static Map<String, Object> rpcOk(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> rpcError(Object id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }
}
