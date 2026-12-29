package io.harnessdg.ai.spi;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface AiGovernanceProvider {
    String key();

    String displayName();

    String description();

    Set<String> supportedJobTypes();

    Map<String, Object> configSchema();

    GovernanceResult execute(GovernanceContext ctx);

    record SourceSlice(
            long datasetId,
            String slug,
            String title,
            long revisionId,
            int versionNumber,
            List<Map<String, Object>> rows
    ) {}

    record GovernanceContext(
            UUID jobId,
            String jobCode,
            String jobType,
            String name,
            String masterDomain,
            String entityKeyField,
            Map<String, Object> pipelineSpec,
            List<SourceSlice> sources,
            String aiPrompt,
            Map<String, Object> skillSpec,
            Map<String, Object> masterModelSpec
    ) {}

    record GovernanceResult(
            boolean externalPending,
            String filename,
            byte[] csvBytes,
            String reportMarkdown,
            Map<String, Object> summary,
            List<Map<String, Object>> traceSteps
    ) {}
}
