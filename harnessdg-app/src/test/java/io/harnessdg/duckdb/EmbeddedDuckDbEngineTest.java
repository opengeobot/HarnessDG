package io.harnessdg.duckdb;

import io.harnessdg.common.spi.DuckDbEngine;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class EmbeddedDuckDbEngineTest {

    @TempDir
    Path tempDir;

    @Test
    void probeAndCsvParquetPreserveLeadingZerosEmptyStringsAndMagicBytes() throws Exception {
        EmbeddedDuckDbEngine engine = new EmbeddedDuckDbEngine(
                "256MB", 2, 2, tempDir.resolve("ducktmp").toString(), "1GB", 30, false);
        try {
            var hs = engine.healthProbe();
            assertTrue(hs.ok(), "DuckDB probe failed: " + hs.message());
            assertTrue(hs.probePassed());
            assertFalse(hs.version().isBlank());

            Path csv = tempDir.resolve("sample.csv");
            Files.writeString(csv,
                    "zip,val,note\n"
                            + "00123,12345678901234567890.00000000000000000001,\n"
                            + "00456,42.5,中文测试\n",
                    StandardCharsets.UTF_8);
            Path pq = tempDir.resolve("out.parquet");
            var res = engine.convertStructuredToParquet(csv, pq,
                    DuckDbEngine.ParquetConvertOptions.safeDefaults("csv", "utf-8"));
            assertEquals(2L, res.rowCount());
            assertEquals("ZSTD", res.compression());
            assertEquals("PARQUET", engine.detectColumnarMagic(pq));

            var qr = engine.queryParquet(List.of(pq), List.of("zip", "val", "note"), null, List.of(), 10, 0);
            assertEquals(2L, qr.totalMatched());
            assertEquals("00123", qr.rows().get(0).get("zip"));
            assertEquals("12345678901234567890.00000000000000000001", qr.rows().get(0).get("val"));
            assertEquals("", qr.rows().get(0).get("note"));

            Path arrow = tempDir.resolve("fake.arrow");
            Files.write(arrow, "ARROW1\0\0".getBytes(StandardCharsets.US_ASCII));
            assertEquals("ARROW_IPC", engine.detectColumnarMagic(arrow));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.convertStructuredToParquet(arrow, tempDir.resolve("bad.parquet"),
                            DuckDbEngine.ParquetConvertOptions.safeDefaults("parquet", "utf-8")));
        } finally {
            engine.close();
        }
    }
}
