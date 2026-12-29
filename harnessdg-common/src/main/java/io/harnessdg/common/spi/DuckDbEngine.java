package io.harnessdg.common.spi;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Abstract embedded DuckDB engine SPI (zero JNI dependency in harnessdg-common).
 * Implementations live in harnessdg-app using glibc + duckdb_jdbc.
 */
public interface DuckDbEngine {
    record HealthStatus(
            boolean ok,
            String version,
            String memoryLimit,
            int threads,
            int maxConcurrent,
            String tempDirectory,
            boolean probePassed,
            long probeLatencyMs,
            String message
    ) {}

    record ParquetConvertOptions(
            String inputKind,
            String encoding,
            boolean allVarchar,
            boolean unionByName,
            Map<String, String> declaredTypes
    ) {
        public static ParquetConvertOptions safeDefaults(String inputKind, String encoding) {
            return new ParquetConvertOptions(inputKind, encoding == null ? "utf-8" : encoding, true, true, Map.of());
        }
    }

    record ParquetConvertResult(
            long rowCount,
            List<String> columns,
            Map<String, String> columnTypes,
            long parquetBytes,
            String compression
    ) {}

    record ParquetQueryResult(
            List<String> columns,
            List<Map<String, Object>> rows,
            long totalMatched
    ) {}

    HealthStatus healthProbe();

    String detectColumnarMagic(Path file);

    ParquetConvertResult convertStructuredToParquet(Path inputFile, Path outputParquet, ParquetConvertOptions options);

    ParquetQueryResult queryParquet(List<Path> parquetFiles, List<String> selectColumns,
                                    String whereClause, List<Object> params, int limit, int offset);

    Map<String, Object> statsParquet(List<Path> parquetFiles);
}
