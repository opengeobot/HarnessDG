package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.McpService;
import io.harnessdg.common.model.Principal;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * MCP 2025-11-25 Streamable HTTP endpoint (zero JdbcTemplate).
 */
@RestController
@RequestMapping("/api/v3/mcp")
public class McpController {
    private final McpService mcp;

    public McpController(McpService mcp) {
        this.mcp = mcp;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> getNotAllowed() {
        return ResponseEntity.status(405)
                .header(HttpHeaders.ALLOW, "POST")
                .header("MCP-Protocol-Version", McpService.PROTOCOL_VERSION)
                .body(Map.of("code", "METHOD_NOT_ALLOWED", "message", "仅支持 Streamable HTTP POST 传输"));
    }

    @PostMapping
    public ResponseEntity<?> post(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @RequestHeader(value = "Origin", required = false) String origin,
            @RequestBody Map<String, Object> body) {
        var res = mcp.handle(actor, origin, body);
        var builder = ResponseEntity.status(res.status())
                .header("MCP-Protocol-Version", McpService.PROTOCOL_VERSION);
        if (res.body() == null) {
            return builder.build();
        }
        return builder.body(res.body());
    }
}
