package io.harnessdg.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.repository.BgJobRepository;
import io.harnessdg.common.service.BgJobService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BgJobServiceTest {
    @Test
    void enqueueIsIdempotentAndPassesMultiActorMetadata() {
        BgJobRepository repo = mock(BgJobRepository.class);
        BgJobService svc = new BgJobService(repo, new ObjectMapper());
        UUID existingId = UUID.randomUUID();
        when(repo.findByIdempotencyKey(1L, "ETL", "k1")).thenReturn(List.of(Map.of("id", existingId)));

        Principal actor = new Principal(7L, "alice", "Alice", false, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("dataset:write"), "SERVICE_ACCOUNT", 99L, null, null, null);
        UUID got = svc.enqueue(1L, 10L, 20L, "ETL", "ai_governance_job", "g1", "k1", 100,
                Map.of("x", 1), 3, actor);
        assertEquals(existingId, got);
        verify(repo, never()).insertQueued(any(), anyLong(), any(), any(), any(), any(), any(), any(), anyInt(), any(), anyInt(), any(), any(), any());

        when(repo.findByIdempotencyKey(1L, "ETL", "k2")).thenReturn(List.of());
        UUID created = svc.enqueue(1L, 10L, 20L, "ETL", "ai_governance_job", "g2", "k2", 100,
                Map.of("x", 2), 3, actor);
        assertNotNull(created);
        verify(repo).insertQueued(eq(created), eq(1L), eq(10L), eq(20L), eq("ETL"),
                eq("ai_governance_job"), eq("g2"), eq("k2"), eq(100), contains("\"x\":2"),
                eq(3), eq(7L), eq(99L), eq("alice"));
    }
}
