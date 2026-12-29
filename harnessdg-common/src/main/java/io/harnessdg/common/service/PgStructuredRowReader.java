package io.harnessdg.common.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.spi.StructuredRowReader;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Legacy PostgreSQL-only data_row reader (kept for fallback/comparison testing).
 * Active primary bean is {@link HybridStructuredRowReader}.
 */
@Component("pgStructuredRowReader")
public class PgStructuredRowReader implements StructuredRowReader {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    public PgStructuredRowReader(JdbcTemplate db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @Override
    public RowPage readAssetRowsPage(UUID assetId, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, 200));
        long offset = (long) (safePage - 1) * safeSize;
        Long total = db.queryForObject("SELECT count(*) FROM data_row WHERE asset_id=?", Long.class, assetId);
        List<String> raw = db.queryForList(
                "SELECT payload::text FROM data_row WHERE asset_id=? ORDER BY ordinal LIMIT ? OFFSET ?",
                String.class, assetId, safeSize, offset);
        List<Map<String, Object>> rows = new ArrayList<>(raw.size());
        for (String json : raw) {
            try {
                rows.add(mapper.readValue(json, new TypeReference<>() {}));
            } catch (Exception ignored) {
                rows.add(Map.of("_raw", json));
            }
        }
        return new RowPage(total == null ? 0L : total, rows);
    }

    @Override
    public long countRevisionRows(long revisionId) {
        Long total = db.queryForObject("""
                SELECT count(*) FROM data_row dr
                JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ?
                """, Long.class, revisionId);
        return total == null ? 0L : total;
    }

    @Override
    public void streamRevisionRows(long revisionId, int batchSize, Consumer<String> consumer) {
        long lastEntryId = Long.MIN_VALUE;
        int lastOrdinal = Integer.MIN_VALUE;
        int size = Math.max(100, Math.min(batchSize, 5000));
        while (true) {
            List<Map<String, Object>> page = db.queryForList("""
                    SELECT m.id AS entry_id, dr.ordinal, dr.payload::text AS payload
                    FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                    WHERE m.revision_id = ?
                      AND (m.id > ? OR (m.id = ? AND dr.ordinal > ?))
                    ORDER BY m.id, dr.ordinal
                    LIMIT ?
                    """, revisionId, lastEntryId, lastEntryId, lastOrdinal, size);
            if (page.isEmpty()) break;
            for (var row : page) {
                lastEntryId = ((Number) row.get("entry_id")).longValue();
                lastOrdinal = ((Number) row.get("ordinal")).intValue();
                consumer.accept(String.valueOf(row.get("payload")));
            }
            if (page.size() < size) break;
        }
    }

    @Override
    public List<String> sampleRevisionRows(long revisionId, int limit) {
        int safe = Math.max(1, Math.min(limit, 5000));
        return db.queryForList("""
                SELECT dr.payload::text FROM data_row dr
                JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ?
                ORDER BY m.id, dr.ordinal
                LIMIT ?
                """, String.class, revisionId, safe);
    }

    @Override
    public List<FieldRow> findFieldRowsForValidation(long revisionId, String fieldCode) {
        var rows = db.queryForList("""
                SELECT m.path, dr.ordinal, dr.payload->>? AS val
                FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ? AND jsonb_exists(dr.payload, ?)
                ORDER BY m.id, dr.ordinal
                """, fieldCode, revisionId, fieldCode);
        List<FieldRow> out = new ArrayList<>(rows.size());
        for (var r : rows) {
            out.add(new FieldRow(Objects.toString(r.get("path"), ""),
                    ((Number) r.get("ordinal")).longValue(),
                    r.get("val") == null ? null : String.valueOf(r.get("val"))));
        }
        return out;
    }

    @Override
    public long countRowsUsingFieldCode(long workspaceId, String fieldCode, String code) {
        Long c = db.queryForObject("""
                SELECT count(*) FROM data_row dr
                JOIN manifest_entry me ON me.asset_id = dr.asset_id
                JOIN revision r ON r.id = me.revision_id
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.state IN ('DRAFT','REVIEW','PUBLISHED')
                  AND dr.payload->>? = ?
                """, Long.class, workspaceId, fieldCode, code);
        return c == null ? 0L : c;
    }

    @Override
    public long countInvalidDictValues(long workspaceId, String dictCode, List<String> activeCodes) {
        if (dictCode == null || dictCode.isBlank()) return 0L;
        if (activeCodes == null || activeCodes.isEmpty()) {
            Long cnt = db.queryForObject("""
                    SELECT count(*) FROM data_row dr
                    JOIN manifest_entry m ON m.asset_id = dr.asset_id
                    JOIN revision r ON r.id = m.revision_id
                    JOIN dataset d ON d.id = r.dataset_id
                    WHERE d.workspace_id = ? AND dr.payload ? ?
                    """, Long.class, workspaceId, dictCode);
            return cnt == null ? 0L : cnt;
        }
        String placeholders = String.join(",", Collections.nCopies(activeCodes.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(workspaceId);
        params.add(dictCode);
        params.add(dictCode);
        params.addAll(activeCodes);
        Long cnt = db.queryForObject("""
                SELECT count(*) FROM data_row dr
                JOIN manifest_entry m ON m.asset_id = dr.asset_id
                JOIN revision r ON r.id = m.revision_id
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND dr.payload ? ?
                  AND coalesce(dr.payload->>?, '') <> ''
                  AND NOT ((dr.payload->>?) = ANY(ARRAY[""" + placeholders + "]))",
                Long.class, params.toArray());
        return cnt == null ? 0L : cnt;
    }
}
