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

    record SourceAsset(
            UUID assetId,
            String subset,
            String split,
            String path,
            String modality,
            String kind,
            String sampleId,
            String storageKey,
            String sha256,
            long bytes,
            int rowCount,
            Map<String, Object> metadata
    ) {}

    record CuratedAssetRef(
            UUID assetId,
            String subset,
            String split,
            String path,
            String modality,
            String sampleId
    ) {}

    record SourceSlice(
            long datasetId,
            String slug,
            String title,
            long revisionId,
            int versionNumber,
            List<Map<String, Object>> rows,
            List<SourceAsset> assets,
            Map<String, String> fieldMappings
    ) {
        public SourceSlice(long datasetId, String slug, String title, long revisionId, int versionNumber,
                           List<Map<String, Object>> rows) {
            this(datasetId, slug, title, revisionId, versionNumber, rows, List.of(), Map.of());
        }

        public SourceSlice(long datasetId, String slug, String title, long revisionId, int versionNumber,
                           List<Map<String, Object>> rows, List<SourceAsset> assets) {
            this(datasetId, slug, title, revisionId, versionNumber, rows, assets, Map.of());
        }
    }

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
            Map<String, Object> masterModelSpec,
            long workspaceId,
            List<Map<String, Object>> etlSteps,
            String outputFormat,
            Map<String, Object> targetSchemaSpec
    ) {
        public GovernanceContext(UUID jobId, String jobCode, String jobType, String name,
                                 String masterDomain, String entityKeyField,
                                 Map<String, Object> pipelineSpec, List<SourceSlice> sources,
                                 String aiPrompt, Map<String, Object> skillSpec,
                                 Map<String, Object> masterModelSpec) {
            this(jobId, jobCode, jobType, name, masterDomain, entityKeyField,
                    pipelineSpec, sources, aiPrompt, skillSpec, masterModelSpec,
                    0L, List.of(), "csv", Map.of());
        }
    }

    record GovernanceResult(
            boolean externalPending,
            String filename,
            byte[] csvBytes,
            String reportMarkdown,
            Map<String, Object> summary,
            List<Map<String, Object>> traceSteps,
            String outputFormat,
            Double qualityScore,
            Map<String, Object> qualityReport,
            List<CuratedAssetRef> curatedAssets
    ) {
        public GovernanceResult(boolean externalPending, String filename, byte[] csvBytes,
                                String reportMarkdown, Map<String, Object> summary,
                                List<Map<String, Object>> traceSteps) {
            this(externalPending, filename, csvBytes, reportMarkdown, summary, traceSteps,
                    "csv", null, Map.of(), List.of());
        }
    }
}
