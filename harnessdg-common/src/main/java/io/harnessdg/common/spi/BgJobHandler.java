package io.harnessdg.common.spi;

import java.util.Map;
import java.util.UUID;

/**
 * Handler SPI for persistent PostgreSQL-backed background jobs (bg_job).
 * Implementations execute long-running work outside DB transactions and commit
 * final state using the fencing leaseEpoch check.
 */
public interface BgJobHandler {
    String jobType();

    record JobContext(
            UUID jobId,
            long workspaceId,
            Long datasetId,
            Long revisionId,
            String businessRefType,
            String businessRefId,
            Map<String, Object> payload,
            long leaseEpoch,
            Long actorUserId,
            Long actorTokenId,
            String actorLabel,
            ProgressReporter reporter
    ) {}

    interface ProgressReporter {
        void report(Map<String, Object> progress);
        boolean isCancelRequested();
    }

    Map<String, Object> execute(JobContext ctx) throws Exception;
}
