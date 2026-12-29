package io.harnessdg.duckdb;

import io.harnessdg.common.spi.DuckDbEngine;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.duckdb.DuckDBConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Embedded DuckDB engine running on glibc + duckdb_jdbc.
 * Single shared in-memory database with duplicate() connections, fair concurrency Semaphore,
 * extension autoload/autoinstall disabled, and safe VARCHAR-preserving Parquet conversion.
 */
@Component
public class EmbeddedDuckDbEngine implements DuckDbEngine {
    private static final Logger log = LoggerFactory.getLogger(EmbeddedDuckDbEngine.class);
    private static final Pattern SAFE_IDENT = Pattern.compile("[A-Za-z0-9_\\u4e00-\\u9fa5][A-Za-z0-9_\\-./\\u4e00-\\u9fa5]{0,127}");

    private final String memoryLimit;
    private final int threads;
    private final int maxConcurrent;
    private final Path tempDir;
    private final String maxTempSize;
    private final int queryTimeoutSec;
    private final boolean probeOnStartup;
    private final Semaphore semaphore;

    private volatile DuckDBConnection rootConn;
    private volatile HealthStatus lastHealth;

    public EmbeddedDuckDbEngine(
            @Value("${dg.duckdb.memory-limit:1GB}") String memoryLimit,
            @Value("${dg.duckdb.threads:2}") int threads,
            @Value("${dg.duckdb.max-concurrent:4}") int maxConcurrent,
            @Value("${dg.duckdb.temp-directory:./data/tmp/duckdb}") String tempDir,
            @Value("${dg.duckdb.max-temp-directory-size:10GB}") String maxTempSize,
            @Value("${dg.duckdb.query-timeout-sec:60}") int queryTimeoutSec,
            @Value("${dg.duckdb.probe-on-startup:true}") boolean probeOnStartup) throws IOException {
        this.memoryLimit = memoryLimit;
        this.threads = Math.max(1, threads);
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.tempDir = Path.of(tempDir).toAbsolutePath().normalize();
        this.maxTempSize = maxTempSize;
        this.queryTimeoutSec = Math.max(5, queryTimeoutSec);
        this.probeOnStartup = probeOnStartup;
        this.semaphore = new Semaphore(this.maxConcurrent, true);
        Files.createDirectories(this.tempDir);
    }

    private synchronized DuckDBConnection ensureRoot() throws SQLException {
        if (rootConn != null && !rootConn.isClosed()) {
            return rootConn;
        }
        DuckDBConnection conn = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:");
        try (Statement st = conn.createStatement()) {
            st.execute("SET memory_limit='" + escapeSqlLiteral(memoryLimit) + "'");
            st.execute("SET threads=" + threads);
            st.execute("SET temp_directory='" + escapeSqlLiteral(tempDir.toString()) + "'");
            st.execute("SET max_temp_directory_size='" + escapeSqlLiteral(maxTempSize) + "'");
            st.execute("SET autoinstall_known_extensions=false");
            st.execute("SET autoload_known_extensions=false");
        }
        rootConn = conn;
        return conn;
    }

    private DuckDBConnection borrowConnection() throws SQLException, InterruptedException {
        if (!semaphore.tryAcquire(queryTimeoutSec, TimeUnit.SECONDS)) {
            throw new SQLException("DuckDB 并发槽位已满，请稍后重试");
        }
        try {
            return (DuckDBConnection) ensureRoot().duplicate();
        } catch (SQLException | RuntimeException ex) {
            semaphore.release();
            throw ex;
        }
    }

