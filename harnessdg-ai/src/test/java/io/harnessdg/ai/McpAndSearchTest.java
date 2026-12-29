package io.harnessdg.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.service.AiQueryService;
import io.harnessdg.ai.service.McpService;
import io.harnessdg.ai.service.SearchService;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.BranchService;
import io.harnessdg.dataset.service.MergeRequestService;
import io.harnessdg.dataset.service.QualityGateService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class McpAndSearchTest {
    private McpService newMcp(boolean enabled) {
        return new McpService(
                mock(AuthService.class), mock(SearchService.class), mock(AiQueryService.class),
                mock(BranchService.class), mock(MergeRequestService.class), mock(QualityGateService.class),
                new ObjectMapper(), enabled, "http://localhost,http://127.0.0.1"
        );
    }

    @Test
    void negotiatesProtocolAndHandlesNotificationsAndOrigin() {
        McpService mcp = newMcp(true);
        Principal p = new Principal(1L, "u", "U", false, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("mcp:read", "dataset:read"), "PAT", 1L, null, null, null);

        var init = mcp.handle(p, "http://127.0.0.1:52023", Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize"));
        assertEquals(200, init.status());
        @SuppressWarnings("unchecked")
        var initRes = (Map<String, Object>) init.body().get("result");
        assertEquals(McpService.PROTOCOL_VERSION, initRes.get("protocolVersion"));

        var notif = mcp.handle(p, "http://localhost", Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
        assertEquals(202, notif.status());
        assertNull(notif.body());

        var badOrigin = mcp.handle(p, "https://evil.example.com", Map.of("jsonrpc", "2.0", "id", 2, "method", "ping"));
        assertEquals(403, badOrigin.status());
    }

    @Test
    void enforcesDualMcpScopeAndForbidsApproveOrMergeTools() {
        McpService mcp = newMcp(true);
        Principal noMcpScope = new Principal(1L, "u", "U", false, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("dataset:read"), "PAT", 1L, null, null, null);
        var denied = mcp.handle(noMcpScope, null, Map.of(
                "jsonrpc", "2.0", "id", 3, "method", "tools/call",
                "params", Map.of("name", "search_datasets", "arguments", Map.of("workspace_id", 1))
        ));
        assertEquals(403, denied.status());

        Principal readOnlyMcp = new Principal(1L, "u", "U", false, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("mcp:read", "dataset:read"), "PAT", 2L, null, null, null);
        var govDenied = mcp.handle(readOnlyMcp, null, Map.of(
                "jsonrpc", "2.0", "id", 4, "method", "tools/call",
                "params", Map.of("name", "create_merge_request", "arguments", Map.of("workspace_id", 1, "dataset_id", 1))
        ));
        assertEquals(403, govDenied.status());

        var approveBlocked = mcp.handle(readOnlyMcp, null, Map.of(
                "jsonrpc", "2.0", "id", 5, "method", "tools/call",
                "params", Map.of("name", "approve_mr", "arguments", Map.of("workspace_id", 1, "dataset_id", 1))
        ));
        assertNotNull(approveBlocked.body().get("error"));
    }

    @Test
    void toolsListExcludesApproveAndMergeTools() {
        McpService mcp = newMcp(true);
        Principal p = new Principal(1L, "u", "U", false, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("mcp:read"), "PAT", 1L, null, null, null);
        var list = mcp.handle(p, null, Map.of("jsonrpc", "2.0", "id", 6, "method", "tools/list"));
        String json = list.body().toString();
        assertFalse(json.contains("approve_mr"));
        assertFalse(json.contains("merge_mr"));
        assertTrue(json.contains("search_datasets"));
    }
}
