package io.harnessdg.common.service;

import io.harnessdg.common.exception.ApiError;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.text.Normalizer;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.apache.commons.compress.archivers.tar.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class LocalLakeStore implements StorageService {
    public final Path root;
    private final long safetyFreeBytes;

    public LocalLakeStore(@Value("${dg.root}") String root,
                          @Value("${dg.transfer.safety-free-bytes:52428800}") long safetyFreeBytes) throws IOException {
        this.root = Files.createDirectories(Path.of(root).toAbsolutePath()).toRealPath();
        this.safetyFreeBytes = safetyFreeBytes;
    }

    Path stagingDir(long workspaceId, UUID taskId) {
        return root.resolve("staging").resolve(String.valueOf(workspaceId)).resolve(taskId.toString());
    }

    Path partPath(long workspaceId, UUID taskId, UUID objectId, int partNum) {
        return stagingDir(workspaceId, taskId).resolve(objectId.toString()).resolve("part-" + partNum);
    }

    Path rawPath(long workspaceId, UUID assetId) {
        String id = assetId.toString();
        return root.resolve("raw").resolve(String.valueOf(workspaceId)).resolve(id.substring(0, 2)).resolve(id);
    }

    String rawStorageKey(long workspaceId, UUID assetId) {
        String id = assetId.toString();
        return "raw/" + workspaceId + "/" + id.substring(0, 2) + "/" + id;
    }

    public static String casStorageKey(long workspaceId, String sha256) {
        String s = sha256.toLowerCase(Locale.ROOT);
        return "cas/" + workspaceId + "/" + s.substring(0, 2) + "/" + s.substring(2, 4) + "/" + s;
    }

    @Override
    public Path resolveKeyPath(String storageKey) {
        return keyToPath(storageKey);
    }

    @Override
    public CasWriteResult storeCasFromFile(long workspaceId, Path sourceFile, String expectedSha256, int chunkSizeBytes) {
        if (sourceFile == null || !Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiError(409, "ASSET_CORRUPTED", "源原件缺失，无法写入 CAS");
        }
        int safeChunkSize = chunkSizeBytes > 0 ? chunkSizeBytes : 8 * 1024 * 1024;
        String sha = expectedSha256 == null ? "" : expectedSha256.strip().toLowerCase(Locale.ROOT);
        try {
            long totalBytes = Files.size(sourceFile);
            MessageDigest fullMd = MessageDigest.getInstance("SHA-256");
            MessageDigest chunkMd = MessageDigest.getInstance("SHA-256");
            List<String> chunkDigests = new ArrayList<>();
            long chunkWritten = 0;

            String tempName = ".tmp-" + UUID.randomUUID();
            Path tmpDir = root.resolve("cas").resolve(String.valueOf(workspaceId)).resolve(".tmp");
            Files.createDirectories(tmpDir);
            Path tmpFile = tmpDir.resolve(tempName);

            try (var in = Files.newInputStream(sourceFile, LinkOption.NOFOLLOW_LINKS);
                 var out = Files.newOutputStream(tmpFile, StandardOpenOption.CREATE_NEW)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    fullMd.update(buf, 0, n);
                    int off = 0;
                    while (off < n) {
                        int take = (int) Math.min(n - off, safeChunkSize - chunkWritten);
                        chunkMd.update(buf, off, take);
                        chunkWritten += take;
                        off += take;
                        if (chunkWritten == safeChunkSize) {
                            chunkDigests.add(HexFormat.of().formatHex(chunkMd.digest()));
                            chunkMd.reset();
                            chunkWritten = 0;
                        }
                    }
                    out.write(buf, 0, n);
                }
                if (chunkWritten > 0) {
                    chunkDigests.add(HexFormat.of().formatHex(chunkMd.digest()));
                }
            }
            // fsync before placing into immutable CAS path
            try (var ch = java.nio.channels.FileChannel.open(tmpFile, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            String actualSha = HexFormat.of().formatHex(fullMd.digest());
            if (!sha.isEmpty() && !actualSha.equalsIgnoreCase(sha)) {
                deleteQuietly(tmpFile);
                throw new ApiError(409, "ASSET_CORRUPTED", "写入 CAS 时 SHA-256 校验不匹配");
            }
            String key = casStorageKey(workspaceId, actualSha);
            Path dest = keyToPath(key);
            Files.createDirectories(dest.getParent());
            boolean dedup = false;
            if (Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.size(dest) == totalBytes) {
                    deleteQuietly(tmpFile);
                    dedup = true;
                } else {
                    deleteQuietly(tmpFile);
                    throw new ApiError(409, "ASSET_CORRUPTED", "CAS 既有对象长度异常：" + actualSha);
                }
            } else {
                try {
                    Files.move(tmpFile, dest, StandardCopyOption.ATOMIC_MOVE);
                } catch (FileAlreadyExistsException ex) {
                    deleteQuietly(tmpFile);
                    dedup = true;
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tmpFile, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return new CasWriteResult(key, actualSha, totalBytes, chunkDigests, safeChunkSize, dedup);
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception ex) {
            throw new ApiError(503, "CAS_WRITE_FAILED", "写入 CAS 存储失败：" + ex.getMessage());
        }
    }

    @Override
    public Path resolveForRange(String storageKey, String expectedSha256, long rangeStart, long rangeEnd,
                                List<String> chunkDigests, int chunkSizeBytes) {
        if (chunkDigests == null || chunkDigests.isEmpty() || chunkSizeBytes <= 0) {
            return resolveVerified(storageKey, expectedSha256);
        }
        Path p = keyToPath(storageKey);
        try {
            if (Files.isSymbolicLink(p.getParent()) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new ApiError(409, "ASSET_CORRUPTED", "原件缺失，请联系管理员核查恢复");
            }
            long fileSize = Files.size(p);
            int expectedChunks = (int) Math.max(1, (fileSize + chunkSizeBytes - 1) / chunkSizeBytes);
            if (chunkDigests.size() != expectedChunks) {
                return resolveVerified(storageKey, expectedSha256);
            }
            long safeStart = Math.max(0L, Math.min(rangeStart, Math.max(0L, fileSize - 1)));
            long safeEnd = Math.max(safeStart, Math.min(rangeEnd, Math.max(0L, fileSize - 1)));
            int firstChunk = (int) (safeStart / chunkSizeBytes);
            int lastChunk = (int) (safeEnd / chunkSizeBytes);
            try (var raf = new RandomAccessFile(p.toFile(), "r")) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[65536];
                for (int ci = firstChunk; ci <= lastChunk; ci++) {
                    long offset = (long) ci * chunkSizeBytes;
                    long remaining = Math.min(chunkSizeBytes, fileSize - offset);
                    raf.seek(offset);
                    md.reset();
                    while (remaining > 0) {
                        int n = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
                        if (n < 0) throw new IOException("Unexpected EOF");
                        md.update(buf, 0, n);
                        remaining -= n;
                    }
                    String actual = HexFormat.of().formatHex(md.digest());
                    if (!actual.equalsIgnoreCase(chunkDigests.get(ci))) {
                        throw new ApiError(409, "ASSET_CORRUPTED", "原件分块 #" + ci + " SHA-256 校验失败，已阻断读取");
                    }
                }
            }
            return p;
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception ex) {
            throw new ApiError(409, "ASSET_CORRUPTED", "原件分块校验失败，请联系管理员核查恢复");
        }
    }

    Path keyToPath(String storageKey) {
        if (storageKey == null || storageKey.isBlank() || storageKey.contains("..")) {
            throw new ApiError(409, "ASSET_CORRUPTED", "存储键无效");
        }
        String rel = storageKey.startsWith("legacy/") ? storageKey.substring("legacy/".length()) : storageKey;
        Path p = root.resolve(rel).normalize();
        if (!p.startsWith(root)) {
            throw new ApiError(409, "ASSET_CORRUPTED", "存储路径越界");
        }
        return p;
    }

    @Override
    public void checkBudget(long requiredBytes) {
        try {
            long usable = Files.getFileStore(root).getUsableSpace();
            if (usable < requiredBytes + safetyFreeBytes) {
                throw new ApiError(507, "INSUFFICIENT_STORAGE",
                        "存储空间不足：可用 " + (usable / 1048576) + " MiB，需要至少 " + ((requiredBytes + safetyFreeBytes) / 1048576) + " MiB",
                        false, Map.of("usable_bytes", usable, "required_bytes", requiredBytes + safetyFreeBytes));
            }
        } catch (IOException ex) {
            throw new ApiError(503, "SERVICE_UNAVAILABLE", "无法读取存储空间信息");
        }
    }

    @Override
    public String computeSha256(Path file) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), sha)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void writePart(long workspaceId, UUID taskId, UUID objectId, int partNum,
                          InputStream in, long expectedLength, String expectedSha256) {
        if (expectedLength <= 0) {
            throw new ApiError(422, "VALIDATION_ERROR", "分块长度必须大于 0");
        }
        if (expectedSha256 == null || !expectedSha256.matches("[0-9a-fA-F]{64}")) {
            throw new ApiError(422, "VALIDATION_ERROR", "分块摘要格式无效（需要 64 位十六进制 SHA-256）");
        }
        checkBudget(expectedLength);
        Path target = partPath(workspaceId, taskId, objectId, partNum);
        Path temp = target.resolveSibling("part-" + partNum + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long written = 0;
            byte[] buf = new byte[65536];
            try (var out = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    written += n;
                    if (written > expectedLength) {
                        throw new ApiError(422, "PART_LENGTH_MISMATCH", "分块字节长度超出声明值",
                                false, Map.of("part", partNum, "expected", expectedLength));
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (written != expectedLength) {
                throw new ApiError(422, "PART_LENGTH_MISMATCH", "分块字节长度不符",
                        false, Map.of("part", partNum, "expected", expectedLength, "actual", written));
            }
            String actualSha = HexFormat.of().formatHex(md.digest());
            if (!actualSha.equalsIgnoreCase(expectedSha256)) {
                throw new ApiError(422, "PART_DIGEST_MISMATCH", "分块 SHA-256 校验失败",
                        true, Map.of("part", partNum, "expected", expectedSha256.toLowerCase(Locale.ROOT), "actual", actualSha));
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (ApiError e) {
            deleteQuietly(temp);
            throw e;
        } catch (Exception e) {
            deleteQuietly(temp);
            throw new ApiError(503, "SERVICE_UNAVAILABLE", "写入传输块失败");
        }
    }

    @Override
    public StoredObject assembleFile(long workspaceId, UUID taskId, UUID objectId,
                                     int partCount, long totalBytes, String expectedSha256) {
        checkBudget(totalBytes);
        UUID assetId = UUID.randomUUID();
        Path target = rawPath(workspaceId, assetId);
        Path temp = stagingDir(workspaceId, taskId).resolve("assemble-" + objectId + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            Files.createDirectories(temp.getParent());
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0;
            byte[] buf = new byte[65536];
            try (var out = Files.newOutputStream(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (int i = 1; i <= partCount; i++) {
                    Path p = partPath(workspaceId, taskId, objectId, i);
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        throw new ApiError(422, "MISSING_PART", "缺失传输块 #" + i, true, Map.of("part", i));
                    }
                    try (var in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            md.update(buf, 0, n);
                            out.write(buf, 0, n);
                            total += n;
                        }
                    }
                }
            }
            String actualSha = HexFormat.of().formatHex(md.digest());
            if (total != totalBytes) {
                throw new ApiError(422, "SIZE_MISMATCH", "合并文件长度不符：期望 " + totalBytes + "，实际 " + total);
            }
            if (!actualSha.equalsIgnoreCase(expectedSha256)) {
                throw new ApiError(422, "DIGEST_MISMATCH", "合并文件 SHA-256 校验失败");
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            return new StoredObject(assetId, rawStorageKey(workspaceId, assetId), actualSha, total);
        } catch (ApiError e) {
            deleteQuietly(temp);
            throw e;
        } catch (Exception e) {
            deleteQuietly(temp);
            throw new ApiError(503, "SERVICE_UNAVAILABLE", "合并传输对象失败");
        }
    }

    public static String normalizeEntryPath(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String norm = Normalizer.normalize(raw.replace('\\', '/'), Normalizer.Form.NFC);
        if (norm.startsWith("./")) norm = norm.substring(2);
        return norm;
    }

    public static boolean isSafeRelativePath(String path) {
        if (path == null || path.isEmpty() || path.length() > 512) return false;
        if (path.startsWith("/") || path.contains("\\") || path.chars().anyMatch(Character::isISOControl)) return false;
        if (path.endsWith("/")) return false;
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        return true;
    }

    @Override
    public List<UnpackedMember> unpackAndVerifyPack(long workspaceId, UUID taskId, UUID objectId,
                                                    int partCount, long totalBytes, String expectedPackSha256,
                                                    List<PackMemberSpec> declaredMembers) {
        Path packFile = stagingDir(workspaceId, taskId).resolve("pack-" + objectId + ".tar");
        Path extractDir = stagingDir(workspaceId, taskId).resolve("extract-" + objectId);
        List<Path> promoted = new ArrayList<>();
        try {
            Files.createDirectories(extractDir);
            MessageDigest packMd = MessageDigest.getInstance("SHA-256");
            long total = 0;
            byte[] buf = new byte[65536];
            try (var out = Files.newOutputStream(packFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (int i = 1; i <= partCount; i++) {
                    Path p = partPath(workspaceId, taskId, objectId, i);
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        throw new ApiError(422, "MISSING_PART", "传输包缺失块 #" + i, true, Map.of("part", i));
                    }
                    try (var in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            packMd.update(buf, 0, n);
                            out.write(buf, 0, n);
                            total += n;
                        }
                    }
                }
            }
            String actualPackSha = HexFormat.of().formatHex(packMd.digest());
            if (total != totalBytes || !actualPackSha.equalsIgnoreCase(expectedPackSha256)) {
                throw new ApiError(422, "PACK_DIGEST_MISMATCH", "传输包长度或 SHA-256 校验失败",
                        false, Map.of("object_id", objectId.toString()));
            }

            Map<String, PackMemberSpec> expectedByPath = new LinkedHashMap<>();
            long totalMemberBytes = 0;
            for (PackMemberSpec m : declaredMembers) {
                String norm = normalizeEntryPath(m.path());
                if (!isSafeRelativePath(norm)) {
                    throw new ApiError(422, "INVALID_PATH", "成员路径不合法：" + m.path(),
                            false, Map.of("object_id", objectId.toString(), "path", m.path()));
                }
                if (expectedByPath.put(norm, m) != null) {
                    throw new ApiError(422, "DUPLICATE_MEMBER", "传输包清单存在重复路径：" + norm,
                            false, Map.of("object_id", objectId.toString(), "path", norm));
                }
                totalMemberBytes += m.bytes();
            }
            checkBudget(totalMemberBytes);

            Set<String> seen = new HashSet<>();
            List<Map.Entry<PackMemberSpec, Path>> stagedMembers = new ArrayList<>();
            Map<String, String> memberShas = new HashMap<>();

            try (var tis = new TarArchiveInputStream(new BufferedInputStream(Files.newInputStream(packFile)))) {
                TarArchiveEntry entry;
                while ((entry = tis.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    String rawName = entry.getName();
                    if (entry.isSymbolicLink() || entry.isLink() || (!entry.isFile())) {
                        throw new ApiError(422, "UNSAFE_PACK_ENTRY", "传输包包含非法链接或特殊文件：" + rawName,
                                false, Map.of("object_id", objectId.toString(), "path", rawName));
                    }
                    String norm = normalizeEntryPath(rawName);
                    if (!isSafeRelativePath(norm)) {
                        throw new ApiError(422, "INVALID_PATH", "传输包成员路径越界或非法：" + rawName,
                                false, Map.of("object_id", objectId.toString(), "path", rawName));
                    }
                    if (!seen.add(norm)) {
                        throw new ApiError(422, "DUPLICATE_MEMBER", "传输包存在重复成员路径：" + norm,
                                false, Map.of("object_id", objectId.toString(), "path", norm));
                    }
                    PackMemberSpec spec = expectedByPath.get(norm);
                    if (spec == null) {
                        throw new ApiError(422, "UNEXPECTED_MEMBER", "传输包包含未在清单声明的文件：" + norm,
                                false, Map.of("object_id", objectId.toString(), "path", norm));
                    }
                    Path memberTemp = extractDir.resolve(UUID.randomUUID().toString());
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    long written = 0;
                    try (var mout = Files.newOutputStream(memberTemp, StandardOpenOption.CREATE_NEW)) {
                        int n;
                        while ((n = tis.read(buf)) != -1) {
                            written += n;
                            if (written > spec.bytes()) {
                                throw new ApiError(422, "MEMBER_SIZE_MISMATCH", "传输包成员超出声明大小：" + norm,
                                        false, Map.of("object_id", objectId.toString(), "path", norm));
                            }
                            md.update(buf, 0, n);
                            mout.write(buf, 0, n);
                        }
                    }
                    String mSha = HexFormat.of().formatHex(md.digest());
                    if (written != spec.bytes() || !mSha.equalsIgnoreCase(spec.sha256())) {
                        throw new ApiError(422, "MEMBER_DIGEST_MISMATCH", "传输包成员大小或摘要不符：" + norm,
                                false, Map.of("object_id", objectId.toString(), "path", norm));
                    }
                    stagedMembers.add(Map.entry(spec, memberTemp));
                    memberShas.put(norm, mSha);
                }
            }
            if (seen.size() != expectedByPath.size()) {
                List<String> missing = expectedByPath.keySet().stream().filter(k -> !seen.contains(k)).limit(10).toList();
                throw new ApiError(422, "MISSING_MEMBER", "传输包缺少清单声明的文件：" + String.join(", ", missing),
                        false, Map.of("object_id", objectId.toString(), "path", missing.get(0)));
            }

            List<UnpackedMember> results = new ArrayList<>();
            for (var pair : stagedMembers) {
                PackMemberSpec spec = pair.getKey();
                UUID assetId = UUID.randomUUID();
                Path dest = rawPath(workspaceId, assetId);
                Files.createDirectories(dest.getParent());
                Files.move(pair.getValue(), dest, StandardCopyOption.REPLACE_EXISTING);
                promoted.add(dest);
                String norm = normalizeEntryPath(spec.path());
                results.add(new UnpackedMember(spec.id(), new StoredObject(assetId, rawStorageKey(workspaceId, assetId), memberShas.get(norm), spec.bytes())));
            }
            return results;
        } catch (ApiError e) {
            for (Path p : promoted) deleteQuietly(p);
            throw e;
        } catch (Exception e) {
            for (Path p : promoted) deleteQuietly(p);
            throw new ApiError(422, "PACK_CORRUPT", "传输包格式损坏或解包失败",
                    false, Map.of("object_id", objectId.toString()));
        } finally {
            deleteQuietly(packFile);
            deleteTreeQuietly(extractDir);
        }
    }

    @Override
    public StoredObject storeDirect(long workspaceId, InputStream in, long expectedBytes) {
        checkBudget(Math.max(expectedBytes, 1024));
        UUID assetId = UUID.randomUUID();
        Path target = rawPath(workspaceId, assetId);
        try {
            Files.createDirectories(target.getParent());
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long written = 0;
            byte[] buf = new byte[65536];
            try (var out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    written += n;
                }
            }
            if (written == 0) {
                deleteQuietly(target);
                throw new ApiError(422, "VALIDATION_ERROR", "不接受空文件");
            }
            return new StoredObject(assetId, rawStorageKey(workspaceId, assetId), HexFormat.of().formatHex(md.digest()), written);
        } catch (ApiError e) {
            deleteQuietly(target);
            throw e;
        } catch (Exception e) {
            deleteQuietly(target);
            throw new ApiError(503, "SERVICE_UNAVAILABLE", "保存原件失败");
        }
    }

    @Override
    public Path resolveVerified(String storageKey, String expectedSha256) {
        Path p = keyToPath(storageKey);
        try {
            if (!Files.isSymbolicLink(p.getParent()) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                    && computeSha256(p).equalsIgnoreCase(expectedSha256)) {
                return p;
            }
        } catch (IOException ignored) {
        }
        throw new ApiError(409, "ASSET_CORRUPTED", "原件缺失或 SHA-256 校验失败，请联系管理员核查恢复");
    }

    @Override
    public void cleanupTaskStaging(long workspaceId, UUID taskId) {
        deleteTreeQuietly(stagingDir(workspaceId, taskId));
    }

    @Override
    public void cleanupExpiredStaging(Instant cutoff) {
        Path stagingRoot = root.resolve("staging");
        if (!Files.isDirectory(stagingRoot)) return;
        try (Stream<Path> wsDirs = Files.list(stagingRoot)) {
            wsDirs.filter(Files::isDirectory).forEach(ws -> {
                try (Stream<Path> taskDirs = Files.list(ws)) {
                    taskDirs.filter(Files::isDirectory).forEach(td -> {
                        try {
                            if (Files.getLastModifiedTime(td).toInstant().isBefore(cutoff)) {
                                deleteTreeQuietly(td);
                            }
                        } catch (IOException ignored) {}
                    });
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    @Override
    public Map<String, Object> reconcile(long workspaceId, List<String> referencedKeys) {
        Set<String> refSet = new HashSet<>(referencedKeys);
        List<String> missing = new ArrayList<>();
        for (String key : referencedKeys) {
            Path p = keyToPath(key);
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                missing.add(key);
            }
        }
        List<String> orphaned = new ArrayList<>();
        for (String bucket : new String[]{"raw", "cas", "parquet", "sidecar"}) {
            Path wsDir = root.resolve(bucket).resolve(String.valueOf(workspaceId));
            if (Files.isDirectory(wsDir)) {
                try (Stream<Path> walk = Files.walk(wsDir)) {
                    walk.filter(Files::isRegularFile)
                            .filter(f -> !f.getParent().getFileName().toString().startsWith("."))
                            .forEach(f -> {
                                String key = root.relativize(f).toString().replace('\\', '/');
                                if (!refSet.contains(key)) orphaned.add(key);
                            });
                } catch (IOException ignored) {}
            }
        }
        return Map.of(
                "workspace_id", workspaceId,
                "referenced_count", referencedKeys.size(),
                "missing_assets", missing,
                "orphaned_files", orphaned
        );
    }

    public static void deleteQuietly(Path p) {
        try {
            if (p != null) Files.deleteIfExists(p);
        } catch (IOException ignored) {}
    }

    public static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(LocalLakeStore::deleteQuietly);
        } catch (IOException ignored) {}
    }
}