    private void releaseConnection(DuckDBConnection conn) {
        try {
            if (conn != null) conn.close();
        } catch (Exception ignored) {
        } finally {
            semaphore.release();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartupProbe() {
        if (!probeOnStartup) return;
        HealthStatus hs = healthProbe();
        if (hs.ok()) {
            log.info("DuckDB startup probe PASSED (version={}, latency={}ms, memory_limit={}, threads={})",
                    hs.version(), hs.probeLatencyMs(), hs.memoryLimit(), hs.threads());
        } else {
            log.error("DuckDB startup probe FAILED: {}", hs.message());
        }
    }

    @Override
    public HealthStatus healthProbe() {
        long t0 = System.nanoTime();
        Path probeFile = null;
        DuckDBConnection conn = null;
        String version = "";
        try {
            conn = borrowConnection();
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(queryTimeoutSec);
                try (ResultSet rs = st.executeQuery("SELECT version()")) {
                    if (rs.next()) version = rs.getString(1);
                }
                probeFile = Files.createTempFile(tempDir, "probe-", ".parquet");
                String pLit = escapeSqlLiteral(probeFile.toString());
                st.execute("COPY (SELECT '00123' AS zip, '12345678901234567890.00000000000000000001' AS precise, '' AS empty_str) "
                        + "TO '" + pLit + "' (FORMAT PARQUET, COMPRESSION ZSTD)");
                String magic = detectColumnarMagic(probeFile);
                if (!"PARQUET".equals(magic)) {
                    throw new IllegalStateException("Expected PAR1 magic, got: " + magic);
                }
                try (ResultSet rs = st.executeQuery("SELECT zip, precise, empty_str FROM read_parquet('" + pLit + "')")) {
                    if (!rs.next()) throw new IllegalStateException("Probe parquet returned 0 rows");
                    if (!"00123".equals(rs.getString(1))
                            || !"12345678901234567890.00000000000000000001".equals(rs.getString(2))
                            || !"".equals(rs.getString(3))) {
                        throw new IllegalStateException("Probe parquet semantic mismatch");
                    }
                }
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            HealthStatus status = new HealthStatus(true, version, memoryLimit, threads, maxConcurrent,
                    tempDir.toString(), true, ms, "OK");
            lastHealth = status;
            return status;
        } catch (Throwable ex) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            HealthStatus status = new HealthStatus(false, version, memoryLimit, threads, maxConcurrent,
                    tempDir.toString(), false, ms, ex.getClass().getSimpleName() + ": " + ex.getMessage());
            lastHealth = status;
            return status;
        } finally {
            releaseConnection(conn);
            if (probeFile != null) {
                try { Files.deleteIfExists(probeFile); } catch (IOException ignored) {}
            }
        }
    }

    @Override
    public String detectColumnarMagic(Path file) {
        if (file == null || !Files.isRegularFile(file)) return "UNKNOWN";
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(6);
            if (head.length >= 4 && head[0] == 'P' && head[1] == 'A' && head[2] == 'R' && head[3] == '1') {
                return "PARQUET";
            }
            if (head.length >= 6 && head[0] == 'A' && head[1] == 'R' && head[2] == 'R'
                    && head[3] == 'O' && head[4] == 'W' && head[5] == '1') {
                return "ARROW_IPC";
            }
            return "UNKNOWN";
        } catch (IOException ex) {
            return "UNKNOWN";
        }
    }

