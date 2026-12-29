package io.harnessdg.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.etl.EtlOperatorCatalog;
import io.harnessdg.ai.etl.EtlPipelinePlanner;
import io.harnessdg.ai.etl.EtlStepExecutor;
import io.harnessdg.ai.spi.AiGovernanceProvider.SourceAsset;
import io.harnessdg.common.service.LlmService;
import io.harnessdg.dictionary.service.DictionaryService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MultimodalEtlTest {

    private EtlStepExecutor newExecutor() {
        LlmService unconfiguredLlm = new LlmService("", "", "deepseek", 30, new ObjectMapper());
        return new EtlStepExecutor(mock(DictionaryService.class), unconfiguredLlm);
    }

    @Test
    void operatorCatalogAndRecipesAreValid() {
        assertEquals(14, EtlOperatorCatalog.operators().size());
        assertEquals(6, EtlOperatorCatalog.recipes().size());
        for (var rec : EtlOperatorCatalog.recipes()) {
            var sanitized = EtlOperatorCatalog.sanitizeSteps(rec.steps());
            assertFalse(sanitized.isEmpty(), "recipe should have valid steps: " + rec.key());
        }
        var filtered = EtlOperatorCatalog.sanitizeSteps(List.of(
                Map.of("op", "nonexistent_op", "title", "bad"),
                Map.of("op", "clean_text", "title", "ok")
        ));
        assertEquals(1, filtered.size());
        assertEquals("clean_text", filtered.get(0).get("op"));
    }

    @Test
    void tabularPiiMaskCleanDeduplicateAndFillImproveQuality() {
        var exec = newExecutor();
        List<Map<String, Object>> rows = List.of(
                new LinkedHashMap<>(Map.of("_modality", "tabular", "participant_id", "  p001 ", "phone", "13812345678", "email", "alice@example.com", "note", "N/A", "age", "32")),
                new LinkedHashMap<>(Map.of("_modality", "tabular", "participant_id", "p001", "phone", "13812345678", "email", "alice@example.com", "note", "N/A", "age", "32")),
                new LinkedHashMap<>(Map.of("_modality", "tabular", "participant_id", " ", "phone", "", "email", "", "note", "", "age", "")),
                new LinkedHashMap<>(Map.of("_modality", "tabular", "participant_id", "p002", "phone", "13987654321", "email", "bob@test.org", "note", "ok", "age", ""))
        );
        List<Map<String, Object>> steps = List.of(
                EtlOperatorCatalog.step("s1", "rename_align", "列名对齐", Map.of("mappings", Map.of("participant_id", "subject_id"))),
                EtlOperatorCatalog.step("s2", "clean_text", "空白清洗", Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)),
                EtlOperatorCatalog.step("s3", "filter_rows", "过滤空行", Map.of("drop_empty_rows", true)),
                EtlOperatorCatalog.step("s4", "pii_mask", "脱敏", Map.of("mask_phone", true, "mask_email", true, "mask_id_card", true)),
                EtlOperatorCatalog.step("s5", "fill_missing", "填充缺失", Map.of("strategy", "mode")),
                EtlOperatorCatalog.step("s6", "deduplicate", "去重", Map.of("keys", List.of("subject_id"), "keep", "first"))
        );
        var res = exec.execute(1L, rows, List.of(), steps, Map.of(), true);
        assertEquals(2, res.records().size());
        double before = ((Number) res.beforeQuality().get("overall_score")).doubleValue();
        double after = ((Number) res.afterQuality().get("overall_score")).doubleValue();
        assertTrue(after > before, "expected quality score improvement: " + before + " -> " + after);
        String phone = String.valueOf(res.records().get(0).get("phone"));
        assertTrue(phone.contains("****") && !phone.contains("1234"), "phone should be masked: " + phone);
        assertEquals("p001", res.records().get(0).get("subject_id"));
        assertFalse(res.rejectedSamples().isEmpty());
    }

    @Test
    void multimodalTextImageAudioVideoAndMdmOperatorsWork() {
        var exec = newExecutor();
        UUID imgGood1 = UUID.randomUUID();
        UUID imgGoodDup = UUID.randomUUID();
        UUID imgBad = UUID.randomUUID();
        UUID audGood = UUID.randomUUID();
        UUID txtId = UUID.randomUUID();

        List<SourceAsset> assets = List.of(
                new SourceAsset(imgGood1, "default", "train", "a.png", "image", "image", "S1", "k1", "sha-img-1", 1000, 0, Map.of("width", 512, "height", 512, "format", "png")),
                new SourceAsset(imgGoodDup, "default", "train", "a_copy.png", "image", "image", "S2", "k2", "sha-img-1", 1000, 0, Map.of("width", 512, "height", 512, "format", "png")),
                new SourceAsset(imgBad, "default", "train", "tiny.png", "image", "image", "S3", "k3", "sha-img-2", 100, 0, Map.of("width", 32, "height", 32, "format", "png")),
                new SourceAsset(audGood, "default", "train", "s1.wav", "audio", "audio", "S1", "k4", "sha-aud-1", 5000, 0, Map.of("duration_sec", 2.5, "sample_rate", 16000, "format", "wav")),
                new SourceAsset(txtId, "default", "train", "note.txt", "text", "text", "S1", "k5", "sha-txt-1", 200, 0, Map.of())
        );
        List<Map<String, Object>> records = List.of(
                new LinkedHashMap<>(Map.of("_modality", "image", "_asset_id", imgGood1.toString(), "_source_path", "a.png", "sample_id", "S1", "sha256", "sha-img-1", "width", 512, "height", 512, "format", "png", "aspect_ratio", 1.0, "is_corrupted", false)),
                new LinkedHashMap<>(Map.of("_modality", "image", "_asset_id", imgGoodDup.toString(), "_source_path", "a_copy.png", "sample_id", "S2", "sha256", "sha-img-1", "width", 512, "height", 512, "format", "png", "aspect_ratio", 1.0, "is_corrupted", false)),
                new LinkedHashMap<>(Map.of("_modality", "image", "_asset_id", imgBad.toString(), "_source_path", "tiny.png", "sample_id", "S3", "sha256", "sha-img-2", "width", 32, "height", 32, "format", "png", "aspect_ratio", 1.0, "is_corrupted", false)),
                new LinkedHashMap<>(Map.of("_modality", "audio", "_asset_id", audGood.toString(), "_source_path", "s1.wav", "sample_id", "S1", "sha256", "sha-aud-1", "duration_sec", 2.5, "sample_rate", 16000, "format", "wav")),
                new LinkedHashMap<>(Map.of("_modality", "text", "_asset_id", txtId.toString(), "_source_path", "note.txt", "sample_id", "S1", "sha256", "sha-txt-1", "content", "<p>受试者临床观测实验记录非常完整且包含多模态图像样本特征。</p>")),
                new LinkedHashMap<>(Map.of("_modality", "tabular", "sample_id", "S1", "cohort", "C1"))
        );
        List<Map<String, Object>> steps = List.of(
                EtlOperatorCatalog.step("s1", "image_quality_filter", "图像质检", Map.of("min_width", 128, "min_height", 128, "drop_corrupted", true)),
                EtlOperatorCatalog.step("s2", "audio_video_filter", "音频质检", Map.of("min_duration_sec", 0.5, "min_sample_rate", 8000)),
                EtlOperatorCatalog.step("s3", "text_chunk_clean", "文本切块", Map.of("source_field", "content", "chunk_size", 500, "min_length", 10, "strip_html", true)),
                EtlOperatorCatalog.step("s4", "deduplicate", "去重", Map.of("keys", List.of(), "keep", "first")),
                EtlOperatorCatalog.step("s5", "multimodal_align", "多模态对齐", Map.of("join_key", "sample_id", "fallback_by_stem", true, "keep_unmatched", true)),
                EtlOperatorCatalog.step("s6", "llm_extract_tag", "AI 打标", Map.of("source_field", "content", "target_tag_field", "ai_tags"))
        );
        var res = exec.execute(1L, records, assets, steps, Map.of(), true);
        // tiny.png & duplicate a_copy.png removed; 4 surviving records (1 img, 1 audio, 1 text, 1 tabular)
        assertEquals(4, res.records().size());
        assertEquals(3, res.curatedAssets().size());
        assertTrue(res.curatedAssets().stream().noneMatch(a -> a.assetId().equals(imgBad)));
        assertTrue(res.curatedAssets().stream().anyMatch(a -> a.assetId().equals(imgGood1)));
    }

    @Test
    void unknownDurationAudioIsRejectedAndNotCountedAsValid() {
        var exec = newExecutor();
        UUID audUnknown = UUID.randomUUID();
        List<SourceAsset> assets = List.of(
                new SourceAsset(audUnknown, "default", "train", "unknown_audio", "audio", "audio", "S1", "k1", "sha-u1", 1000, 0, Map.of())
        );
        List<Map<String, Object>> records = List.of(
                new LinkedHashMap<>(Map.of("_modality", "audio", "_asset_id", audUnknown.toString(), "_source_path", "unknown_audio",
                        "sample_id", "S1", "sha256", "sha-u1", "duration_sec", 0.0, "sample_rate", 0, "format", ""))
        );
        var res = exec.execute(1L, records, assets,
                List.of(EtlOperatorCatalog.step("s1", "audio_video_filter", "音频质检", Map.of("min_duration_sec", 0.5, "min_sample_rate", 8000))),
                Map.of(), true);
        assertEquals(0.0, ((Number) res.beforeQuality().get("multimodal_validity")).doubleValue(),
                "zero/unknown duration audio must not count as valid media");
        assertEquals(0, res.records().size(), "zero/unknown duration audio must be rejected when min_duration_sec > 0");
    }

    @Test
    void fieldMappingsAndCuratedAssetSlugNamespacingWork() {
        var repo = mock(io.harnessdg.ai.repository.AiGovernanceRepository.class);
        var store = mock(io.harnessdg.common.service.StorageService.class);
        var worker = mock(io.harnessdg.common.service.WorkerRunner.class);
        var mapper = new ObjectMapper();
        var extractor = new io.harnessdg.ai.etl.MultimodalExtractor(repo, store, worker, mapper);

        UUID a1 = UUID.randomUUID();
        UUID a2 = UUID.randomUUID();
        when(repo.listRevisionAssets(1L)).thenReturn(List.of(Map.ofEntries(
                Map.entry("asset_id", a1), Map.entry("subset", "default"), Map.entry("split", "train"),
                Map.entry("path", "scan.png"), Map.entry("kind", "image"), Map.entry("sample_id", "S1"),
                Map.entry("storage_key", "k1"), Map.entry("sha256", "sha1"), Map.entry("bytes", 100L),
                Map.entry("row_count", 0), Map.entry("metadata", "{\"width\":256,\"height\":256,\"format\":\"png\"}")
        )));
        when(repo.listRevisionAssets(2L)).thenReturn(List.of(Map.ofEntries(
                Map.entry("asset_id", a2), Map.entry("subset", "default"), Map.entry("split", "train"),
                Map.entry("path", "scan.png"), Map.entry("kind", "image"), Map.entry("sample_id", "S2"),
                Map.entry("storage_key", "k2"), Map.entry("sha256", "sha2"), Map.entry("bytes", 100L),
                Map.entry("row_count", 0), Map.entry("metadata", "{\"width\":256,\"height\":256,\"format\":\"png\"}")
        )));
        when(repo.listRevisionRows(1L, 20000)).thenReturn(List.of("{\"patient_id\":\"P001\",\"val\":10}"));
        when(repo.listRevisionRows(2L, 20000)).thenReturn(List.of("{\"sub_id\":\"P002\",\"val\":20}"));

        var extracted = extractor.extract(List.of(
                new io.harnessdg.ai.etl.MultimodalExtractor.SourceRef(10L, 1L, "team/src-a", "A", 1, Map.of("patient_id", "subject_id")),
                new io.harnessdg.ai.etl.MultimodalExtractor.SourceRef(20L, 2L, "team/src-b", "B", 1, Map.of("sub_id", "subject_id"))
        ), false);

        assertTrue(extracted.records().stream().anyMatch(r -> "P001".equals(r.get("subject_id"))));
        assertTrue(extracted.records().stream().anyMatch(r -> "P002".equals(r.get("subject_id"))));

        var exec = newExecutor();
        var res = exec.execute(1L, extracted.records(), extracted.allAssets(), List.of(), Map.of(), false);
        assertEquals(2, res.curatedAssets().size());
        long distinctPaths = res.curatedAssets().stream().map(io.harnessdg.ai.spi.AiGovernanceProvider.CuratedAssetRef::path).distinct().count();
        assertEquals(2, distinctPaths, "identical relative paths from different datasets must not collide");
    }

    @Test
    void llmAiAgentRequestsSufficientMaxTokensAndAppliesPlan() {
        var llm = mock(LlmService.class);
        when(llm.isConfigured()).thenReturn(true);
        when(llm.chat(anyString(), anyString(), anyDouble(), intThat(mt -> mt >= 2000)))
                .thenReturn(new LlmService.LlmReply(
                        "{\"plan_summary\":\"测试融合\",\"column_mappings\":{\"patient_id\":\"subject_id\"},\"trim_whitespace\":true,\"drop_empty_rows\":true,\"normalize_key_case\":\"upper\",\"conflict_strategy\":\"latest_non_null\",\"quality_notes\":\"ok\"}",
                        "deepseek-test", 120L));
        var provider = new io.harnessdg.ai.provider.LlmAiAgentProvider(llm, new ObjectMapper());
        var src = new io.harnessdg.ai.spi.AiGovernanceProvider.SourceSlice(
                1L, "ds/a", "A", 1L, 1, List.of(Map.of("patient_id", " s01 ", "age", "30")));
        var ctx = new io.harnessdg.ai.spi.AiGovernanceProvider.GovernanceContext(
                UUID.randomUUID(), "G-LLM1", "MASTER_DATA", "LLM测试", "subject", "subject_id",
                Map.of(), List.of(src), "融合", Map.of(), Map.of());
        var res = provider.execute(ctx);
        assertEquals(true, res.summary().get("llm_used"));
        assertEquals("deepseek-test", res.summary().get("model"));
        assertEquals(1, ((Number) res.summary().get("output_rows")).intValue());
        verify(llm).chat(anyString(), contains("不要输出同名恒等映射"), anyDouble(), intThat(mt -> mt >= 2000));
    }

    @Test
    void stratifiedSamplingIncludesEveryPresentModalityWithinLimit() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            rows.add(new LinkedHashMap<>(Map.of("_modality", "image", "sample_id", "img_" + i)));
        }
        for (int i = 0; i < 3; i++) {
            rows.add(new LinkedHashMap<>(Map.of("_modality", "text", "sample_id", "txt_" + i, "content", "患者姓名：陈洪梅")));
        }
        for (int i = 0; i < 5; i++) {
            rows.add(new LinkedHashMap<>(Map.of("_modality", "tabular", "sample_id", "tab_" + i)));
        }
        var sampled = EtlStepExecutor.stratifiedSamples(rows, 15);
        assertEquals(15, sampled.size());
        Set<String> mods = new HashSet<>();
        for (var r : sampled) mods.add(String.valueOf(r.get("_modality")));
        assertEquals(Set.of("image", "text", "tabular"), mods);
    }

    @Test
    void plannerFallbackGeneratesValidStepsAndMdmMergeWorks() {
        var planner = new EtlPipelinePlanner(new LlmService("", "", "deepseek", 30, new ObjectMapper()), new ObjectMapper());
        Map<String, Object> inspection = Map.of(
                "modalities", List.of("tabular", "image"),
                "detected_pii_fields", List.of("phone")
        );
        var plan = planner.plan(inspection, "脱敏并构建主数据", "MASTER_DATA", "", List.of(),
                Map.of("entity_key_field", "subject_id"), Map.of());
        assertFalse(plan.llmUsed());
        assertTrue(plan.etlSteps().stream().anyMatch(s -> "pii_mask".equals(s.get("op"))));
        assertTrue(plan.etlSteps().stream().anyMatch(s -> "image_quality_filter".equals(s.get("op"))));
        assertTrue(plan.etlSteps().stream().anyMatch(s -> "mdm_entity_merge".equals(s.get("op"))));

        var exec = newExecutor();
        var merged = exec.execute(1L, List.of(
                new LinkedHashMap<>(Map.of("_modality", "tabular", "_source_dataset", "ds1", "_source_version", "v1", "patient_id", " sub-1 ", "age", "30")),
                new LinkedHashMap<>(Map.of("_modality", "tabular", "_source_dataset", "ds2", "_source_version", "v1", "subject_id", "SUB-1", "sex", "F"))
        ), List.of(), List.of(
                EtlOperatorCatalog.step("s1", "mdm_entity_merge", "MDM融合", Map.of("entity_key_field", "subject_id", "conflict_strategy", "latest_non_null", "normalize_case", "upper"))
        ), Map.of("model_code", "subject_master", "version", 1, "entity_key_field", "subject_id",
                "attributes", List.of(Map.of("name", "subject_id", "required", true, "aliases", List.of("patient_id")))), true);
        assertEquals(1, merged.records().size());
        assertEquals("SUB-1", merged.records().get(0).get("subject_id"));
        assertEquals("30", merged.records().get(0).get("age"));
        assertEquals("F", merged.records().get(0).get("sex"));
    }

    @Test
    void multimodalJsonlHasUniformKeysFitsRowByteLimitAndPassesWorker() throws Exception {
        var mapper = new ObjectMapper();
        var exec = newExecutor();
        var extractor = mock(io.harnessdg.ai.etl.MultimodalExtractor.class);
        var planner = mock(EtlPipelinePlanner.class);
        var provider = new io.harnessdg.ai.provider.MultimodalEtlProvider(extractor, planner, exec, mapper);

        UUID imgId = UUID.randomUUID();
        UUID txtId = UUID.randomUUID();
        String hugeText = "受试者临床观测记录_".repeat(5000); // > 100 KiB UTF-8
        var assets = List.of(
                new SourceAsset(imgId, "default", "train", "inbody.jpg", "image", "image", "S1", "k1", "sha-1", 1024, 0,
                        Map.of("width", 1640, "height", 2310, "format", "jpeg")),
                new SourceAsset(txtId, "default", "train", "report.txt", "text", "text", "S1", "k2", "sha-2", hugeText.length(), 0, Map.of())
        );
        var records = List.<Map<String, Object>>of(
                new LinkedHashMap<>(Map.of("_modality", "image", "_asset_id", imgId.toString(), "_source_path", "inbody.jpg",
                        "sample_id", "S1", "width", 1640, "height", 2310, "format", "jpeg", "aspect_ratio", 1.41, "is_corrupted", false)),
                new LinkedHashMap<>(Map.of("_modality", "text", "_asset_id", txtId.toString(), "_source_path", "report.txt",
                        "sample_id", "S1", "content", hugeText, "char_count", hugeText.length())),
                new LinkedHashMap<>(Map.of("_modality", "tabular", "subject_id", "GYLH258", "age", "39", "pfc_integral", "2.36"))
        );
        when(extractor.extract(anyList(), eq(false))).thenReturn(
                new io.harnessdg.ai.etl.MultimodalExtractor.ExtractionResult(
                        List.of("image", "text", "tabular"), records, assets, Map.of("modalities", List.of("image", "text", "tabular"))));

        var ctx = new io.harnessdg.ai.spi.AiGovernanceProvider.GovernanceContext(
                UUID.randomUUID(), "G-TEST01", "DERIVED_DATASET", "多模态JSONL测试", "", "",
                Map.of(), List.of(), "", Map.of(), Map.of(), 1L,
                List.of(EtlOperatorCatalog.step("s1", "clean_text", "清洗", Map.of("trim", true))),
                "jsonl", Map.of());
        var res = provider.execute(ctx);
        assertEquals("jsonl", res.outputFormat());
        String jsonl = new String(res.csvBytes(), java.nio.charset.StandardCharsets.UTF_8);
        String[] lines = jsonl.strip().split("\\n");
        assertEquals(3, lines.length);

        Set<String> expectedKeys = null;
        for (String line : lines) {
            assertTrue(line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 4 * 1024 * 1024,
                    "row exceeds 4 MiB limit: " + line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            assertFalse(line.contains("…[truncated]"), "long text must not be silently truncated");
            @SuppressWarnings("unchecked")
            Map<String, Object> row = mapper.readValue(line, Map.class);
            if (expectedKeys == null) expectedKeys = row.keySet();
            else assertEquals(expectedKeys, row.keySet(), "all JSONL lines must have identical key sets");
        }

        // Verify with real worker/inspect_file.py using formal 4 MiB limit
        java.nio.file.Path tmpIn = java.nio.file.Files.createTempFile("mm-test-", ".jsonl");
        java.nio.file.Path tmpOut = java.nio.file.Files.createTempFile("mm-out-", ".jsonl");
        try {
            java.nio.file.Files.write(tmpIn, res.csvBytes());
            java.nio.file.Path workerPath = java.nio.file.Path.of("../worker/inspect_file.py").toAbsolutePath().normalize();
            Process p = new ProcessBuilder("python3", "-I", workerPath.toString(),
                    "--mode", "structured", "--input", tmpIn.toString(), "--kind", "jsonl", "--out", tmpOut.toString(),
                    "--max-cols", "2000", "--max-row-bytes", "4194304")
                    .start();
            String stdout = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor());
            @SuppressWarnings("unchecked")
            Map<String, Object> wres = mapper.readValue(stdout, Map.class);
            assertNull(wres.get("error"), "worker rejected JSONL: " + wres);
            assertEquals(3, ((Number) wres.get("rows")).intValue());
        } finally {
            java.nio.file.Files.deleteIfExists(tmpIn);
            java.nio.file.Files.deleteIfExists(tmpOut);
        }
    }

    @Test
    void extractorStreamsAll20001RowsWithoutTruncation() {
        var repo = mock(io.harnessdg.ai.repository.AiGovernanceRepository.class);
        var store = mock(io.harnessdg.common.service.StorageService.class);
        var worker = mock(io.harnessdg.common.service.WorkerRunner.class);
        var extractor = new io.harnessdg.ai.etl.MultimodalExtractor(repo, store, worker, new ObjectMapper());
        when(repo.listRevisionAssets(99L)).thenReturn(List.of());
        when(repo.countRevisionRows(99L)).thenReturn(20001L);
        doAnswer(inv -> {
            java.util.function.Consumer<String> consumer = inv.getArgument(2);
            for (int i = 1; i <= 20001; i++) {
                consumer.accept("{\"id\":\"" + i + "\",\"v\":\"ok\"}");
            }
            return null;
        }).when(repo).streamRevisionRows(eq(99L), anyInt(), any());

        var res = extractor.extract(List.of(
                new io.harnessdg.ai.etl.MultimodalExtractor.SourceRef(1L, 99L, "ws/big", "Big", 1)), false);
        assertEquals(20001, res.records().size());
        assertEquals(false, res.inspection().get("truncated"));
        assertEquals(20001L, ((Number) res.inspection().get("total_rows_loaded")).longValue());
    }
}
