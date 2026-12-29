package io.harnessdg.dataset;

import io.harnessdg.dataset.service.RowLevelMergeEngine;
import io.harnessdg.dataset.service.RowLevelMergeEngine.RowMergePolicy;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RowLevelMergeTest {
    @Test
    void autoMergesDisjointEditsAndInserts() {
        var base = List.<Map<String, Object>>of(Map.of("id", "1", "a", "x", "b", "y"));
        var src = List.<Map<String, Object>>of(
                Map.of("id", "1", "a", "x2", "b", "y"),
                Map.of("id", "2", "a", "new_s", "b", "1")
        );
        var tgt = List.<Map<String, Object>>of(
                Map.of("id", "1", "a", "x", "b", "y2"),
                Map.of("id", "3", "a", "new_t", "b", "2")
        );
        var res = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "", "", Map.of()));
        assertFalse(res.hasConflicts());
        assertEquals(3, res.mergedRows().size());
        assertEquals("x2", res.mergedRows().get(0).get("a"));
        assertEquals("y2", res.mergedRows().get(0).get("b"));
    }

    @Test
    void detectsDuplicatePkAndDeleteModifyConflicts() {
        var dupSrc = List.<Map<String, Object>>of(Map.of("id", "1", "v", "a"), Map.of("id", "1", "v", "b"));
        var dupRes = RowLevelMergeEngine.merge(List.of(), dupSrc, List.of(), new RowMergePolicy("id", "source_priority", "", Map.of()));
        assertTrue(dupRes.hasConflicts());
        assertEquals("MISSING_OR_DUPLICATE_PK", dupRes.conflicts().get(0).kind());

        var base = List.<Map<String, Object>>of(Map.of("id", "1", "v", "base"));
        var tgtMod = List.<Map<String, Object>>of(Map.of("id", "1", "v", "tgt"));
        var dmRes = RowLevelMergeEngine.merge(base, List.of(), tgtMod, new RowMergePolicy("id", "source_priority", "", Map.of()));
        assertTrue(dmRes.hasConflicts());
        assertEquals("ROW_DELETE_MODIFY_CONFLICT", dmRes.conflicts().get(0).kind());
    }

    @Test
    void escalatesUnconfiguredFieldConflictAndSupportsAllStrategiesAndCap() {
        var base = List.<Map<String, Object>>of(Map.of("id", "1", "val", "0", "ts", "2026-01-01", "note", ""));
        var src = List.<Map<String, Object>>of(Map.of("id", "1", "val", "10", "ts", "2026-02-01", "note", "full"));
        var tgt = List.<Map<String, Object>>of(Map.of("id", "1", "val", "20", "ts", "2026-03-01", "note", ""));

        var manual = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "", "", Map.of()));
        assertTrue(manual.hasConflicts());
        assertTrue(manual.conflicts().stream().anyMatch(c -> "ROW_FIELD_CONFLICT".equals(c.kind())));

        var sp = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "source_priority", "", Map.of()));
        assertFalse(sp.hasConflicts());
        assertEquals("10", sp.mergedRows().get(0).get("val"));

        var lnn = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "latest_non_null", "", Map.of()));
        assertFalse(lnn.hasConflicts());
        assertEquals("full", lnn.mergedRows().get(0).get("note"));

        var mc = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "most_complete", "", Map.of()));
        assertFalse(mc.hasConflicts());
        assertEquals("10", mc.mergedRows().get(0).get("val"));

        var lt = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "latest_timestamp", "ts", Map.of()));
        assertFalse(lt.hasConflicts());
        assertEquals("20", lt.mergedRows().get(0).get("val"));

        var ov = RowLevelMergeEngine.merge(base, src, tgt, new RowMergePolicy("id", "latest_timestamp", "ts", Map.of("val", "source")));
        assertFalse(ov.hasConflicts());
        assertEquals("10", ov.mergedRows().get(0).get("val"));

        // Verify 100-sample cap on auditSamples
        List<Map<String, Object>> bMany = new ArrayList<>(), sMany = new ArrayList<>(), tMany = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            bMany.add(Map.of("id", String.format("%03d", i), "v", "0"));
            sMany.add(Map.of("id", String.format("%03d", i), "v", "1"));
            tMany.add(Map.of("id", String.format("%03d", i), "v", "2"));
        }
        var capped = RowLevelMergeEngine.merge(bMany, sMany, tMany, new RowMergePolicy("id", "source_priority", "", Map.of()));
        assertFalse(capped.hasConflicts());
        assertEquals(RowLevelMergeEngine.MAX_AUDIT_SAMPLES, capped.auditSamples().size());
    }
}