    @Override
    public ParquetConvertResult convertStructuredToParquet(Path inputFile, Path outputParquet, ParquetConvertOptions options) {
        if (inputFile == null || !Files.isRegularFile(inputFile)) {
            throw new IllegalArgumentException("输入文件不存在：" + inputFile);
        }
        String kind = options == null || options.inputKind() == null ? "csv" : options.inputKind().toLowerCase(Locale.ROOT);
        boolean allVarchar = options == null || options.allVarchar();
        boolean unionByName = options == null || options.unionByName();

        DuckDBConnection conn = null;
        try {
            Files.createDirectories(outputParquet.toAbsolutePath().getParent());
            conn = borrowConnection();
            String inLit = escapeSqlLiteral(inputFile.toAbsolutePath().toString());
            String outLit = escapeSqlLiteral(outputParquet.toAbsolutePath().toString());

            String readExpr;
            if ("parquet".equals(kind)) {
                if (!"PARQUET".equals(detectColumnarMagic(inputFile))) {
                    throw new IllegalArgumentException("文件并非有效 PAR1 Parquet 格式");
                }
                readExpr = "read_parquet('" + inLit + "')";
            } else if ("csv".equals(kind)) {
                readExpr = "read_csv('" + inLit + "', header=true, all_varchar=" + allVarchar
                        + ", nullstr='__HDG_NEVER_NULL__', strict_mode=true)";
            } else if ("jsonl".equals(kind) || "json".equals(kind)) {
                String fmt = "jsonl".equals(kind) ? "newline_delimited" : "array";
                // Keep exact numeric/string fidelity by avoiding silent DOUBLE coercion when allVarchar is requested
                readExpr = "read_json('" + inLit + "', format='" + fmt + "', union_by_name=" + unionByName
                        + (allVarchar ? ", auto_detect=true, convert_strings_to_integers=false" : "") + ")";
            } else {
                throw new IllegalArgumentException("不支持转换的结构化格式：" + kind);
            }

            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(queryTimeoutSec);
                if ("parquet".equals(kind)) {
                    Files.copy(inputFile, outputParquet, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    st.execute("COPY (SELECT * FROM " + readExpr + ") TO '" + outLit
                            + "' (FORMAT PARQUET, COMPRESSION ZSTD)");
                }
                long rowCount = 0L;
                try (ResultSet rs = st.executeQuery("SELECT count(*) FROM read_parquet('" + outLit + "')")) {
                    if (rs.next()) rowCount = rs.getLong(1);
                }
                List<String> cols = new ArrayList<>();
                Map<String, String> colTypes = new LinkedHashMap<>();
                try (ResultSet rs = st.executeQuery("DESCRIBE SELECT * FROM read_parquet('" + outLit + "')")) {
                    while (rs.next()) {
                        String cname = rs.getString("column_name");
                        String ctype = rs.getString("column_type");
                        cols.add(cname);
                        colTypes.put(cname, ctype);
                    }
                }
                long pBytes = Files.size(outputParquet);
                return new ParquetConvertResult(rowCount, cols, colTypes, pBytes, "ZSTD");
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new IllegalStateException("DuckDB Parquet 转换失败：" + ex.getMessage(), ex);
        } finally {
            releaseConnection(conn);
        }
    }

    @Override
    public ParquetQueryResult queryParquet(List<Path> parquetFiles, List<String> selectColumns,
                                           String whereClause, List<Object> params, int limit, int offset) {
        if (parquetFiles == null || parquetFiles.isEmpty()) {
            return new ParquetQueryResult(List.of(), List.of(), 0L);
        }
        String fileArray = buildFileArraySql(parquetFiles);
        String selectExpr = "*";
        if (selectColumns != null && !selectColumns.isEmpty()) {
            List<String> quoted = new ArrayList<>();
            for (String c : selectColumns) {
                if (!SAFE_IDENT.matcher(c).matches()) {
                    throw new IllegalArgumentException("非法列名：" + c);
                }
                quoted.add("\"" + c.replace("\"", "\"\"") + "\"");
            }
            selectExpr = String.join(", ", quoted);
        }
        String whereSql = (whereClause == null || whereClause.isBlank()) ? "" : " WHERE " + whereClause;
        int safeLimit = Math.max(1, Math.min(limit, 5000));
        int safeOffset = Math.max(0, offset);

        DuckDBConnection conn = null;
        try {
            conn = borrowConnection();
            long total = 0L;
            String countSql = "SELECT count(*) FROM read_parquet(" + fileArray + ", union_by_name=true)" + whereSql;
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setQueryTimeout(queryTimeoutSec);
                bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) total = rs.getLong(1);
                }
            }
            String dataSql = "SELECT " + selectExpr + " FROM read_parquet(" + fileArray + ", union_by_name=true)"
                    + whereSql + " LIMIT " + safeLimit + " OFFSET " + safeOffset;
            List<String> cols = new ArrayList<>();
            List<Map<String, Object>> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(dataSql)) {
                ps.setQueryTimeout(queryTimeoutSec);
                bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cc = md.getColumnCount();
                    for (int i = 1; i <= cc; i++) cols.add(md.getColumnLabel(i));
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= cc; i++) {
                            row.put(cols.get(i - 1), rs.getObject(i));
                        }
                        rows.add(row);
                    }
                }
            }
            return new ParquetQueryResult(cols, rows, total);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new IllegalStateException("DuckDB 查询失败：" + ex.getMessage(), ex);
        } finally {
            releaseConnection(conn);
        }
    }

    @Override
    public Map<String, Object> statsParquet(List<Path> parquetFiles) {
        if (parquetFiles == null || parquetFiles.isEmpty()) {
            return Map.of("row_count", 0L, "columns", List.of());
        }
        String fileArray = buildFileArraySql(parquetFiles);
        DuckDBConnection conn = null;
        try {
            conn = borrowConnection();
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(queryTimeoutSec);
                long rowCount = 0L;
                try (ResultSet rs = st.executeQuery("SELECT count(*) FROM read_parquet(" + fileArray + ", union_by_name=true)")) {
                    if (rs.next()) rowCount = rs.getLong(1);
                }
                List<Map<String, Object>> colStats = new ArrayList<>();
                try (ResultSet rs = st.executeQuery("SUMMARIZE SELECT * FROM read_parquet(" + fileArray + ", union_by_name=true)")) {
                    while (rs.next()) {
                        Map<String, Object> cs = new LinkedHashMap<>();
                        cs.put("column", rs.getString("column_name"));
                        cs.put("type", rs.getString("column_type"));
                        cs.put("min", rs.getString("min"));
                        cs.put("max", rs.getString("max"));
                        cs.put("approx_unique", rs.getObject("approx_unique"));
                        cs.put("null_percentage", rs.getObject("null_percentage"));
                        colStats.add(cs);
                    }
                }
                return Map.of("row_count", rowCount, "columns", colStats);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("DuckDB 统计失败：" + ex.getMessage(), ex);
        } finally {
            releaseConnection(conn);
        }
    }

    public HealthStatus getLastHealth() {
        return lastHealth != null ? lastHealth : healthProbe();
    }

    private static String buildFileArraySql(List<Path> files) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < files.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("'").append(escapeSqlLiteral(files.get(i).toAbsolutePath().toString())).append("'");
        }
        sb.append("]");
        return sb.toString();
    }

    private static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        if (params == null) return;
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    private static String escapeSqlLiteral(String s) {
        return s.replace("'", "''");
    }

    @PreDestroy
    public synchronized void close() {
        if (rootConn != null) {
            try { rootConn.close(); } catch (Exception ignored) {}
            rootConn = null;
        }
    }
}
