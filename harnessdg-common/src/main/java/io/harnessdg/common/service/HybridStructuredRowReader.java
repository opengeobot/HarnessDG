package io.harnessdg.common.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.spi.DuckDbEngine;
import io.harnessdg.common.spi.StructuredRowReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hybrid PG data_row + DuckDB/Parquet implementation of StructuredRowReader.
 * Resolves storage source PER manifest_entry (never whole-revision binary choice):
 * - Assets with READY Parquet key & parquetReadEnabled=true route to DuckDB.
 * - Assets without Parquet route to PG data_row.
 * - Missing/corrupted READY Parquet throws 409 ASSET_CORRUPTED (never silently returns empty rows).
 */
@Component
@Primary
public class HybridStructuredRowReader implements StructuredRowReader {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final ObjectProvider<DuckDbEngine> duckDbProvider;
    private final Path dataRoot;
    private final boolean parquetReadEnabled;

    public HybridStructuredRowReader(JdbcTemplate db, ObjectMapper mapper,
                                     ObjectProvider<DuckDbEngine> duckDbProvider,
                                     @Value("${dg.root:./data}") String dataRoot,
                                     @Value("${dg.storage.parquet-read-enabled:true}") boolean parquetReadEnabled) {
        this.db = db;
        this.mapper = mapper;
        this.duckDbProvider = duckDbProvider;
        this.dataRoot = Path.of(dataRoot).toAbsolutePath().normalize();
        this.parquetReadEnabled = parquetReadEnabled;
    }

    private Path resolveReadyParquet(String parquetKey) {
        if (!parquetReadEnabled || parquetKey == null || parquetKey.isBlank()) return null;
        DuckDbEngine duck = duckDbProvider.getIfAvailable();
        if (duck == null) return null;
        Path p = dataRoot.resolve(parquetKey).normalize();
        if (!p.startsWith(dataRoot) || !Files.isRegularFile(p)) {
            throw new ApiError(409, "ASSET_CORRUPTED", "已就绪的 Parquet 分片缺失，拒绝返回空行：" + parquetKey);
        }
        return p;
    }

    private List<Map<String, Object>> listRevisionStructuredEntries(long revisionId) {
        return db.queryForList("""
                SELECT m.id AS entry_id, m.asset_id, m.path, a.parquet_key, a.row_count
                FROM manifest_entry m JOIN asset a ON a.id = m.asset_id
                WHERE m.revision_id = ? AND a.kind IN ('csv','json','jsonl','parquet')
                ORDER BY m.id
                """, revisionId);
    }

