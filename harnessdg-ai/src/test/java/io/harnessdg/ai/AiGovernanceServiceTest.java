package io.harnessdg.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.repository.AiGovernanceRepository;
import io.harnessdg.ai.service.AiGovernanceService;
import io.harnessdg.ai.service.GovernanceSkillService;
import io.harnessdg.ai.service.MasterDataModelService;
import io.harnessdg.ai.spi.AiGovernanceProvider;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.dataset.service.DatasetService;
import io.harnessdg.dataset.service.TransferService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiGovernanceServiceTest {

    @Test
    void runJobPersistsFailedStateInIndependentTransactionWhenProviderOrStageFails() {
        var repo = mock(AiGovernanceRepository.class);
        var auth = mock(AuthService.class);
        var audit = mock(AuditService.class);
        var datasets = mock(DatasetService.class);
        var store = mock(StorageService.class);
        var worker = mock(WorkerRunner.class);
        var transfers = mock(TransferService.class);
        var mdm = mock(MasterDataModelService.class);
        var skills = mock(GovernanceSkillService.class);
        var provider = mock(AiGovernanceProvider.class);

        AtomicInteger commits = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        Map<String, Object> jobState = new HashMap<>();
        PlatformTransactionManager tm = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) { commits.incrementAndGet(); }
            @Override public void rollback(TransactionStatus status) { rollbacks.incrementAndGet(); }
        };
        var tx = new TransactionTemplate(tm);

        UUID jobId = UUID.randomUUID();
        when(provider.key()).thenReturn("failing_provider");
        when(provider.supportedJobTypes()).thenReturn(Set.of("DERIVED_DATASET"));
        when(provider.execute(any())).thenThrow(new RuntimeException("boom provider failure"));
        Map<String, Object> jobRow = new LinkedHashMap<>();
        jobRow.put("id", jobId);
        jobRow.put("code", "G-FAIL01");
        jobRow.put("job_type", "DERIVED_DATASET");
        jobRow.put("name", "失败测试任务");
        jobRow.put("provider_key", "failing_provider");
        jobRow.put("target_dataset_id", 10L);
        jobRow.put("target_revision_id", 20L);
        jobRow.put("source_inputs", "[]");
        jobRow.put("pipeline_spec", "{}");
        jobRow.put("etl_steps", "[]");
        jobRow.put("output_format", "csv");
        when(repo.lockJob(jobId, 1L)).thenReturn(jobRow);
        when(repo.findRevisionState(20L)).thenReturn("DRAFT");
        doAnswer(inv -> {
            jobState.put("state", "FAILED");
            jobState.put("error", inv.getArgument(1));
            return null;
        }).when(repo).setJobFailed(eq(jobId), anyString());

        var svc = new AiGovernanceService(repo, auth, audit, datasets, store, worker, transfers,
                mdm, skills, tx, new ObjectMapper(), List.of(provider));
        var actor = new Principal(1L, "admin", "管理员", true, "WEB", null, "", null);

        ApiError err = assertThrows(ApiError.class, () -> svc.runJob(actor, 1L, jobId));
        assertEquals(500, err.status);
        assertEquals("FAILED", jobState.get("state"));
        assertTrue(String.valueOf(jobState.get("error")).contains("boom provider failure"));
        // Phase A committed + failure persistence committed separately (not rolled back!)
        assertEquals(2, commits.get());
        assertEquals(0, rollbacks.get());

        // Also test staging error inside Phase C rolls back Phase C and commits FAILED separately
        commits.set(0);
        rollbacks.set(0);
        jobState.clear();
        reset(provider);
        when(provider.key()).thenReturn("failing_provider");
        when(provider.supportedJobTypes()).thenReturn(Set.of("DERIVED_DATASET"));
        when(provider.execute(any())).thenReturn(new AiGovernanceProvider.GovernanceResult(
                false, "out.jsonl", "bad".getBytes(StandardCharsets.UTF_8), "# report",
                Map.of("output_rows", 2), List.of(), "jsonl", 80.0, Map.of(), List.of()));
        var stored = new StorageService.StoredObject(UUID.randomUUID(), "raw/1/aa/bb", "a".repeat(64), 3L);
        when(store.storeDirect(eq(1L), any(), eq(3L))).thenReturn(stored);
        when(store.resolveVerified(anyString(), anyString())).thenReturn(Path.of("/tmp/fake"));
        when(worker.inspectStructuredAndStageRows(any(), any(), eq("jsonl"), anyString(), anyString(), isNull()))
                .thenReturn(new WorkerRunner.StructuredResult(0, 0, 0, 0, List.of(), "字段集合不同"));

        ApiError stageErr = assertThrows(ApiError.class, () -> svc.runJob(actor, 1L, jobId));
        assertEquals(422, stageErr.status);
        assertEquals("OUTPUT_STAGE_ERROR", stageErr.code);
        assertEquals("FAILED", jobState.get("state"));
        assertTrue(String.valueOf(jobState.get("error")).contains("字段集合不同"));
        assertEquals(2, commits.get()); // Phase A + setJobFailed
        assertEquals(1, rollbacks.get()); // Phase C rolled back cleanly
    }
}
