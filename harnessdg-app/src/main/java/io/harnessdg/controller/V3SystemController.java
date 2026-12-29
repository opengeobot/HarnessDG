package io.harnessdg.controller;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.BgJobService;
import io.harnessdg.common.spi.DuckDbEngine;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * V3 system endpoints: DuckDB health probe & persistent background job queue (bg_job).
 * Strictly zero JdbcTemplate calls inside Controller.
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}")
public class V3SystemController {
    private final AuthService auth;
    private final DuckDbEngine duckDb;
    private final BgJobService bgJobs;

    public V3SystemController(AuthService auth, DuckDbEngine duckDb, BgJobService bgJobs) {
        this.auth = auth;
        this.duckDb = duckDb;
        this.bgJobs = bgJobs;
    }

    @GetMapping("/health/duckdb")
    public DuckDbEngine.HealthStatus duckDbHealth(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid) {
        auth.requireWorkspaceMember(actor, wid);
        return duckDb.healthProbe();
    }

    @GetMapping("/jobs")
    public List<Map<String, Object>> listJobs(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @RequestParam(required = false) String jobType,
            @RequestParam(required = false) String state,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        auth.requireWorkspaceMember(actor, wid);
        return bgJobs.listJobs(wid, jobType, state, limit, offset);
    }

    @GetMapping("/jobs/{jobId}")
    public Map<String, Object> getJob(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @PathVariable UUID jobId) {
        auth.requireWorkspaceMember(actor, wid);
        return bgJobs.getJob(wid, jobId);
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public Map<String, Object> cancelJob(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @PathVariable UUID jobId) {
        auth.requireWorkspaceRole(actor, wid, "editor", "reviewer");
        return bgJobs.cancelJob(wid, jobId);
    }
}
