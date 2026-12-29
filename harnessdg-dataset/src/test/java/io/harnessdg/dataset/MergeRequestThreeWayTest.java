package io.harnessdg.dataset;

import io.harnessdg.dataset.service.MergeRequestService;
import io.harnessdg.dataset.service.MergeRequestService.ManifestFile;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MergeRequestThreeWayTest {
    private static ManifestFile mf(String path, String sha) {
        return new ManifestFile("default", "train", path, UUID.randomUUID(), sha, 100L, "tabular", "");
    }

    @Test
    void autoMergesSingleSidedAndIdenticalEdits() {
        var base = Map.of("default/train/a.csv", mf("a.csv", "sha1"), "default/train/b.csv", mf("b.csv", "sha2"));
        var src = Map.of(
                "default/train/a.csv", mf("a.csv", "sha1_mod"),
                "default/train/b.csv", mf("b.csv", "sha2_same"),
                "default/train/c.csv", mf("c.csv", "sha3")
        );
        var tgt = Map.of(
                "default/train/a.csv", mf("a.csv", "sha1"),
                "default/train/b.csv", mf("b.csv", "sha2_same"),
                "default/train/d.csv", mf("d.csv", "sha4")
        );
        var res = MergeRequestService.threeWayMergeFiles(base, src, tgt, false, Map.of());
        assertTrue(res.conflicts().isEmpty());
        assertEquals(4, res.candidate().size());
        assertEquals("sha1_mod", res.candidate().get("default/train/a.csv").sha256());
        assertEquals("sha2_same", res.candidate().get("default/train/b.csv").sha256());
        assertEquals("sha3", res.candidate().get("default/train/c.csv").sha256());
        assertEquals("sha4", res.candidate().get("default/train/d.csv").sha256());
    }

    @Test
    void escalatesSamePathDiffAndDeleteModifyConflictsNeverSilentlyDrops() {
        var base = Map.of("default/train/a.csv", mf("a.csv", "base_a"), "default/train/b.csv", mf("b.csv", "base_b"));
        var src = Map.of("default/train/a.csv", mf("a.csv", "src_a")); // deleted b
        var tgt = Map.of("default/train/a.csv", mf("a.csv", "tgt_a"), "default/train/b.csv", mf("b.csv", "tgt_b"));
        var res = MergeRequestService.threeWayMergeFiles(base, src, tgt, false, Map.of());
        assertEquals(2, res.conflicts().size());
        assertEquals("SAME_PATH_DIFF_CONTENT", res.conflicts().get(0).kind());
        assertEquals("DELETE_MODIFY_CONFLICT", res.conflicts().get(1).kind());

        // Resolve via explicit overrides
        var resolved = MergeRequestService.threeWayMergeFiles(base, src, tgt, false, Map.of(
                "default/train/a.csv", "source",
                "default/train/b.csv", "target"
        ));
        assertTrue(resolved.conflicts().isEmpty());
        assertEquals("src_a", resolved.candidate().get("default/train/a.csv").sha256());
        assertEquals("tgt_b", resolved.candidate().get("default/train/b.csv").sha256());
        assertEquals(2, resolved.resolutionLog().size());
    }

    @Test
    void detectsMultiLcaCrissCrossMerge() {
        Map<Long, List<Long>> graph = new HashMap<>();
        graph.put(3L, List.of(1L, 2L)); // criss-cross merge
        graph.put(4L, List.of(2L, 1L));
        var lca = MergeRequestService.findLca(graph, 3L, 4L);
        assertTrue(lca.multiLca());
        assertNull(lca.lcaId());
        assertEquals(List.of(1L, 2L), lca.candidates());

        var res = MergeRequestService.threeWayMergeFiles(Map.of(), Map.of(), Map.of(), true, Map.of());
        assertEquals(1, res.conflicts().size());
        assertEquals("MULTI_LCA", res.conflicts().get(0).kind());
    }

    @Test
    void approvalDigestChangesOnAnyInputChange() {
        String d0 = MergeRequestService.computeApprovalDigest(10L, 5L, "cand1", "{}", "{}", "qr1");
        assertNotEquals(d0, MergeRequestService.computeApprovalDigest(11L, 5L, "cand1", "{}", "{}", "qr1"));
        assertNotEquals(d0, MergeRequestService.computeApprovalDigest(10L, 6L, "cand1", "{}", "{}", "qr1"));
        assertNotEquals(d0, MergeRequestService.computeApprovalDigest(10L, 5L, "cand2", "{}", "{}", "qr1"));
        assertNotEquals(d0, MergeRequestService.computeApprovalDigest(10L, 5L, "cand1", "{\"a\":1}", "{}", "qr1"));
        assertNotEquals(d0, MergeRequestService.computeApprovalDigest(10L, 5L, "cand1", "{}", "{\"x\":\"source\"}", "qr1"));
        assertNotEquals(d0, MergeRequestService.computeApprovalDigest(10L, 5L, "cand1", "{}", "{}", "qr2"));
    }
}
