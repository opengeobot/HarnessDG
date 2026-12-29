package io.harnessdg.controller;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.BgJobService;
import io.harnessdg.common.service.CasService;
import io.harnessdg.common.spi.DuckDbEngine;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * V3 system endpoints: DuckDB health probe, persistent background job queue (bg_job),
 * and workspace-isolated CAS + Parquet storage operations.
 * Strictly zero JdbcTemplate calls inside Controller.
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}")
public class V3SystemController {
    private final AuthService auth;
    private final DuckDbEngine duckDb;
    private final BgJobService bgJobs;
    private final CasService cas;

    public V3SystemController(AuthService auth, DuckDbEngine duckDb, BgJobService bgJobs, CasService cas) {
        this.auth = auth;
        this.duckDb = duckDb;
        this.bgJobs = bgJobs;
        this.cas = cas;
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

    @PostMapping("/storage/backfill")
    public Map<String, Object> backfillStorage(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @RequestParam(defaultValue = "true") boolean includeParquet) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        return cas.backfillWorkspace(wid, includeParquet);
    }

    @GetMapping("/storage/ledger")
    public List<Map<String, Object>> storageLedger(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @RequestParam(defaultValue = "100") int limit) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        return cas.listLedger(wid, limit);
    }

    @PostMapping("/storage/gc/dry-run")
    public Map<String, Object> dryRunGc(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        return cas.dryRunGc(wid);
    }

    @PostMapping("/storage/cas/{sha256}/corrupt")
    public Map<String, Object> markCasCorrupt(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @PathVariable String sha256,
            @RequestBody Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        boolean corrupt = Boolean.TRUE.equals(body.get("corrupt"));
        cas.setCorrupt(wid, sha256, corrupt);
        return Map.of("ok", true, "sha256", sha256, "corrupt", corrupt);
    }
}
