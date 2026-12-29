package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.ApiError.check;

@Component
class LocalStore {
    private final Path root;
    private final String worker;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    LocalStore(@Value("${dg.root}") String root, @Value("${dg.worker}") String worker,
               JdbcTemplate db, ObjectMapper mapper) throws IOException {
        this.root = Files.createDirectories(Path.of(root).toAbsolutePath()).toRealPath();
        this.worker = worker;
        this.db = db;
        this.mapper = mapper;
    }

    private Path path(UUID id) {
        return root.resolve(id.toString().substring(0, 2)).resolve(id.toString());
    }

    private String checksum(Path p) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS), sha)) {
                stream.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    Path verified(UUID id, String expected) {
        Path p = path(id);
        try {
            if (!Files.isSymbolicLink(p.getParent()) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                    && checksum(p).equals(expected)) return p;
        } catch (IOException ignored) {
            // Return the same error without leaking server paths.
        }
        throw new ApiError(409, "原件缺失或校验失败，请联系管理员恢复原件");
    }

    private record Report(int rows, int missing, int duplicates, String error) {}

    private Report inspect(Path input, String kind, Path output) throws IOException {
        Process proc = new ProcessBuilder("python3", "-I", worker, input.toString(), kind, output.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            proc.getOutputStream().close();
            if (!proc.waitFor(30, TimeUnit.SECONDS) || proc.exitValue() != 0)
                throw new ApiError(503, "解析器超时或不可用");
            try (var stdout = proc.getInputStream()) {
                Report report = mapper.readValue(stdout, Report.class);
                if (report.error != null) throw new ApiError(422, report.error);
                return report;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiError(503, "解析已中断");
        } finally {
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    private void insertRows(UUID asset, Path output, int expected) throws IOException {
        try (var lines = Files.newBufferedReader(output)) {
            int ordinal = 0;
            List<Object[]> batch = new ArrayList<>();
            for (String row; (row = lines.readLine()) != null;) {
                batch.add(new Object[]{asset, ++ordinal, row});
                if (batch.size() == 250 || ordinal == expected) {
                    db.batchUpdate("INSERT INTO data_row VALUES(?,?,?::jsonb)", batch);
                    batch.clear();
                }
            }
            check(ordinal == expected, "解析记录数异常");
        } catch (DataIntegrityViolationException ex) {
            throw new ApiError(422, "存在 PostgreSQL JSONB 无法存储的字符或数值");
        }
    }

    private void cleanup(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            System.getLogger("LocalStore").log(System.Logger.Level.WARNING, "临时文件待清理", ex);
        }
    }

    UUID ingest(MultipartFile file, String kind) {
        check(!file.isEmpty(), "不接受空文件");
        if (file.getSize() > 64L * 1024 * 1024) throw new ApiError(413, "单个文件不能超过 64 MiB");
        boolean table = Set.of("csv", "json", "jsonl").contains(kind);
        if (table && file.getSize() > 12L * 1024 * 1024)
            throw new ApiError(422, "结构化文件最大 12 MiB，请拆分后再上传");
        UUID id = UUID.randomUUID();
        Path target = path(id);
        boolean sync = TransactionSynchronizationManager.isSynchronizationActive();
        boolean committed = false;
        try {
            Files.createDirectories(target.getParent());
            check(!Files.isSymbolicLink(target.getParent()), "存储目录异常");
            Path temp = Files.createTempFile(root, "rows-", ".tmp");
            try {
                Files.createFile(target);
                if (sync) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            if (status == STATUS_ROLLED_BACK) cleanup(target);
                        }
                    });
                }
                try (var input = file.getInputStream(); var out = Files.newOutputStream(target)) {
                    input.transferTo(out);
                }
                Report report = table ? inspect(target, kind, temp) : new Report(0,0,0,null);
                db.update("INSERT INTO asset(id,sha256,bytes,kind,row_count,missing_rows,duplicate_rows) VALUES (?,?,?,?,?,?,?)",
                        id, checksum(target), Files.size(target), kind, report.rows, report.missing, report.duplicates);
                if (table) insertRows(id, temp, report.rows);
                committed = true;
                return id;
            } finally {
                cleanup(temp);
                if (!sync && !committed) cleanup(target);
            }
        } catch (IOException ex) {
            throw new ApiError(503, "写入原件或调用解析器失败，请检查磁盘与 Python 配置");
        }
    }
}
