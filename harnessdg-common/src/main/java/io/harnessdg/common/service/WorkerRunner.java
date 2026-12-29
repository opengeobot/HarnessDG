package io.harnessdg.common.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.exception.ApiError;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import static io.harnessdg.common.exception.ApiError.check;

@Component
public class WorkerRunner {
    private final String workerPath;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final Path tempRoot;

    public WorkerRunner(@Value("${dg.worker}") String workerPath,
                        @Value("${dg.root}") String root,
                        JdbcTemplate db, ObjectMapper mapper) throws IOException {
        this.workerPath = workerPath;
        this.db = db;
        this.mapper = mapper;
        this.tempRoot = Files.createDirectories(Path.of(root).toAbsolutePath().resolve("tmp"));
    }

    public record WorkerError(int line, String field, String code, String message) {}
    public record StructuredResult(int rows, int missing, int duplicates, int sampleLinksCount, List<WorkerError> errors, String error) {}
    public record SampleLinkRaw(String sample_id, String ref) {}

    public static String classifyKind(String path) {
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = base.lastIndexOf('.');
        if (dot < 0 || dot == base.length() - 1) return "binary";
        String ext = base.substring(dot + 1).toLowerCase(Locale.ROOT);
        return switch (ext) {
            case "csv", "json", "jsonl" -> ext;
            case "jpg", "jpeg", "png", "webp", "gif", "tif", "tiff" -> "image";
            case "wav", "mp3", "ogg", "flac" -> "audio";
            case "mp4", "webm" -> "video";
            case "txt", "md" -> "text";
            default -> "binary";
        };
    }

    public static boolean isStructured(String kind) {
        return Set.of("csv", "json", "jsonl").contains(kind);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> inspectMedia(Path file, String kind) {
        try {
            Process proc = new ProcessBuilder("python3", "-I", workerPath,
                    "--mode", "media", "--input", file.toString(), "--kind", kind)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            proc.getOutputStream().close();
            if (!proc.waitFor(30, TimeUnit.SECONDS) || proc.exitValue() != 0) {
                proc.destroyForcibly();
                return Map.of();
            }
            try (var stdout = proc.getInputStream()) {
                Map<String, Object> map = mapper.readValue(stdout, Map.class);
                Object meta = map.get("metadata");
                return meta instanceof Map<?, ?> ? (Map<String, Object>) meta : Map.of();
            }
        } catch (Exception ex) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    public StructuredResult inspectStructuredAndStageRows(UUID assetId, Path file, String kind,
                                                          String specJson, String ruleDigest,
                                                          List<SampleLinkRaw> outLinks) {
        Path rowsFile = null;
        Path specFile = null;
        Path linksFile = null;
        try {
            rowsFile = Files.createTempFile(tempRoot, "rows-", ".jsonl");
            linksFile = Files.createTempFile(tempRoot, "links-", ".jsonl");
            List<String> cmd = new ArrayList<>(List.of(
                    "python3", "-I", workerPath,
                    "--mode", "structured", "--input", file.toString(),
                    "--kind", kind, "--out", rowsFile.toString(),
                    "--links-out", linksFile.toString(),
                    "--max-cols", "2000",
                    "--max-row-bytes", "4194304"
            ));
            if (specJson != null && !specJson.isBlank() && !"{}".equals(specJson.strip())) {
                specFile = Files.createTempFile(tempRoot, "spec-", ".json");
                Files.writeString(specFile, specJson);
                cmd.add("--spec");
                cmd.add(specFile.toString());
            }
            Process proc = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            proc.getOutputStream().close();
            if (!proc.waitFor(180, TimeUnit.SECONDS) || proc.exitValue() != 0) {
                proc.destroyForcibly();
                throw new ApiError(503, "WORKER_TIMEOUT", "解析器超时或不可用", true, Map.of());
            }
            Map<String, Object> raw;
            try (var stdout = proc.getInputStream()) {
                raw = mapper.readValue(stdout, Map.class);
            }
            if (raw.get("error") != null) {
                return new StructuredResult(0, 0, 0, 0, List.of(), String.valueOf(raw.get("error")));
            }
            int rows = ((Number) raw.getOrDefault("rows", 0)).intValue();
            int missing = ((Number) raw.getOrDefault("missing", 0)).intValue();
            int dup = ((Number) raw.getOrDefault("duplicates", 0)).intValue();
            int linksCount = ((Number) raw.getOrDefault("sample_links_count", 0)).intValue();
            List<WorkerError> errs = new ArrayList<>();
            if (raw.get("errors") instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        errs.add(new WorkerError(
                                ((Number) m.get("line")).intValue(),
                                Objects.toString(m.get("field"), ""),
                                Objects.toString(m.get("code"), "VALIDATION_ERROR"),
                                Objects.toString(m.get("message"), "")
                        ));
                    }
                }
            }
            if (!errs.isEmpty()) {
                return new StructuredResult(rows, missing, dup, linksCount, errs, null);
            }

            if (outLinks != null && Files.exists(linksFile)) {
                try (var br = Files.newBufferedReader(linksFile)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (!line.isBlank()) {
                            outLinks.add(mapper.readValue(line, SampleLinkRaw.class));
                        }
                    }
                }
            }

            long rowSetId = db.queryForObject("""
                    INSERT INTO row_set(asset_id, rule_digest, row_count, missing_rows, duplicate_rows)
                    VALUES (?,?,?,?,?)
                    ON CONFLICT (asset_id, rule_digest) DO UPDATE
                        SET row_count=EXCLUDED.row_count, missing_rows=EXCLUDED.missing_rows, duplicate_rows=EXCLUDED.duplicate_rows
                    RETURNING id
                    """, Long.class, assetId, ruleDigest == null ? "" : ruleDigest, rows, missing, dup);

            try (var lines = Files.newBufferedReader(rowsFile)) {
                int ordinal = 0;
                List<Object[]> batch = new ArrayList<>(500);
                String row;
                while ((row = lines.readLine()) != null) {
                    batch.add(new Object[]{assetId, ++ordinal, rowSetId, row});
                    if (batch.size() == 500) {
                        db.batchUpdate("""
                                INSERT INTO data_row(asset_id, ordinal, row_set_id, payload)
                                VALUES (?,?,?,?::jsonb)
                                ON CONFLICT (asset_id, ordinal) DO NOTHING
                                """, batch);
                        batch.clear();
                    }
                }
                if (!batch.isEmpty()) {
                    db.batchUpdate("""
                            INSERT INTO data_row(asset_id, ordinal, row_set_id, payload)
                            VALUES (?,?,?,?::jsonb)
                            ON CONFLICT (asset_id, ordinal) DO NOTHING
                            """, batch);
                }
                check(ordinal == rows, "解析记录数异常");
            } catch (DataIntegrityViolationException ex) {
                return new StructuredResult(0, 0, 0, 0, List.of(), "存在 PostgreSQL JSONB 无法存储的字符或数值");
            }
            return new StructuredResult(rows, missing, dup, linksCount, List.of(), null);
        } catch (ApiError e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiError(503, "SERVICE_UNAVAILABLE", "解析已中断");
        } catch (IOException e) {
            throw new ApiError(503, "SERVICE_UNAVAILABLE", "调用解析器失败");
        } finally {
            LocalLakeStore.deleteQuietly(rowsFile);
            LocalLakeStore.deleteQuietly(specFile);
            LocalLakeStore.deleteQuietly(linksFile);
        }
    }

    public String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }
}
