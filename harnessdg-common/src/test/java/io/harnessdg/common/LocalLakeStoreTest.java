package io.harnessdg.common;

import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.service.LocalLakeStore;
import io.harnessdg.common.service.StorageService;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.apache.commons.compress.archivers.tar.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LocalLakeStoreTest {
    @TempDir Path tempDir;

    private String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private byte[] buildTar(Map<String, byte[]> files, String symlinkName) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (var tos = new TarArchiveOutputStream(baos)) {
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (var e : files.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry(e.getKey());
                entry.setSize(e.getValue().length);
                tos.putArchiveEntry(entry);
                tos.write(e.getValue());
                tos.closeArchiveEntry();
            }
            if (symlinkName != null) {
                TarArchiveEntry link = new TarArchiveEntry(symlinkName, TarArchiveEntry.LF_SYMLINK);
                link.setLinkName("/etc/passwd");
                tos.putArchiveEntry(link);
                tos.closeArchiveEntry();
            }
        }
        return baos.toByteArray();
    }

    @Test
    void writesAssemblesAndVerifiesFileParts() throws Exception {
        LocalLakeStore store = new LocalLakeStore(tempDir.toString(), 0);
        UUID tid = UUID.randomUUID();
        UUID oid = UUID.randomUUID();
        byte[] p1 = "hello-".getBytes(StandardCharsets.UTF_8);
        byte[] p2 = "world!".getBytes(StandardCharsets.UTF_8);
        byte[] full = "hello-world!".getBytes(StandardCharsets.UTF_8);

        store.writePart(1, tid, oid, 2, new ByteArrayInputStream(p2), p2.length, sha(p2));
        store.writePart(1, tid, oid, 1, new ByteArrayInputStream(p1), p1.length, sha(p1));
        var stored = store.assembleFile(1, tid, oid, 2, full.length, sha(full));
        assertEquals(full.length, stored.bytes());
        assertEquals(sha(full), stored.sha256());
        assertArrayEquals(full, Files.readAllBytes(store.resolveVerified(stored.storageKey(), stored.sha256())));
    }

    @Test
    void rejectsDigestMismatchOnPart() throws Exception {
        LocalLakeStore store = new LocalLakeStore(tempDir.toString(), 0);
        byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
        ApiError ex = assertThrows(ApiError.class, () ->
                store.writePart(1, UUID.randomUUID(), UUID.randomUUID(), 1,
                        new ByteArrayInputStream(data), data.length, "0".repeat(64)));
        assertEquals(422, ex.status);
    }

    @Test
    void unpacksValidPackAndRejectsSymlinkOrTraversalOrMismatch() throws Exception {
        LocalLakeStore store = new LocalLakeStore(tempDir.toString(), 0);
        byte[] img1 = "png-bytes-1".getBytes(StandardCharsets.UTF_8);
        byte[] img2 = "png-bytes-2".getBytes(StandardCharsets.UTF_8);
        byte[] validTar = buildTar(Map.of("east/001.png", img1, "east/002.png", img2), null);
        UUID tid = UUID.randomUUID();
        UUID oid = UUID.randomUUID();
        store.writePart(1, tid, oid, 1, new ByteArrayInputStream(validTar), validTar.length, sha(validTar));
        var specs = List.of(
                new StorageService.PackMemberSpec(1, 0, "default", "train", "east/001.png", img1.length, sha(img1), "image", "S1"),
                new StorageService.PackMemberSpec(2, 1, "default", "train", "east/002.png", img2.length, sha(img2), "image", "S2")
        );
        var unpacked = store.unpackAndVerifyPack(1, tid, oid, 1, validTar.length, sha(validTar), specs);
        assertEquals(2, unpacked.size());

        byte[] badTar = buildTar(Map.of("east/001.png", img1), "evil-link");
        UUID badOid = UUID.randomUUID();
        store.writePart(1, tid, badOid, 1, new ByteArrayInputStream(badTar), badTar.length, sha(badTar));
        var ex = assertThrows(ApiError.class, () ->
                store.unpackAndVerifyPack(1, tid, badOid, 1, badTar.length, sha(badTar), List.of(specs.get(0))));
        assertEquals("UNSAFE_PACK_ENTRY", ex.code);

        byte[] travTar = buildTar(Map.of("../escape.txt", img1), null);
        UUID travOid = UUID.randomUUID();
        store.writePart(1, tid, travOid, 1, new ByteArrayInputStream(travTar), travTar.length, sha(travTar));
        var ex2 = assertThrows(ApiError.class, () ->
                store.unpackAndVerifyPack(1, tid, travOid, 1, travTar.length, sha(travTar),
                        List.of(new StorageService.PackMemberSpec(3, 0, "default", "train", "escape.txt", img1.length, sha(img1), "text", ""))));
        assertEquals("INVALID_PATH", ex2.code);
    }

    @Test
    void enforcesSafeRelativePaths() {
        assertTrue(LocalLakeStore.isSafeRelativePath("east/images/000001.png"));
        assertFalse(LocalLakeStore.isSafeRelativePath("/etc/passwd"));
        assertFalse(LocalLakeStore.isSafeRelativePath("../secret.txt"));
        assertFalse(LocalLakeStore.isSafeRelativePath("a/../b.txt"));
        assertFalse(LocalLakeStore.isSafeRelativePath("dir/"));
    }
}
