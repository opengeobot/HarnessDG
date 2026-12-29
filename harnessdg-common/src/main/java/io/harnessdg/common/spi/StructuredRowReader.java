package io.harnessdg.common.spi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Unified structured row reader contract covering all 6 legacy data_row consumers:
 * file preview/pagination, schema-upgrade check, dictionary impact, AI profile/samples,
 * AI query/aggregation, and AI governance extraction.
 */
public interface StructuredRowReader {
    record RowPage(long total, List<Map<String, Object>> rows) {}
    record FieldRow(String path, long ordinal, String value) {}

    RowPage readAssetRowsPage(UUID assetId, int page, int pageSize);

    default List<Map<String, Object>> readAssetAllRows(UUID assetId) {
        List<Map<String, Object>> all = new ArrayList<>();
        int page = 1;
        while (true) {
            RowPage rp = readAssetRowsPage(assetId, page, 200);
            if (rp.rows().isEmpty()) break;
            all.addAll(rp.rows());
            if (all.size() >= rp.total() || rp.rows().size() < 200) break;
            page++;
        }
        return all;
    }

    long countRevisionRows(long revisionId);

    void streamRevisionRows(long revisionId, int batchSize, Consumer<String> consumer);

    List<String> sampleRevisionRows(long revisionId, int limit);

    List<FieldRow> findFieldRowsForValidation(long revisionId, String fieldCode);

    long countRowsUsingFieldCode(long workspaceId, String fieldCode, String code);

    long countInvalidDictValues(long workspaceId, String dictCode, List<String> activeCodes);
}
