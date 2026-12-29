package io.harnessdg.dataset.controller;

import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.BranchService;
import io.harnessdg.dataset.service.MergeRequestService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * V3 multi-branch, immutable tags, file-level 3-way merge requests, and multi-hop lineage endpoints.
 * Strictly zero JdbcTemplate calls inside Controller.
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}/datasets/{did}")
public class V3BranchController {
    private final BranchService branches;
    private final MergeRequestService mergeRequests;

    public V3BranchController(BranchService branches, MergeRequestService mergeRequests) {
        this.branches = branches;
        this.mergeRequests = mergeRequests;
    }

    @GetMapping("/branches")
    public List<Map<String, Object>> listBranches(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did) {
        return branches.listBranches(actor, wid, did);
    }

    @PostMapping("/branches")
    public Map<String, Object> createBranch(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestBody Map<String, Object> body) {
        return branches.createBranch(actor, wid, did, body);
    }

    @GetMapping("/branches/{bid}/revisions")
    public List<Map<String, Object>> listBranchRevisions(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long bid) {
        return branches.listBranchRevisions(actor, wid, did, bid);
    }

    @PutMapping("/branches/{bid}/protection")
    public Map<String, Object> updateProtection(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long bid,
            @RequestBody Map<String, Object> body) {
        return branches.updateProtection(actor, wid, did, bid, body);
    }

    @PostMapping("/branches/{bid}/revisions/{rid}/fast-publish")
    public Map<String, Object> fastPublish(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long bid, @PathVariable long rid) {
        return branches.fastPublish(actor, wid, did, bid, rid);
    }

    @GetMapping("/tags")
    public List<Map<String, Object>> listTags(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did) {
        return branches.listTags(actor, wid, did);
    }

    @PostMapping("/tags")
    public Map<String, Object> createTag(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestBody Map<String, Object> body) {
        return branches.createTag(actor, wid, did, body);
    }

    @GetMapping("/tags/{tagName}")
    public Map<String, Object> resolveTag(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable String tagName) {
        return branches.resolveTag(actor, wid, did, tagName);
    }

    @GetMapping("/merge-requests")
    public List<Map<String, Object>> listMergeRequests(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestParam(defaultValue = "") String state) {
        return mergeRequests.listMergeRequests(actor, wid, did, state);
    }

    @PostMapping("/merge-requests")
    public Map<String, Object> createMergeRequest(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestBody Map<String, Object> body) {
        return mergeRequests.createMergeRequest(actor, wid, did, body);
    }

    @GetMapping("/merge-requests/{mrid}")
    public Map<String, Object> getMergeRequest(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long mrid) {
        return mergeRequests.getMergeRequest(actor, wid, did, mrid);
    }

    @PostMapping("/merge-requests/{mrid}/refresh")
    public Map<String, Object> refreshMergeRequest(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long mrid) {
        return mergeRequests.refreshMergeRequest(actor, wid, did, mrid);
    }

    @PostMapping("/merge-requests/{mrid}/override")
    public Map<String, Object> overrideConflicts(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long mrid,
            @RequestBody Map<String, Object> body) {
        return mergeRequests.overrideConflicts(actor, wid, did, mrid, body);
    }

    @PostMapping("/merge-requests/{mrid}/approve")
    public Map<String, Object> approveMergeRequest(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long mrid) {
        return mergeRequests.approveMergeRequest(actor, wid, did, mrid);
    }

    @PostMapping("/merge-requests/{mrid}/merge")
    public Map<String, Object> mergeMergeRequest(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long mrid) {
        return mergeRequests.mergeMergeRequest(actor, wid, did, mrid);
    }

    @GetMapping("/lineage")
    public Map<String, Object> getLineage(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestParam(defaultValue = "5") int depth) {
        return branches.getMultiHopLineage(actor, wid, did, depth);
    }

    @PostMapping("/refs/{ref}/stream-batches")
    public Map<String, Object> streamBatches(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable String ref,
            @RequestBody(required = false) Map<String, Object> body) {
        return branches.streamBatches(actor, wid, did, ref, body == null ? Map.of() : body);
    }
}
