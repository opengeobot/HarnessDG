package io.harnessdg.common.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.repository.CasRepository;
import io.harnessdg.common.spi.DuckDbEngine;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workspace-isolated CAS pool & side-by-side Parquet backfill service.
 * Enforces single ref_count owner (active asset rows), per-(wid,sha256) write/GC mutual exclusion,
 * corruption blocking, and physical GC disabled by default in Phase 2.
 */
@Service
public class CasService {
    private final CasRepository repo;
    private final StorageService store;
    private final ObjectMapper mapper;
    private final ObjectProvider<DuckDbEngine> duckDbProvider;
    private final Path dataRoot;
    private final boolean casEnabled;
    private final int chunkSizeBytes;
    private final int gcGraceHours;
    private final boolean physicalGcEnabled;
    private final ConcurrentHashMap<String, ReentrantLock> objectLocks = new ConcurrentHashMap<>();

    public CasService(CasRepository repo, StorageService store, ObjectMapper mapper,
                      ObjectProvider<DuckDbEngine> duckDbProvider,
                      @Value("${dg.root:./data}") String dataRoot,
                      @Value("${dg.cas.enabled:true}") boolean casEnabled,
                      @Value("${dg.cas.chunk-size-bytes:8388608}") int chunkSizeBytes,
                      @Value("${dg.cas.gc-grace-hours:24}") int gcGraceHours,
                      @Value("${dg.cas.physical-gc-enabled:false}") boolean physicalGcEnabled) {
        this.repo = repo;
        this.store = store;
        this.mapper = mapper;
        this.duckDbProvider = duckDbProvider;
        this.dataRoot = Path.of(dataRoot).toAbsolutePath().normalize();
        this.casEnabled = casEnabled;
        this.chunkSizeBytes = Math.max(65536, chunkSizeBytes);
        this.gcGraceHours = Math.max(0, gcGraceHours);
        this.physicalGcEnabled = physicalGcEnabled;
    }

    private ReentrantLock lockFor(long wid, String sha) {
        return objectLocks.computeIfAbsent(wid + ":" + sha.toLowerCase(Locale.ROOT), k -> new ReentrantLock());
    }

    @Transactional
    public void registerAssetInCas(long wid, UUID assetId, String rawStorageKey, String sha256) {
        if (!casEnabled || sha256 == null || sha256.isBlank()) return;
        String sha = sha256.strip().toLowerCase(Locale.ROOT);
        ReentrantLock lock = lockFor(wid, sha);
        lock.lock();
        try {
            if (repo.isCorrupt(wid, sha)) {
                throw new ApiError(409, "ASSET_CORRUPTED", "该内容在工作区 CAS 中已标记损坏，已阻断新引用：" + sha);
            }
            Path src = store.resolveKeyPath(rawStorageKey);
            var wr = store.storeCasFromFile(wid, src, sha, chunkSizeBytes);
            String digestsJson = mapper.writeValueAsString(wr.chunkDigests());
            repo.upsertCasActive(wid, wr.sha256(), wr.bytes(), wr.storageKey(), digestsJson, wr.chunkSizeBytes());
            repo.linkAssetToCas(assetId, wid, wr.sha256());
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception ex) {
            throw new ApiError(503, "CAS_REGISTER_FAILED", "登记 CAS 对象失败：" + ex.getMessage());
        } finally {
            lock.unlock();
        }
    }

    public void assertNotCorrupt(long wid, String sha256) {
        if (sha256 != null && !sha256.isBlank() && repo.isCorrupt(wid, sha256.strip().toLowerCase(Locale.ROOT))) {
            throw new ApiError(409, "ASSET_CORRUPTED", "原件在 CAS 中已被标记损坏，已阻断读取/发布/派生");
        }
    }

