package io.harnessdg.dataset.controller;

import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.QualityGateService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * V3 tiered quality gate & WARNING waiver endpoints (zero JdbcTemplate).
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}/datasets/{did}/revisions/{rid}/quality")
public class V3QualityController {
    private final QualityGateService quality;

    public V3QualityController(QualityGateService quality) {
        this.quality = quality;
    }

    @PostMapping("/evaluate")
    public Map<String, Object> evaluate(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        return quality.evaluateRevision(actor, wid, did, rid, false);
    }

    @GetMapping("/report")
    public Map<String, Object> getReport(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        return quality.getLatestReport(actor, wid, did, rid);
    }

    @PostMapping("/waivers")
    public Map<String, Object> createWaiver(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
            @RequestBody Map<String, Object> body) {
        return quality.createWaiver(actor, wid, did, rid, body);
    }

    @GetMapping("/waivers")
    public List<Map<String, Object>> listWaivers(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        return quality.listWaivers(actor, wid, did, rid);
    }
}
