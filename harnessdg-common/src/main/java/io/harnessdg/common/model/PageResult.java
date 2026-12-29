package io.harnessdg.common.model;

import java.util.*;

public final class PageResult {
    private PageResult() {}

    public static int clampPage(Integer page) {
        return page == null ? 1 : Math.max(1, page);
    }

    public static int clampPageSize(Integer pageSize, int defaultSize, int maxSize) {
        int raw = pageSize == null ? defaultSize : pageSize;
        if (raw < 1) return defaultSize;
        return Math.min(raw, maxSize);
    }

    public static int totalPages(long total, int pageSize) {
        return Math.max(1, (int) Math.ceil((double) Math.max(0, total) / Math.max(1, pageSize)));
    }

    public static Map<String, Object> of(List<Map<String, Object>> items, long total, int page, int pageSize) {
        int safeSize = Math.max(1, pageSize);
        int pages = totalPages(total, safeSize);
        int safePage = Math.min(Math.max(1, page), pages);
        var out = new LinkedHashMap<String, Object>();
        out.put("items", items);
        out.put("total", Math.max(0, total));
        out.put("page", safePage);
        out.put("page_size", safeSize);
        out.put("total_pages", pages);
        return out;
    }

    public static Map<String, Object> slice(List<Map<String, Object>> all, Integer page, Integer pageSize, int defaultSize, int maxSize) {
        List<Map<String, Object>> safeAll = all == null ? List.of() : all;
        int safeSize = clampPageSize(pageSize, defaultSize, maxSize);
        int total = safeAll.size();
        int pages = totalPages(total, safeSize);
        int safePage = Math.min(clampPage(page), pages);
        int from = Math.min((safePage - 1) * safeSize, total);
        int to = Math.min(from + safeSize, total);
        return of(safeAll.subList(from, to), total, safePage, safeSize);
    }
}
