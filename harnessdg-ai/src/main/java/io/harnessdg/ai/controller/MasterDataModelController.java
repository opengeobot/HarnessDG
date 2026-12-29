package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.MasterDataModelService;
import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}/ai/master-models")
public class MasterDataModelController {
    private final MasterDataModelService mdm;

    public MasterDataModelController(MasterDataModelService mdm) {
        this.mdm = mdm;
    }

    @GetMapping
    public Object listMasterModels(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long wid,
                                   @RequestParam(defaultValue = "") String q,
                                   @RequestParam(required = false) Integer page,
                                   @RequestParam(defaultValue = "10") int page_size) {
        var list = mdm.listModels(principal, wid, q);
        if (page != null) {
            return PageResult.slice(list, page, page_size, 10, 100);
        }
        return list;
    }

    @PostMapping
    public Map<String, Object> createMasterModel(@RequestAttribute(Principal.ATTR) Principal principal,
                                                 @PathVariable long wid, @RequestBody Map<String, Object> body) {
        return mdm.createModel(principal, wid, body);
    }

    @GetMapping("/{mid}")
    public Map<String, Object> getMasterModel(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long mid) {
        return mdm.getModel(principal, wid, mid);
    }

    @PatchMapping("/{mid}")
    public Map<String, Object> updateMasterModel(@RequestAttribute(Principal.ATTR) Principal principal,
                                                 @PathVariable long wid, @PathVariable long mid,
                                                 @RequestBody Map<String, Object> body) {
        return mdm.updateModelMeta(principal, wid, mid, body);
    }

    @PutMapping("/{mid}/versions/{vid}")
    public Map<String, Object> saveMasterModelVersion(@RequestAttribute(Principal.ATTR) Principal principal,
                                                      @PathVariable long wid, @PathVariable long mid,
                                                      @PathVariable long vid, @RequestBody Map<String, Object> body) {
        return mdm.saveVersionDraft(principal, wid, mid, vid, body);
    }

    @PostMapping("/{mid}/versions/{vid}/publish")
    public Map<String, Object> publishMasterModelVersion(@RequestAttribute(Principal.ATTR) Principal principal,
                                                         @PathVariable long wid, @PathVariable long mid,
                                                         @PathVariable long vid,
                                                         @RequestBody(required = false) Map<String, Object> body) {
        return mdm.publishVersion(principal, wid, mid, vid, body == null ? Map.of() : body);
    }

    @PostMapping("/{mid}/fork")
    public Map<String, Object> forkMasterModel(@RequestAttribute(Principal.ATTR) Principal principal,
                                               @PathVariable long wid, @PathVariable long mid,
                                               @RequestBody(required = false) Map<String, Object> body) {
        return mdm.forkVersion(principal, wid, mid, body == null ? Map.of() : body);
    }

    @PostMapping("/{mid}/versions/{vid}/ai-suggest")
    public Map<String, Object> aiSuggestMasterModel(@RequestAttribute(Principal.ATTR) Principal principal,
                                                    @PathVariable long wid, @PathVariable long mid,
                                                    @PathVariable long vid,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return mdm.aiSuggestAttributes(principal, wid, mid, vid, body == null ? Map.of() : body);
    }
}
