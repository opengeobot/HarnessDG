package io.harnessdg.ai.service;

import io.harnessdg.ai.repository.SearchRepository;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.DatasetService;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Graceful-degradation hybrid search service (PRD §38.3):
 * - Runs on PG full-text search (simple) + ILIKE fallback even without pg_trgm/pgvector.
 * - Applies identical ACL DENY filtering across items, total count, and snippets.
 */
@Service
public class SearchService {
    private final SearchRepository repo;
    private final AuthService auth;
    private final DatasetService datasets;
    private final boolean embeddingEnabled;

    public SearchService(SearchRepository repo, AuthService auth, DatasetService datasets,
                         @Value("${dg.search.embedding-enabled:false}") boolean embeddingEnabled) {
        this.repo = repo;
        this.auth = auth;
        this.datasets = datasets;
        this.embeddingEnabled = embeddingEnabled;
    }

    public Map<String, Object> search(Principal actor, long wid, Map<String, Object> body) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权检索业务数据集");
        }
        boolean showWorking = datasets.canSeeDrafts(roles);
        Long userId = actor.userId() > 0 ? actor.userId() : null;
        Long saId = ("SA".equals(actor.actorType()) && actor.actorTokenId() != null)
                ? repo.findServiceAccountIdByToken(actor.actorTokenId()) : null;

        String q = Objects.toString(body.get("q"), "").strip();
        String modality = Objects.toString(body.get("modality"), "").strip();
        String category = Objects.toString(body.get("category"), "").strip();
        String kind = Objects.toString(body.get("dataset_kind"), "").strip();
        int limit = body.get("limit") instanceof Number n ? Math.max(1, Math.min(100, n.intValue())) : 20;
        int offset = body.get("offset") instanceof Number n ? Math.max(0, n.intValue()) : 0;

        long total = repo.countSearch(wid, showWorking, userId, saId, q, modality, category, kind);
        var rows = repo.search(wid, showWorking, userId, saId, q, modality, category, kind, limit, offset);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (var r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            Object rawSnip = m.remove("raw_snippet");
            m.put("snippet", Objects.toString(rawSnip, "").replaceAll("\\s+", " ").strip());
            items.add(m);
        }

        boolean hasTrgm = safeHasExt("pg_trgm");
        boolean hasVector = safeHasExt("vector");
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("fts", true);
        caps.put("pg_trgm", hasTrgm);
        caps.put("pgvector", hasVector);
        caps.put("embedding_egress_enabled", embeddingEnabled);
        caps.put("degraded_mode", !(hasTrgm && hasVector));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("items", items);
        out.put("limit", limit);
        out.put("offset", offset);
        out.put("engine_capabilities", caps);
        return out;
    }

    private boolean safeHasExt(String name) {
        try { return repo.hasExtension(name); } catch (Exception e) { return false; }
    }
}
