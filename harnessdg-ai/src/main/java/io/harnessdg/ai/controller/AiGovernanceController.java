package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.AiEtlService;
import io.harnessdg.ai.service.AiGovernanceService;
import io.harnessdg.common.model.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}/ai/governance")
public class AiGovernanceController {
    private final AiGovernanceService governance;
    private final AiEtlService etl;

    public AiGovernanceController(AiGovernanceService governance, AiEtlService etl) {
        this.governance = governance;
        this.etl = etl;
    }

    @GetMapping("/providers")
    public List<Map<String, Object>> providers(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return governance.listProviders(principal, wid);
    }

    @GetMapping("/jobs")
    public Object jobs(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid,
                       @RequestParam(defaultValue = "") String job_type,
                       @RequestParam(defaultValue = "") String state,
                       @RequestParam(defaultValue = "") String q,
                       @RequestParam(required = false) Integer page,
                       @RequestParam(defaultValue = "10") int page_size) {
        if (page != null) {
            return governance.listJobsPaged(principal, wid, job_type, state, q, page, page_size);
        }
        return governance.listJobs(principal, wid, job_type, state, q);
    }

    @GetMapping("/jobs/{jid}")
    public Map<String, Object> job(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long wid, @PathVariable UUID jid) {
        return governance.getJob(principal, wid, jid);
    }

    @PostMapping("/jobs")
    public Map<String, Object> createJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @RequestBody Map<String, Object> body) {
        return governance.createJob(principal, wid, body);
    }

    @PatchMapping("/jobs/{jid}")
    public Map<String, Object> updateJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable UUID jid,
                                         @RequestBody Map<String, Object> body) {
        return governance.updateJob(principal, wid, jid, body);
    }

    @PostMapping("/jobs/{jid}/run")
    public Map<String, Object> runJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable UUID jid) {
        return governance.runJob(principal, wid, jid);
    }

    @PostMapping("/jobs/{jid}/clone")
    public Map<String, Object> cloneJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @PathVariable long wid, @PathVariable UUID jid,
                                        @RequestBody(required = false) Map<String, Object> body) {
        return governance.cloneJob(principal, wid, jid, body == null ? Map.of() : body);
    }

    @PostMapping("/jobs/{jid}/cancel")
    public Map<String, Object> cancelJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable UUID jid) {
        return governance.cancelJob(principal, wid, jid);
    }

    @DeleteMapping("/jobs/{jid}")
    public Map<String, Object> deleteJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable UUID jid) {
        return governance.deleteJob(principal, wid, jid);
    }

    @PostMapping("/jobs/{jid}/callback")
    public Map<String, Object> callbackJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                           @PathVariable long wid, @PathVariable UUID jid,
                                           @RequestBody Map<String, Object> body) {
        return governance.callbackJob(principal, wid, jid, body);
    }

    @PostMapping("/jobs/{jid}/preview")
    public Map<String, Object> previewJob(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @PathVariable long wid, @PathVariable UUID jid) {
        return etl.previewJob(principal, wid, jid);
    }

    @PostMapping("/jobs/{jid}/distill-skill")
    public Map<String, Object> distillSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable UUID jid,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return governance.distillSkill(principal, wid, jid, body == null ? Map.of() : body);
    }
}
