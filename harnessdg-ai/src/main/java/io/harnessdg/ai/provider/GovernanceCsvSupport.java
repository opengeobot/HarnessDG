package io.harnessdg.ai.provider;

import io.harnessdg.dictionary.service.DictionaryService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class GovernanceCsvSupport {
    private GovernanceCsvSupport() {}

    public static Map<String, Object> trace(String step, String status, String detail) {
        var m = new LinkedHashMap<String, Object>();
        m.put("step", step);
        m.put("status", status);
        m.put("detail", detail);
        m.put("at", Instant.now().toString());
        return m;
    }

    public static byte[] rowsToCsv(List<String> headers, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder("\uFEFF");
        for (int i = 0; i < headers.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(DictionaryService.csvEscape(headers.get(i)));
        }
        sb.append('\n');
        for (var row : rows) {
            for (int i = 0; i < headers.size(); i++) {
                if (i > 0) sb.append(',');
                Object val = row.get(headers.get(i));
                sb.append(DictionaryService.csvEscape(val == null ? "" : String.valueOf(val)));
            }
            sb.append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
