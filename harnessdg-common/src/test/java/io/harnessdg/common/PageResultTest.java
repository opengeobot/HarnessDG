package io.harnessdg.common;

import static org.junit.jupiter.api.Assertions.*;

import io.harnessdg.common.model.PageResult;
import java.util.*;
import org.junit.jupiter.api.Test;

class PageResultTest {
    private static List<Map<String, Object>> sampleRows(int count) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            list.add(Map.of("id", i));
        }
        return list;
    }

    @Test
    void emptyListReturnsSingleEmptyPage() {
        var res = PageResult.slice(List.of(), 1, 10, 10, 100);
        assertEquals(List.of(), res.get("items"));
        assertEquals(0L, res.get("total"));
        assertEquals(1, res.get("page"));
        assertEquals(10, res.get("page_size"));
        assertEquals(1, res.get("total_pages"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void slicesMultiplePagesAndClampsBeyondEnd() {
        var rows = sampleRows(25);

        var p1 = PageResult.slice(rows, 1, 10, 10, 100);
        assertEquals(25L, p1.get("total"));
        assertEquals(3, p1.get("total_pages"));
        assertEquals(1, p1.get("page"));
        assertEquals(10, ((List<Map<String, Object>>) p1.get("items")).size());
        assertEquals(1, ((List<Map<String, Object>>) p1.get("items")).get(0).get("id"));

        var p3 = PageResult.slice(rows, 99, 10, 10, 100);
        assertEquals(3, p3.get("page"));
        assertEquals(5, ((List<Map<String, Object>>) p3.get("items")).size());
        assertEquals(21, ((List<Map<String, Object>>) p3.get("items")).get(0).get("id"));
        assertEquals(25, ((List<Map<String, Object>>) p3.get("items")).get(4).get("id"));
    }

    @Test
    void clampsPageSizeAndNegativePage() {
        assertEquals(1, PageResult.clampPage(-5));
        assertEquals(1, PageResult.clampPage(null));
        assertEquals(10, PageResult.clampPageSize(0, 10, 100));
        assertEquals(10, PageResult.clampPageSize(null, 10, 100));
        assertEquals(50, PageResult.clampPageSize(500, 10, 50));
    }
}
