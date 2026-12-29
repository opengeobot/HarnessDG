package io.harnessdg.ai.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SearchRepository {
    private final JdbcTemplate db;

    public SearchRepository(JdbcTemplate db) {
        this.db = db;
    }

    public boolean hasExtension(String extName) {
        Integer n = db.queryForObject("SELECT count(*) FROM pg_extension WHERE extname=?", Integer.class, extName);
        return n != null && n > 0;
    }

    public Long findServiceAccountIdByToken(long tokenId) {
        var rows = db.queryForList("SELECT service_account_id FROM access_token WHERE id=?", Long.class, tokenId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private record FilterSql(String fromWhere, List<Object> params) {}

    private FilterSql buildFilter(long wid, boolean showWorking, Long userId, Long saId,
                                  String q, String modality, String category, String kind) {
        String cleanQ = q == null ? "" : q.strip();
        String likeQ = "%" + cleanQ.toLowerCase(Locale.ROOT) + "%";
        String mod = modality == null ? "" : modality.strip();
        String cat = category == null ? "" : category.strip();
        String k = kind == null ? "" : kind.strip().toUpperCase(Locale.ROOT);

        StringBuilder sb = new StringBuilder("""
                FROM (
                    SELECT DISTINCT ON (c.dataset_id) c.*
                    FROM catalog c
                    WHERE c.workspace_id = ?
                      AND c.is_default_branch = true
                      AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                    ORDER BY c.dataset_id,
                             CASE WHEN ? THEN c.number ELSE (CASE WHEN c.state = 'PUBLISHED' THEN c.number ELSE -1 END) END DESC
                ) latest
                JOIN dataset d ON d.id = latest.dataset_id
                WHERE (? = '' OR latest.modality = ?)
                  AND (? = '' OR latest.category = ?)
                  AND (? = '' OR latest.dataset_kind = ?)
                  AND (
                        ? = ''
                        OR d.search_tsv @@ plainto_tsquery('simple', ?)
                        OR lower(coalesce(latest.title,'') || ' ' || coalesce(latest.slug,'') || ' '
                                 || coalesce(latest.summary,'') || ' ' || coalesce(latest.tags,'') || ' '
                                 || coalesce(latest.task,'') || ' ' || coalesce(latest.category,'') || ' '
                                 || coalesce(latest.master_domain,'') || ' ' || coalesce(latest.readme_md,'')) LIKE ?
                  )
                  AND NOT EXISTS (
                        SELECT 1 FROM dataset_acl a
                        WHERE a.dataset_id = latest.dataset_id
                          AND a.effect = 'DENY'
                          AND a.subscription_status = 'ACTIVE'
                          AND (a.expires_at IS NULL OR a.expires_at > now())
                          AND a.permission IN ('READ','QUERY','ADMIN')
                          AND (
                              (?::bigint IS NOT NULL AND a.subject_type = 'USER' AND a.subject_id = ?)
                              OR (?::bigint IS NOT NULL AND a.subject_type = 'SERVICE_ACCOUNT' AND a.subject_id = ?)
                          )
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(wid);
        params.add(showWorking);
        params.add(showWorking);
        params.add(mod); params.add(mod);
        params.add(cat); params.add(cat);
        params.add(k); params.add(k);
        params.add(cleanQ); params.add(cleanQ); params.add(likeQ);
        params.add(userId); params.add(userId == null ? -1L : userId);
        params.add(saId); params.add(saId == null ? -1L : saId);
        return new FilterSql(sb.toString(), params);
    }

    public long countSearch(long wid, boolean showWorking, Long userId, Long saId,
                            String q, String modality, String category, String kind) {
        FilterSql f = buildFilter(wid, showWorking, userId, saId, q, modality, category, kind);
        Long n = db.queryForObject("SELECT count(*) " + f.fromWhere(), Long.class, f.params().toArray());
        return n == null ? 0L : n;
    }

    public List<Map<String, Object>> search(long wid, boolean showWorking, Long userId, Long saId,
                                            String q, String modality, String category, String kind,
                                            int limit, int offset) {
        String cleanQ = q == null ? "" : q.strip();
        FilterSql f = buildFilter(wid, showWorking, userId, saId, q, modality, category, kind);
        List<Object> params = new ArrayList<>();
        params.add(cleanQ);
        params.add(cleanQ.toLowerCase(Locale.ROOT));
        params.add(cleanQ.toLowerCase(Locale.ROOT));
        params.addAll(f.params());
        params.add(limit);
        params.add(offset);
        String sql = """
                SELECT latest.dataset_id, latest.id AS revision_id, latest.number AS version_number,
                       latest.slug, latest.title, latest.modality, latest.category, latest.task,
                       latest.summary, latest.tags, latest.dataset_kind, latest.master_domain,
                       latest.state, latest.rows, latest.files, latest.bytes,
                       left(coalesce(nullif(latest.summary,''), latest.readme_md, ''), 240) AS raw_snippet,
                       (coalesce(ts_rank(d.search_tsv, plainto_tsquery('simple', ?)), 0)
                        + CASE WHEN lower(latest.slug) = ? OR lower(latest.title) = ? THEN 1.0 ELSE 0.0 END) AS score
                """ + f.fromWhere() + " ORDER BY score DESC, latest.updated_at DESC LIMIT ? OFFSET ?";
        return db.queryForList(sql, params.toArray());
    }
}
