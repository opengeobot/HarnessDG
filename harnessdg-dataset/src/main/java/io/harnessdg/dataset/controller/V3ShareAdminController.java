package io.harnessdg.dataset.controller;

import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.ShareAndAclService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * V3 admin endpoints for dataset ACL, service accounts, share views, and unified access tokens.
 * Strictly zero JdbcTemplate calls inside Controller.
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}")
public class V3ShareAdminController {
    private final ShareAndAclService shares;

    public V3ShareAdminController(ShareAndAclService shares) {
        this.shares = shares;
    }

    // ACL
    @GetMapping("/datasets/{did}/acl")
    public List<Map<String, Object>> listAcl(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did) {
        return shares.listAcl(actor, wid, did);
    }

    @PostMapping("/datasets/{did}/acl")
    public Map<String, Object> upsertAcl(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestBody Map<String, Object> body) {
        return shares.upsertAcl(actor, wid, did, body);
    }

    @PatchMapping("/datasets/{did}/acl/{aclId}")
    public Map<String, Object> updateAclSubscription(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long aclId,
            @RequestBody Map<String, Object> body) {
        return shares.updateAclSubscription(actor, wid, did, aclId, body);
    }

    @DeleteMapping("/datasets/{did}/acl/{aclId}")
    public Map<String, Object> deleteAcl(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long aclId) {
        return shares.deleteAcl(actor, wid, did, aclId);
    }

    // Service accounts
    @GetMapping("/service-accounts")
    public List<Map<String, Object>> listServiceAccounts(
            @RequestAttribute(Principal.ATTR) Principal actor, @PathVariable long wid) {
        return shares.listServiceAccounts(actor, wid);
    }

    @PostMapping("/service-accounts")
    public Map<String, Object> createServiceAccount(
            @RequestAttribute(Principal.ATTR) Principal actor, @PathVariable long wid,
            @RequestBody Map<String, Object> body) {
        return shares.createServiceAccount(actor, wid, body);
    }

    @PatchMapping("/service-accounts/{saId}")
    public Map<String, Object> updateServiceAccount(
            @RequestAttribute(Principal.ATTR) Principal actor, @PathVariable long wid, @PathVariable long saId,
            @RequestBody Map<String, Object> body) {
        return shares.updateServiceAccountStatus(actor, wid, saId, body);
    }

    // Share views
    @GetMapping("/datasets/{did}/share-views")
    public List<Map<String, Object>> listShareViews(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did) {
        return shares.listShareViews(actor, wid, did);
    }

    @PostMapping("/datasets/{did}/share-views")
    public Map<String, Object> createShareView(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did,
            @RequestBody Map<String, Object> body) {
        return shares.createShareView(actor, wid, did, body);
    }

    @PostMapping("/datasets/{did}/share-views/{svId}/materialize")
    public Map<String, Object> materializeShareView(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long svId) {
        return shares.materializeShareView(actor, wid, did, svId);
    }

    @PostMapping("/datasets/{did}/share-views/{svId}/revoke")
    public Map<String, Object> revokeShareView(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid, @PathVariable long did, @PathVariable long svId) {
        return shares.revokeShareView(actor, wid, did, svId);
    }

    // Access tokens
    @GetMapping("/tokens")
    public List<Map<String, Object>> listTokens(
            @RequestAttribute(Principal.ATTR) Principal actor, @PathVariable long wid,
            @RequestParam(defaultValue = "") String token_type) {
        return shares.listTokens(actor, wid, token_type);
    }

    @PostMapping("/tokens")
    public Map<String, Object> createToken(
            @RequestAttribute(Principal.ATTR) Principal actor, @PathVariable long wid,
            @RequestBody Map<String, Object> body) {
        return shares.createToken(actor, wid, body);
    }

    @PostMapping("/tokens/{tokenId}/revoke")
    public Map<String, Object> revokeToken(
            @RequestAttribute(Principal.ATTR) Principal actor, @PathVariable long wid, @PathVariable long tokenId) {
        return shares.revokeToken(actor, wid, tokenId);
    }
}