    @Override
    public RowPage readAssetRowsPage(UUID assetId, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, 200));
        int offset = (safePage - 1) * safeSize;

        var meta = db.queryForList("SELECT parquet_key, row_count FROM asset WHERE id=?", assetId);
        if (!meta.isEmpty()) {
            Path pq = resolveReadyParquet(Objects.toString(meta.get(0).get("parquet_key"), ""));
            if (pq != null) {
                var qr = duckDbProvider.getObject().queryParquet(List.of(pq), List.of(), null, List.of(), safeSize, offset);
                return new RowPage(qr.totalMatched(), qr.rows());
            }
        }
        Long total = db.queryForObject("SELECT count(*) FROM data_row WHERE asset_id=?", Long.class, assetId);
        List<String> raw = db.queryForList(
                "SELECT payload::text FROM data_row WHERE asset_id=? ORDER BY ordinal LIMIT ? OFFSET ?",
                String.class, assetId, safeSize, offset);
        List<Map<String, Object>> rows = new ArrayList<>(raw.size());
        for (String json : raw) {
            rows.add(parseJsonRow(json));
        }
        return new RowPage(total == null ? 0L : total, rows);
    }

    @Override
    public long countRevisionRows(long revisionId) {
        var entries = listRevisionStructuredEntries(revisionId);
        if (entries.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (var e : entries) {
            UUID aid = (UUID) e.get("asset_id");
            Path pq = resolveReadyParquet(Objects.toString(e.get("parquet_key"), ""));
            if (pq != null) {
                var qr = duckDbProvider.getObject().queryParquet(List.of(pq), List.of(), null, List.of(), 1, 0);
                total += qr.totalMatched();
            } else {
                Long c = db.queryForObject("SELECT count(*) FROM data_row WHERE asset_id=?", Long.class, aid);
                total += c == null ? 0L : c;
            }
        }
        return total;
    }

    @Override
    public void streamRevisionRows(long revisionId, int batchSize, Consumer<String> consumer) {
        int size = Math.max(100, Math.min(batchSize, 5000));
        for (var e : listRevisionStructuredEntries(revisionId)) {
            UUID aid = (UUID) e.get("asset_id");
            Path pq = resolveReadyParquet(Objects.toString(e.get("parquet_key"), ""));
            if (pq != null) {
                DuckDbEngine duck = duckDbProvider.getObject();
                int offset = 0;
                while (true) {
                    var qr = duck.queryParquet(List.of(pq), List.of(), null, List.of(), size, offset);
                    if (qr.rows().isEmpty()) break;
                    for (var row : qr.rows()) {
                        consumer.accept(toJson(row));
                    }
                    offset += qr.rows().size();
                    if (qr.rows().size() < size || offset >= qr.totalMatched()) break;
                }
            } else {
                int lastOrd = Integer.MIN_VALUE;
                while (true) {
                    List<Map<String, Object>> page = db.queryForList("""
                            SELECT ordinal, payload::text AS payload FROM data_row
                            WHERE asset_id=? AND ordinal > ?
                            ORDER BY ordinal LIMIT ?
                            """, aid, lastOrd, size);
                    if (page.isEmpty()) break;
                    for (var row : page) {
                        lastOrd = ((Number) row.get("ordinal")).intValue();
                        consumer.accept(String.valueOf(row.get("payload")));
                    }
                    if (page.size() < size) break;
                }
            }
        }
    }

    @Override
    public List<String> sampleRevisionRows(long revisionId, int limit) {
        int safe = Math.max(1, Math.min(limit, 5000));
        List<String> out = new ArrayList<>(Math.min(safe, 256));
        for (var e : listRevisionStructuredEntries(revisionId)) {
            if (out.size() >= safe) break;
            int need = safe - out.size();
            UUID aid = (UUID) e.get("asset_id");
            Path pq = resolveReadyParquet(Objects.toString(e.get("parquet_key"), ""));
            if (pq != null) {
                var qr = duckDbProvider.getObject().queryParquet(List.of(pq), List.of(), null, List.of(), need, 0);
                for (var row : qr.rows()) out.add(toJson(row));
            } else {
                out.addAll(db.queryForList(
                        "SELECT payload::text FROM data_row WHERE asset_id=? ORDER BY ordinal LIMIT ?",
                        String.class, aid, need));
            }
        }
        return out;
    }

    @Override
    public List<FieldRow> findFieldRowsForValidation(long revisionId, String fieldCode) {
        List<FieldRow> out = new ArrayList<>();
        for (var e : listRevisionStructuredEntries(revisionId)) {
            UUID aid = (UUID) e.get("asset_id");
            String path = Objects.toString(e.get("path"), "");
            Path pq = resolveReadyParquet(Objects.toString(e.get("parquet_key"), ""));
            if (pq != null) {
                DuckDbEngine duck = duckDbProvider.getObject();
                var stats = duck.statsParquet(List.of(pq));
                boolean hasCol = false;
                if (stats.get("columns") instanceof List<?> cols) {
                    for (Object c : cols) {
                        if (c instanceof Map<?, ?> cm && fieldCode.equals(cm.get("column"))) {
                            hasCol = true;
                            break;
                        }
                    }
                }
                if (!hasCol) continue;
                int offset = 0;
                long ord = 0;
                while (true) {
                    var qr = duck.queryParquet(List.of(pq), List.of(fieldCode), null, List.of(), 2000, offset);
                    if (qr.rows().isEmpty()) break;
                    for (var r : qr.rows()) {
                        ord++;
                        Object v = r.get(fieldCode);
                        out.add(new FieldRow(path, ord, v == null ? null : String.valueOf(v)));
                    }
                    offset += qr.rows().size();
                    if (qr.rows().size() < 2000 || offset >= qr.totalMatched()) break;
                }
            } else {
                var rows = db.queryForList("""
                        SELECT ordinal, payload->>? AS val FROM data_row
                        WHERE asset_id=? AND jsonb_exists(payload, ?) ORDER BY ordinal
                        """, fieldCode, aid, fieldCode);
                for (var r : rows) {
                    out.add(new FieldRow(path, ((Number) r.get("ordinal")).longValue(),
                            r.get("val") == null ? null : String.valueOf(r.get("val"))));
                }
            }
        }
        return out;
    }

    @Override
    public long countRowsUsingFieldCode(long workspaceId, String fieldCode, String code) {
        if (fieldCode == null || fieldCode.isBlank() || code == null) return 0L;
        var revEntries = db.queryForList("""
                SELECT m.asset_id, a.parquet_key
                FROM manifest_entry m
                JOIN asset a ON a.id = m.asset_id
                JOIN revision r ON r.id = m.revision_id
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.state IN ('DRAFT','REVIEW','PUBLISHED')
                  AND a.kind IN ('csv','json','jsonl','parquet')
                """, workspaceId);
        if (revEntries.isEmpty()) return 0L;
        long total = 0L;
        Map<UUID, Long> perAssetCache = new HashMap<>();
        for (var e : revEntries) {
            UUID aid = (UUID) e.get("asset_id");
            long assetHits = perAssetCache.computeIfAbsent(aid, id -> {
                Path pq = resolveReadyParquet(Objects.toString(e.get("parquet_key"), ""));
                if (pq != null) {
                    DuckDbEngine duck = duckDbProvider.getObject();
                    var stats = duck.statsParquet(List.of(pq));
                    boolean hasCol = false;
                    if (stats.get("columns") instanceof List<?> cols) {
                        for (Object c : cols) {
                            if (c instanceof Map<?, ?> cm && fieldCode.equals(cm.get("column"))) {
                                hasCol = true;
                                break;
                            }
                        }
                    }
                    if (!hasCol) return 0L;
                    String qCol = "\"" + fieldCode.replace("\"", "\"\"") + "\"";
                    var qr = duck.queryParquet(List.of(pq), List.of(fieldCode),
                            "CAST(" + qCol + " AS VARCHAR) = ?", List.of(code), 1, 0);
                    return qr.totalMatched();
                }
                Long c = db.queryForObject(
                        "SELECT count(*) FROM data_row WHERE asset_id=? AND payload->>? = ?",
                        Long.class, id, fieldCode, code);
                return c == null ? 0L : c;
            });
            total += assetHits;
        }
        return total;
    }

    @Override
    public long countInvalidDictValues(long workspaceId, String dictCode, List<String> activeCodes) {
        if (dictCode == null || dictCode.isBlank()) return 0L;
        long[] count = {0L};
        Set<String> activeSet = activeCodes == null ? Set.of() : new HashSet<>(activeCodes);
        var revs = db.queryForList("""
                SELECT r.id FROM revision r JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.state IN ('DRAFT','REVIEW','PUBLISHED')
                """, Long.class, workspaceId);
        for (Long rid : revs) {
            for (var fr : findFieldRowsForValidation(rid, dictCode)) {
                if (fr.value() != null && !fr.value().isBlank() && !activeSet.contains(fr.value())) {
                    count[0]++;
                }
            }
        }
        return count[0];
    }

    private Map<String, Object> parseJsonRow(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of("_raw", json);
        }
    }

    private String toJson(Map<String, Object> row) {
        try {
            return mapper.writeValueAsString(row);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
