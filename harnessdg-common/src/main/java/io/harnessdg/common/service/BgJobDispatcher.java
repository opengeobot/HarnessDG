package io.harnessdg.common.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.repository.BgJobRepository;
import io.harnessdg.common.spi.BgJobHandler;
import jakarta.annotation.PreDestroy;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Lightweight PostgreSQL-backed dispatcher with lease fencing tokens (lease_epoch)
 * and automatic crash/timeout recovery.
 */
@Component
public class BgJobDispatcher {
    private static final Logger log = LoggerFactory.getLogger(BgJobDispatcher.class);

    private final BgJobRepository repo;
    private final ObjectMapper mapper;
    private final Map<String, BgJobHandler> handlers = new ConcurrentHashMap<>();
    private final ExecutorService workers;
    private final ScheduledExecutorService heartbeatExec = Executors.newSingleThreadScheduledExecutor();
    private final String nodeId;
    private final int leaseSeconds;
    private final boolean enabled;

    public BgJobDispatcher(BgJobRepository repo, ObjectMapper mapper,
                           List<BgJobHandler> handlerList,
                           @Value("${dg.queue.enabled:true}") boolean enabled,
                           @Value("${dg.queue.workers:4}") int workerCount,
                           @Value("${dg.queue.lease-seconds:90}") int leaseSeconds) {
        this.repo = repo;
        this.mapper = mapper;
        this.enabled = enabled;
        this.leaseSeconds = Math.max(30, leaseSeconds);
        this.nodeId = "hdg-" + ManagementFactory.getRuntimeMXBean().getName() + "-" + UUID.randomUUID().toString().substring(0, 6);
        this.workers = Executors.newFixedThreadPool(Math.max(1, workerCount));
        for (BgJobHandler h : handlerList) {
            handlers.put(h.jobType(), h);
        }
    }

    @Scheduled(fixedDelayString = "${dg.queue.poll-ms:2000}", initialDelay = 5000)
    public void pollAndDispatch() {
        if (!enabled || handlers.isEmpty()) return;
        for (String jobType : handlers.keySet()) {
            try {
                var claimed = repo.claimNext(jobType, nodeId, leaseSeconds);
                claimed.ifPresent(row -> workers.submit(() -> runClaimed(handlers.get(jobType), row)));
            } catch (Exception ex) {
                log.debug("bg_job poll skipped for {}: {}", jobType, ex.getMessage());
            }
        }
    }

    @Scheduled(fixedDelayString = "${dg.queue.reclaim-ms:30000}", initialDelay = 10000)
    public void reclaimExpired() {
        if (!enabled) return;
        try {
            int reclaimed = repo.reclaimExpiredLeases();
            if (reclaimed > 0) {
                log.warn("Reclaimed {} expired bg_job lease(s)", reclaimed);
            }
        } catch (Exception ex) {
            log.debug("bg_job reclaim skipped: {}", ex.getMessage());
        }
    }

    void runClaimed(BgJobHandler handler, Map<String, Object> row) {
        UUID jobId = (UUID) row.get("id");
        long leaseEpoch = ((Number) row.get("lease_epoch")).longValue();
        long wid = ((Number) row.get("workspace_id")).longValue();
        Long did = row.get("dataset_id") instanceof Number n ? n.longValue() : null;
        Long rid = row.get("revision_id") instanceof Number n ? n.longValue() : null;
        String refType = Objects.toString(row.get("business_ref_type"), "");
        String refId = Objects.toString(row.get("business_ref_id"), "");
        Long actorUid = row.get("actor_user_id") instanceof Number n ? n.longValue() : null;
        Long actorTid = row.get("actor_token_id") instanceof Number n ? n.longValue() : null;
        String actorLabel = Objects.toString(row.get("actor_label"), "");

        Map<String, Object> payload = Map.of();
        try {
            payload = mapper.readValue(Objects.toString(row.get("payload_json"), "{}"), new TypeReference<>() {});
        } catch (Exception ignored) {}

        ScheduledFuture<?> hb = heartbeatExec.scheduleAtFixedRate(() -> {
            try {
                repo.heartbeat(jobId, leaseEpoch, leaseSeconds, null);
            } catch (Exception ex) {
                log.debug("Heartbeat failed for job {}: {}", jobId, ex.getMessage());
            }
        }, 20, 20, TimeUnit.SECONDS);

        BgJobHandler.ProgressReporter reporter = new BgJobHandler.ProgressReporter() {
            @Override
            public void report(Map<String, Object> progress) {
                try {
                    repo.heartbeat(jobId, leaseEpoch, leaseSeconds, mapper.writeValueAsString(progress));
                } catch (Exception ignored) {}
            }

            @Override
            public boolean isCancelRequested() {
                return repo.isCancelRequested(jobId, leaseEpoch);
            }
        };

        try {
            var ctx = new BgJobHandler.JobContext(jobId, wid, did, rid, refType, refId,
                    payload, leaseEpoch, actorUid, actorTid, actorLabel, reporter);
            Map<String, Object> result = handler.execute(ctx);
            if (reporter.isCancelRequested()) {
                repo.markCancelled(jobId, leaseEpoch);
            } else {
                String resJson = mapper.writeValueAsString(result == null ? Map.of() : result);
                int updated = repo.markSucceeded(jobId, leaseEpoch, resJson);
                if (updated == 0) {
                    log.warn("Stale bg_job completion fenced out for job={} epoch={}", jobId, leaseEpoch);
                }
            }
        } catch (Exception ex) {
            if (reporter.isCancelRequested()) {
                repo.markCancelled(jobId, leaseEpoch);
            } else {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                repo.markFailed(jobId, leaseEpoch, ex.getClass().getSimpleName(), msg, false);
            }
        } finally {
            hb.cancel(false);
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatExec.shutdownNow();
        workers.shutdownNow();
    }
}
