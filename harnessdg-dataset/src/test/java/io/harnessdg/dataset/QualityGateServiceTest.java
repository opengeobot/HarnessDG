package io.harnessdg.dataset;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.repository.QualityGateRepository;
import io.harnessdg.dataset.service.QualityGateService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QualityGateServiceTest {

    private QualityGateService newSvc(QualityGateRepository repo, StructuredRowReader reader) {
        return new QualityGateService(repo, reader, mock(AuthService.class), mock(AuditService.class), new ObjectMapper());
    }

    @Test
    void detectsCrossSplitLeakageAndBlocksWaivingErrorRules() {
        var repo = mock(QualityGateRepository.class);
        var reader = mock(StructuredRowReader.class);
        var svc = newSvc(repo, reader);
        Principal reviewer = new Principal(2L, "rev", "Reviewer", false, "WEB", UUID.randomUUID(), "c", null);

        when(repo.findRevisionContext(1L, 10L, 20L)).thenReturn(Map.of(
                "id", 20L, "dataset_id", 10L, "number", 1, "state", "DRAFT",
                "generation", 3L, "manifest_digest", "md", "spec_digest", "sd",
                "spec_snapshot", "{}"
        ));
        when(repo.listRevisionEntriesWithAssets(20L, 1L)).thenReturn(List.of(
                Map.ofEntries(Map.entry("entry_id", 1L), Map.entry("subset", "default"), Map.entry("split", "train"), Map.entry("path", "a.png"),
                        Map.entry("modality", "image"), Map.entry("sample_id", "SUB-001"), Map.entry("asset_id", UUID.randomUUID()),
                        Map.entry("sha256", "sha1"), Map.entry("bytes", 100L), Map.entry("kind", "image"), Map.entry("row_count", 0),
                        Map.entry("metadata", "{\"width\":256,\"height\":256}"), Map.entry("cas_corrupt", false)),
                Map.ofEntries(Map.entry("entry_id", 2L), Map.entry("subset", "default"), Map.entry("split", "test"), Map.entry("path", "b.png"),
                        Map.entry("modality", "image"), Map.entry("sample_id", "SUB-001"), Map.entry("asset_id", UUID.randomUUID()),
                        Map.entry("sha256", "sha2"), Map.entry("bytes", 100L), Map.entry("kind", "image"), Map.entry("row_count", 0),
                        Map.entry("metadata", "{\"width\":256,\"height\":256}"), Map.entry("cas_corrupt", false))
        ));
        when(repo.listActiveWaivers(20L, 3L)).thenReturn(List.of());
        when(repo.insertReport(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(),
                anyDouble(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(99L);

        ApiError blocked = assertThrows(ApiError.class, () -> svc.assertGatePassedForSubmit(reviewer, 1L, 10L, 20L));
        assertEquals(422, blocked.status);
        assertEquals("QUALITY_GATE_BLOCKED", blocked.code);

        // ERROR rules are strictly non-waivable
        ApiError err1 = assertThrows(ApiError.class, () -> svc.createWaiver(reviewer, 1L, 10L, 20L,
                Map.of("severity", "ERROR", "rule_code", "CROSS_SPLIT_LEAKAGE", "reason", "try bypass")));
        assertEquals("ERROR_NOT_WAIVABLE", err1.code);

        ApiError err2 = assertThrows(ApiError.class, () -> svc.createWaiver(reviewer, 1L, 10L, 20L,
                Map.of("severity", "WARNING", "rule_code", "CROSS_SPLIT_LEAKAGE", "reason", "disguised")));
        assertEquals("ERROR_NOT_WAIVABLE", err2.code);
    }

    @Test
    void warningWaiverBoundToGenerationAllowsPublishAndFreezesReport() {
        var repo = mock(QualityGateRepository.class);
        var reader = mock(StructuredRowReader.class);
        var svc = newSvc(repo, reader);
        Principal reviewer = new Principal(2L, "rev", "Reviewer", false, "WEB", UUID.randomUUID(), "c", null);

        when(repo.findRevisionContext(1L, 10L, 20L)).thenReturn(Map.of(
                "id", 20L, "dataset_id", 10L, "number", 2, "state", "REVIEW",
                "generation", 5L, "manifest_digest", "md", "spec_digest", "sd",
                "spec_snapshot", "{}", "parent_revision_id", 19L
        ));
        when(repo.listRevisionEntriesWithAssets(20L, 1L)).thenReturn(List.of(
                Map.ofEntries(Map.entry("entry_id", 1L), Map.entry("subset", "default"), Map.entry("split", "train"), Map.entry("path", "a.wav"),
                        Map.entry("modality", "audio"), Map.entry("sample_id", "A1"), Map.entry("asset_id", UUID.randomUUID()),
                        Map.entry("sha256", "sha-wav"), Map.entry("bytes", 100L), Map.entry("kind", "audio"), Map.entry("row_count", 0),
                        Map.entry("metadata", "{\"duration_sec\":0.0}"), Map.entry("cas_corrupt", false))
        ));
        when(repo.findLatestReport(19L)).thenReturn(Optional.empty());
        when(repo.listActiveWaivers(20L, 5L)).thenReturn(List.of(Map.of("rule_code", "AUDIO_DURATION_UNKNOWN")));
        when(repo.insertReport(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(),
                anyDouble(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), eq(true)))
                .thenReturn(100L);

        var rep = svc.evaluateAndFreezeForPublish(reviewer, 1L, 10L, 20L);
        assertEquals("WAIVED", rep.get("gate_status"));
        assertEquals(true, rep.get("is_frozen"));
    }
}
