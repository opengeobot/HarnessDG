package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.SearchService;
import io.harnessdg.common.model.Principal;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * V3 graceful-degradation hybrid search endpoint (zero JdbcTemplate).
 */
@RestController
@RequestMapping("/api/v3/workspaces/{wid}")
public class V3SearchController {
    private final SearchService search;

    public V3SearchController(SearchService search) {
        this.search = search;
    }

    @PostMapping("/search")
    public Map<String, Object> search(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable long wid,
            @RequestBody(required = false) Map<String, Object> body) {
        return search.search(actor, wid, body == null ? Map.of() : body);
    }
}
