package io.harnessdg.common;

import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.service.LocalLakeStore;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CasAndRangeIntegrityTest {

    @TempDir
    Path tempDir;

    @Test
    void casDeduplicatesSameShaAndRangeCheckDetectsSameLengthBitFlip() throws Exception {
        LocalLakeStore store = new LocalLakeStore(tempDir.toString(), 1024L);
        byte[] data = new byte[200_000];
        new Random(42).nextBytes(data);
        Path src = tempDir.resolve("orig.bin");
        Files.write(src, data);
        String sha = store.computeSha256(src);

        var r1 = store.storeCasFromFile(1L, src, sha, 65536);
        assertFalse(r1.deduplicated());
        assertEquals(sha, r1.sha256());
        assertEquals(4, r1.chunkDigests().size()); // ceil(200000 / 65536) = 4

        var r2 = store.storeCasFromFile(1L, src, sha, 65536);
        assertTrue(r2.deduplicated());
        assertEquals(r1.storageKey(), r2.storageKey());

        // Clean chunk 0 read passes
        Path resolved = store.resolveForRange(r1.storageKey(), sha, 0, 1024, r1.chunkDigests(), 65536);
        assertTrue(Files.isRegularFile(resolved));

        // Flip 1 byte in chunk 2 (same length!)
        byte[] tampered = Files.readAllBytes(resolved);
        tampered[140_000] ^= 0x01;
        Files.write(resolved, tampered);

        // Chunk 0 still valid for range in chunk 0
        assertDoesNotThrow(() -> store.resolveForRange(r1.storageKey(), sha, 0, 1024, r1.chunkDigests(), 65536));
        // Range touching chunk 2 MUST fail with 409 ASSET_CORRUPTED
        ApiError err = assertThrows(ApiError.class, () ->
                store.resolveForRange(r1.storageKey(), sha, 135_000, 150_000, r1.chunkDigests(), 65536));
        assertEquals(409, err.status);
        assertEquals("ASSET_CORRUPTED", err.code);
    }

    @Test
    void legacyPrefixResolvesRelativeToDataRoot() throws Exception {
        LocalLakeStore store = new LocalLakeStore(tempDir.toString(), 1024L);
        Path target = tempDir.resolve("ab").resolve("abc-uuid");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "legacy-data");
        assertEquals(target.toRealPath(), store.resolveKeyPath("legacy/ab/abc-uuid").toRealPath());
    }

    @Test
    void reconcileCoversCasAndParquetBuckets() throws Exception {
        LocalLakeStore store = new LocalLakeStore(tempDir.toString(), 1024L);
        Path orphanCas = tempDir.resolve("cas/1/aa/bb/aabbcc");
        Files.createDirectories(orphanCas.getParent());
        Files.write(orphanCas, new byte[]{1, 2, 3});
        Path orphanPq = tempDir.resolve("parquet/1/orphan.parquet");
        Files.createDirectories(orphanPq.getParent());
        Files.write(orphanPq, new byte[]{4, 5, 6});
        var rec = store.reconcile(1L, List.of());
        @SuppressWarnings("unchecked")
        List<String> orphaned = (List<String>) rec.get("orphaned_files");
        assertTrue(orphaned.contains("cas/1/aa/bb/aabbcc"));
        assertTrue(orphaned.contains("parquet/1/orphan.parquet"));
    }
}
