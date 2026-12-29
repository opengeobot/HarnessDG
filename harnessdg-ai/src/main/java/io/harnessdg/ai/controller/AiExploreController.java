package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.AiQueryService;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.LlmService;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}")
public class AiExploreController {
    private final AiQueryService aiQuery;
    private final LlmService llm;
    private final AuthService auth;

    public AiExploreController(AiQueryService aiQuery, LlmService llm, AuthService auth) {
        this.aiQuery = aiQuery;
        this.llm = llm;
        this.auth = auth;
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/generate-readme")
    public Map<String, Object> generateReadme(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                              @RequestBody(required = false) Map<String, Object> body) {
        String focusPrompt = body == null ? "" : Objects.toString(body.get("focus_prompt"), "");
        return aiQuery.generateDatasetReadme(principal, wid, did, rid, focusPrompt);
    }

    @GetMapping("/ai/llm/status")
    public Map<String, Object> llmStatus(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requireWorkspaceMember(principal, wid);
        return llm.status();
    }

    @PostMapping("/ai/llm/test")
    public Map<String, Object> llmTest(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requireWorkspaceMember(principal, wid);
        return llm.testConnectivity();
    }

    @GetMapping("/ai/context")
    public Map<String, Object> context(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return aiQuery.workspaceContext(principal, wid);
    }

    @GetMapping("/ai/catalog")
    public Map<String, Object> catalog(@RequestAttribute(Principal.ATTR) Principal principal,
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

    @GetMapping("/ai/datasets/{did}/profile")
    public Map<String, Object> profile(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did,
                                       @RequestParam(required = false) Long revision_id) {
        return aiQuery.datasetProfile(principal, wid, did, revision_id);
    }

    @PostMapping("/ai/datasets/{did}/query")
    public Map<String, Object> query(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @PathVariable long did,
                                     @RequestBody(required = false) Map<String, Object> body) {
        return aiQuery.queryRows(principal, wid, did, body == null ? Map.of() : body);
    }

    @GetMapping("/ai/datasets/{did}/lineage")
    public Map<String, Object> lineage(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did) {
        return aiQuery.getLineage(principal, wid, did);
    }
}
