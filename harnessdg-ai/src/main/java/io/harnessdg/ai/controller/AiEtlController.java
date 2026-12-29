package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.AiEtlService;
import io.harnessdg.common.model.Principal;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}/ai/etl")
public class AiEtlController {
    private final AiEtlService etl;

    public AiEtlController(AiEtlService etl) {
        this.etl = etl;
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid) {
        return etl.getCatalog(principal, wid);
    }

    @PostMapping("/inspect")
    public Map<String, Object> inspect(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid,
                                       @RequestBody Map<String, Object> body) {
        return etl.inspectSources(principal, wid, body);
    }

    @PostMapping("/plan")
    public Map<String, Object> plan(@RequestAttribute(Principal.ATTR) Principal principal,
                                    @PathVariable long wid,
                                    @RequestBody Map<String, Object> body) {
        return etl.planPipeline(principal, wid, body);
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid,
                                       @RequestBody Map<String, Object> body) {
        return etl.previewPipeline(principal, wid, body);
    }
}
