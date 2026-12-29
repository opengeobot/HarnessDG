package io.harnessdg.duckdb;

import io.harnessdg.common.spi.DuckDbEngine;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HybridParquetParityTest {

    @TempDir
    Path tempDir;

    @Test
    void preservesMinimalReconciliationDatasetAcrossParquetRoundTrip() throws Exception {
        EmbeddedDuckDbEngine engine = new EmbeddedDuckDbEngine(
                "256MB", 2, 2, tempDir.resolve("tmp").toString(), "1GB", 30, false);
        try {
            Path csv = tempDir.resolve("parity.csv");
            // Leading zeros, empty string, high-precision decimal, Chinese, UTF-8 BOM
            String content = "\uFEFFcode,amount,name,note\n"
                    + "00123,12345678901234567890.00000000000000000001,陈洪梅,\n"
                    + "00456,10.0,黄家路,ok\n"
                    + "00789,20.0,任小平,   \n";
            Files.writeString(csv, content, StandardCharsets.UTF_8);

            Path pq = tempDir.resolve("parity.parquet");
            var res = engine.convertStructuredToParquet(csv, pq,
                    DuckDbEngine.ParquetConvertOptions.safeDefaults("csv", "utf-8"));
            assertEquals(3L, res.rowCount());

            var qr = engine.queryParquet(List.of(pq), List.of("code", "amount", "name", "note"), null, List.of(), 10, 0);
            assertEquals(3L, qr.totalMatched());
            assertEquals("00123", qr.rows().get(0).get("code"));
            assertEquals("12345678901234567890.00000000000000000001", qr.rows().get(0).get("amount"));
            assertEquals("陈洪梅", qr.rows().get(0).get("name"));
            assertEquals("", qr.rows().get(0).get("note"));
            assertEquals("   ", qr.rows().get(2).get("note"));
        } finally {
            engine.close();
        }
    }
}
