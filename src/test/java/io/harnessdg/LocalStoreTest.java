package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class LocalStoreTest {
    @TempDir
    Path tempDir;

    private LocalStore newStore() throws IOException {
        return new LocalStore(tempDir.toString(), "worker/inspect_file.py", mock(JdbcTemplate.class), new ObjectMapper());
    }

    private String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private long fileCount() throws IOException {
        try (Stream<Path> s = Files.walk(tempDir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void verifiedAcceptsMatchingAndRejectsTamperedMissingSymlink() throws Exception {
        LocalStore store = newStore();
        UUID id = UUID.randomUUID();
        byte[] content = "hello harness".getBytes();
        Path parent = tempDir.resolve(id.toString().substring(0, 2));
        Files.createDirectories(parent);
        Path target = parent.resolve(id.toString());
        Files.write(target, content);
        String digest = sha256(content);

        assertEquals(target, store.verified(id, digest));
        assertEquals(409, assertThrows(ApiError.class, () -> store.verified(id, sha256("other".getBytes()))).status);
        assertEquals(409, assertThrows(ApiError.class, () -> store.verified(UUID.randomUUID(), digest)).status);

        UUID linkId = UUID.randomUUID();
        Path linkParent = tempDir.resolve(linkId.toString().substring(0, 2));
        Files.createDirectories(linkParent);
        Files.createSymbolicLink(linkParent.resolve(linkId.toString()), target);
        assertEquals(409, assertThrows(ApiError.class, () -> store.verified(linkId, digest)).status);

        UUID symDirId = UUID.randomUUID();
        Path realDir = tempDir.resolve("realdir");
        Files.createDirectories(realDir);
        Files.write(realDir.resolve(symDirId.toString()), content);
        Path symParent = tempDir.resolve(symDirId.toString().substring(0, 2));
        if (!Files.exists(symParent)) {
            Files.createSymbolicLink(symParent, realDir);
            assertEquals(409, assertThrows(ApiError.class, () -> store.verified(symDirId, digest)).status);
        }
    }

    @Test
    void ingestRejectsEmptyAndOversizedWithoutLeavingFiles() throws Exception {
        LocalStore store = newStore();

        MockMultipartFile empty = new MockMultipartFile("file", "empty.csv", "text/csv", new byte[0]);
        assertEquals(422, assertThrows(ApiError.class, () -> store.ingest(empty, "csv")).status);
        assertEquals(0, fileCount());

        MockMultipartFile bigCsv = new MockMultipartFile("file", "big.csv", "text/csv", new byte[0]) {
            @Override public boolean isEmpty() { return false; }
            @Override public long getSize() { return 12L * 1024 * 1024 + 1; }
        };
        assertEquals(422, assertThrows(ApiError.class, () -> store.ingest(bigCsv, "csv")).status);
        assertEquals(0, fileCount());

        MockMultipartFile bigBin = new MockMultipartFile("file", "big.bin", "application/octet-stream", new byte[0]) {
            @Override public boolean isEmpty() { return false; }
            @Override public long getSize() { return 64L * 1024 * 1024 + 1; }
        };
        assertEquals(413, assertThrows(ApiError.class, () -> store.ingest(bigBin, "binary")).status);
        assertEquals(0, fileCount());
    }
}
