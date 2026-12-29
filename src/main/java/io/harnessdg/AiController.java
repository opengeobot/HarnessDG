package io.harnessdg;

import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}/ai")
class AiController {
    private final AiQueryService aiQuery;
    private final AiGovernanceService governance;

    AiController(AiQueryService aiQuery, AiGovernanceService governance) {
        this.aiQuery = aiQuery;
        this.governance = governance;
    }

    @GetMapping("/context")
    Map<String, Object> context(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return aiQuery.workspaceContext(principal, wid);
    }

    @GetMapping("/catalog")
    Map<String, Object> catalog(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid,
                                @RequestParam(defaultValue = "") String q,
                                @RequestParam(defaultValue = "") String category,
                                @RequestParam(defaultValue = "") String tag,
                                @RequestParam(defaultValue = "") String modality,
                                @RequestParam(defaultValue = "") String task,
                                @RequestParam(defaultValue = "") String dataset_kind,
                                @RequestParam(defaultValue = "") String master_domain,
                                @RequestParam(defaultValue = "") String state,
                                @RequestParam(defaultValue = "20") int limit,
                                @RequestParam(defaultValue = "0") int offset) {
        return aiQuery.exploreCatalog(principal, wid, q, category, tag, modality, task, dataset_kind, master_domain, state, limit, offset);
    }

    @GetMapping("/datasets/{did}/profile")
    Map<String, Object> profile(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid, @PathVariable long did,
                                @RequestParam(required = false) Long revision_id) {
        return aiQuery.datasetProfile(principal, wid, did, revision_id);
    }

    @PostMapping("/datasets/{did}/query")
    Map<String, Object> query(@RequestAttribute(Principal.ATTR) Principal principal,
                              @PathVariable long wid, @PathVariable long did,
                              @RequestBody(required = false) Map<String, Object> body) {
        return aiQuery.queryRows(principal, wid, did, body == null ? Map.of() : body);
    }

    @GetMapping("/datasets/{did}/lineage")
    Map<String, Object> lineage(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid, @PathVariable long did) {
        return aiQuery.getLineage(principal, wid, did);
    }

    @GetMapping("/governance/providers")
    List<Map<String, Object>> providers(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return governance.listProviders(principal, wid);
    }

    @GetMapping("/governance/jobs")
    List<Map<String, Object>> jobs(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return governance.listJobs(principal, wid);
    }

    @GetMapping("/governance/jobs/{jid}")
    Map<String, Object> job(@RequestAttribute(Principal.ATTR) Principal principal,
                            @PathVariable long wid, @PathVariable UUID jid) {
        return governance.getJob(principal, wid, jid);
    }

    @PostMapping("/governance/jobs")
    Map<String, Object> createJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                  @PathVariable long wid, @RequestBody Map<String, Object> body) {
        return governance.createJob(principal, wid, body);
    }

    @PostMapping("/governance/jobs/{jid}/run")
    Map<String, Object> runJob(@RequestAttribute(Principal.ATTR) Principal principal,
                               @PathVariable long wid, @PathVariable UUID jid) {
        return governance.runJob(principal, wid, jid);
    }

    @PostMapping("/governance/jobs/{jid}/callback")
    Map<String, Object> callbackJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                    @PathVariable long wid, @PathVariable UUID jid,
                                    @RequestBody Map<String, Object> body) {
        return governance.callbackJob(principal, wid, jid, body);
    }
}
