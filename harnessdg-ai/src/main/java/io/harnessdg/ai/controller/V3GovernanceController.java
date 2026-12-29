package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.AiGovernanceService;
import io.harnessdg.common.model.Principal;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * V3 AI governance endpoints (zero JdbcTemplate).
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}/ai/governance")
public class V3GovernanceController {
    private final AiGovernanceService governance;

    public V3GovernanceController(AiGovernanceService governance) {
        this.governance = governance;
    }

    @PostMapping("/jobs/{jid}/rerun-with-latest")
    public Map<String, Object> rerunWithLatest(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable UUID jid) {
        return governance.rerunWithLatest(actor, wid, jid);
    }
}
