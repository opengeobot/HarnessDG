package io.harnessdg.common.service;

import java.io.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

public interface StorageService {
    record StoredObject(UUID assetId, String storageKey, String sha256, long bytes) {}
    record CasWriteResult(String storageKey, String sha256, long bytes, List<String> chunkDigests, int chunkSizeBytes, boolean deduplicated) {}
    record PackMemberSpec(long id, int memberIndex, String subset, String split, String path, long bytes, String sha256, String modality, String sampleId) {}
    record UnpackedMember(long memberId, StoredObject stored) {}
    record PackFailure(UUID objectId, String path, String code, String message) {}

    void checkBudget(long requiredBytes);
    void writePart(long workspaceId, UUID taskId, UUID objectId, int partNum, InputStream in, long expectedLength, String expectedSha256);
    StoredObject assembleFile(long workspaceId, UUID taskId, UUID objectId, int partCount, long totalBytes, String expectedSha256);
    List<UnpackedMember> unpackAndVerifyPack(long workspaceId, UUID taskId, UUID objectId, int partCount, long totalBytes, String expectedPackSha256, List<PackMemberSpec> declaredMembers);
    StoredObject storeDirect(long workspaceId, InputStream in, long expectedBytes);
    CasWriteResult storeCasFromFile(long workspaceId, Path sourceFile, String expectedSha256, int chunkSizeBytes);
    Path resolveVerified(String storageKey, String expectedSha256);
    Path resolveForRange(String storageKey, String expectedSha256, long rangeStart, long rangeEnd, List<String> chunkDigests, int chunkSizeBytes);
    Path resolveKeyPath(String storageKey);
    String computeSha256(Path file) throws IOException;
    void cleanupTaskStaging(long workspaceId, UUID taskId);
    void cleanupExpiredStaging(Instant cutoff);
    Map<String, Object> reconcile(long workspaceId, List<String> referencedKeys);
}