    public Path resolveForRead(long wid, String storageKey, String sha256, String rangeHeader) {
        String sha = sha256 == null ? "" : sha256.strip().toLowerCase(Locale.ROOT);
        assertNotCorrupt(wid, sha);
        var casRows = repo.findCasObject(wid, sha);
        String effectiveKey = storageKey;
        List<String> chunkDigests = List.of();
        int csize = chunkSizeBytes;
        if (!casRows.isEmpty()) {
            var c = casRows.get(0);
            if (Boolean.TRUE.equals(c.get("corrupt"))) {
                throw new ApiError(409, "ASSET_CORRUPTED", "原件在 CAS 中已被标记损坏，已阻断读取");
            }
            String casKey = Objects.toString(c.get("storage_key"), "");
            if (!casKey.isBlank() && Files.isRegularFile(store.resolveKeyPath(casKey))) {
                effectiveKey = casKey;
            }
            csize = c.get("chunk_size_bytes") instanceof Number n ? n.intValue() : chunkSizeBytes;
            try {
                chunkDigests = mapper.readValue(Objects.toString(c.get("chunk_digests_json"), "[]"), new TypeReference<>() {});
            } catch (Exception ignored) {}
        }
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && !chunkDigests.isEmpty()) {
            long[] se = parseRange(rangeHeader);
            if (se != null) {
                return store.resolveForRange(effectiveKey, sha, se[0], se[1], chunkDigests, csize);
            }
        }
        if (!chunkDigests.isEmpty()) {
            return store.resolveForRange(effectiveKey, sha, 0, Long.MAX_VALUE / 2, chunkDigests, csize);
        }
        return store.resolveVerified(effectiveKey, sha);
    }

    public Map<String, Object> materializeParquetForAsset(long wid, UUID assetId, String storageKey,
                                                          String sha256, String kind, long expectedRows) {
        DuckDbEngine duck = duckDbProvider.getIfAvailable();
        if (duck == null || !Set.of("csv", "json", "jsonl", "parquet").contains(kind)) {
            return Map.of("skipped", true);
        }
        Path tmpUtf8 = null;
        try {
            Path src = store.resolveKeyPath(storageKey);
            if (!Files.isRegularFile(src)) {
                throw new ApiError(409, "ASSET_CORRUPTED", "源原件缺失，无法物化 Parquet：" + storageKey);
            }
            Path inputForDuck = src;
            String encoding = "utf-8";
            if ("csv".equals(kind)) {
                byte[] probe;
                try (var in = Files.newInputStream(src)) {
                    probe = in.readNBytes(1024 * 1024);
                }
                if (!isStrictUtf8(probe)) {
                    encoding = "gb18030";
                    tmpUtf8 = Files.createTempFile(dataRoot.resolve("tmp"), "gbk2utf8-", ".csv");
                    String decoded = TextDecoding.decodeUtf8OrGb18030(Files.readAllBytes(src), Integer.MAX_VALUE);
                    Files.writeString(tmpUtf8, decoded, StandardCharsets.UTF_8);
                    inputForDuck = tmpUtf8;
                }
            }
            String relParquetKey = "parquet/" + wid + "/" + assetId + ".parquet";
            Path outParquet = dataRoot.resolve(relParquetKey);
            var res = duck.convertStructuredToParquet(inputForDuck, outParquet,
                    DuckDbEngine.ParquetConvertOptions.safeDefaults(kind, encoding));
            if (expectedRows > 0 && res.rowCount() != expectedRows) {
                Files.deleteIfExists(outParquet);
                throw new IllegalStateException("Parquet 行数不一致：预期 " + expectedRows + "，实际 " + res.rowCount());
            }
            String pqSha = store.computeSha256(outParquet);
            Map<String, Object> stats = duck.statsParquet(List.of(outParquet));
            String statsJson = mapper.writeValueAsString(stats);
            repo.upsertMaterializedRowSet(wid, assetId, sha256, encoding, relParquetKey, pqSha,
                    res.parquetBytes(), res.rowCount(), statsJson, "READY", "");
            repo.markAssetParquetDual(assetId, relParquetKey, statsJson);
            return Map.of("parquet_key", relParquetKey, "row_count", res.rowCount(),
                    "parquet_bytes", res.parquetBytes(), "encoding", encoding, "compression", res.compression());
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            repo.upsertMaterializedRowSet(wid, assetId, sha256, "utf-8", "", "", 0L, 0L, "{}", "FAILED", msg);
            return Map.of("error", msg);
        } finally {
            LocalLakeStore.deleteQuietly(tmpUtf8);
        }
    }

    public Map<String, Object> backfillWorkspace(long wid, boolean includeParquet) {
        var assets = repo.listWorkspaceAssetsForBackfill(wid);
        int casRegistered = 0, casDeduped = 0, pqOk = 0, pqFailed = 0, failed = 0;
        List<Map<String, Object>> errors = new ArrayList<>();

        for (var a : assets) {
            UUID aid = (UUID) a.get("id");
            String key = Objects.toString(a.get("storage_key"), "");
            String sha = Objects.toString(a.get("sha256"), "").strip().toLowerCase(Locale.ROOT);
            long bytes = a.get("bytes") instanceof Number n ? n.longValue() : 0L;
            String kind = Objects.toString(a.get("kind"), "binary").toLowerCase(Locale.ROOT);
            long rowCount = a.get("row_count") instanceof Number n ? n.longValue() : 0L;
            String srcKind = key.startsWith("legacy/") ? "V1_LEGACY" : "V2_RAW";
            try {
                boolean alreadyLinked = a.get("cas_sha256") != null;
                Path src = store.resolveKeyPath(key);
                var wr = store.storeCasFromFile(wid, src, sha, chunkSizeBytes);
                String digestsJson = mapper.writeValueAsString(wr.chunkDigests());
                ReentrantLock lock = lockFor(wid, sha);
                lock.lock();
                try {
                    repo.upsertCasActive(wid, wr.sha256(), wr.bytes(), wr.storageKey(), digestsJson, wr.chunkSizeBytes());
                    repo.linkAssetToCas(aid, wid, wr.sha256());
                } finally {
                    lock.unlock();
                }
                if (wr.deduplicated() || alreadyLinked) casDeduped++; else casRegistered++;

                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("cas_key", wr.storageKey());
                rec.put("deduplicated", wr.deduplicated());
                if (includeParquet && Set.of("csv", "json", "jsonl", "parquet").contains(kind) && rowCount > 0) {
                    var pqRes = materializeParquetForAsset(wid, aid, wr.storageKey(), wr.sha256(), kind, rowCount);
                    rec.put("parquet", pqRes);
                    if (pqRes.containsKey("error")) pqFailed++; else pqOk++;
                }
                repo.upsertMigrationLedger(wid, aid, srcKind, key, wr.storageKey(), wr.sha256(), bytes,
                        "VERIFIED", mapper.writeValueAsString(rec), "");
            } catch (Exception ex) {
                failed++;
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                errors.add(Map.of("asset_id", aid.toString(), "storage_key", key, "error", msg));
                repo.upsertMigrationLedger(wid, aid, srcKind, key, "", sha, bytes, "FAILED", "{}", msg);
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("workspace_id", wid);
        summary.put("total_assets", assets.size());
        summary.put("cas_registered", casRegistered);
        summary.put("cas_deduplicated", casDeduped);
        summary.put("parquet_materialized", pqOk);
        summary.put("parquet_failed", pqFailed);
        summary.put("failed", failed);
        summary.put("distinct_cas_objects", repo.countDistinctCasObjects(wid));
        summary.put("logical_asset_bytes", repo.sumAssetBytes(wid));
        summary.put("physical_cas_bytes", repo.sumCasBytes(wid));
        summary.put("errors", errors);
        return summary;
    }

    public Map<String, Object> dryRunGc(long wid) {
        var candidates = repo.listUnreferencedForDryRun(wid, gcGraceHours);
        long reclaimable = 0L;
        for (var c : candidates) {
            reclaimable += c.get("bytes") instanceof Number n ? n.longValue() : 0L;
        }
        return Map.of(
                "workspace_id", wid,
                "dry_run", true,
                "physical_gc_enabled", physicalGcEnabled,
                "grace_hours", gcGraceHours,
                "candidate_count", candidates.size(),
                "reclaimable_bytes", reclaimable,
                "candidates", candidates
        );
    }

    @Transactional
    public void setCorrupt(long wid, String sha256, boolean corrupt) {
        repo.setCorrupt(wid, sha256.strip().toLowerCase(Locale.ROOT), corrupt);
    }

    public List<Map<String, Object>> listLedger(long wid, int limit) {
        return repo.listMigrationLedger(wid, limit);
    }

    public List<String> listAllReferencedKeys(long wid) {
        return repo.listAllReferencedKeys(wid);
    }

    private static long[] parseRange(String header) {
        try {
            String spec = header.substring("bytes=".length()).split(",")[0].strip();
            String[] parts = spec.split("-", -1);
            if (parts.length != 2) return null;
            if (parts[0].isEmpty()) return null;
            long start = Long.parseLong(parts[0]);
            long end = parts[1].isEmpty() ? Long.MAX_VALUE / 2 : Long.parseLong(parts[1]);
            return new long[]{start, end};
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isStrictUtf8(byte[] data) {
        try {
            var dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            dec.decode(java.nio.ByteBuffer.wrap(data));
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
