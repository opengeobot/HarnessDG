package io.harnessdg.dataset.controller;

import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.DatasetService;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.core.io.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}")
public class DatasetController {
    private final DatasetService datasets;

    public DatasetController(DatasetService datasets) {
        this.datasets = datasets;
    }

    @GetMapping("/datasets/suggest-slug")
    public Map<String, Object> suggestSlug(@RequestAttribute(Principal.ATTR) Principal principal,
                                           @PathVariable long wid,
                                           @RequestParam(defaultValue = "") String category) {
        return datasets.suggestSlug(principal, wid, category);
    }

    @GetMapping("/datasets")
    public Object list(@RequestAttribute(Principal.ATTR) Principal principal,
                       @PathVariable long wid,
                       @RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "") String modality,
                       @RequestParam(defaultValue = "") String state,
                       @RequestParam(defaultValue = "updated") String sort,
                       @RequestParam(defaultValue = "") String category,
                       @RequestParam(defaultValue = "") String tag,
                       @RequestParam(defaultValue = "") String dataset_kind,
                       @RequestParam(defaultValue = "") String master_domain,
                       @RequestParam(required = false) Integer page,
                       @RequestParam(defaultValue = "10") int page_size) {
        if (page != null) {
            return datasets.listDatasetsPaged(principal, wid, q, modality, state, sort, category, tag, dataset_kind, master_domain, page, page_size);
        }
        return datasets.listDatasets(principal, wid, q, modality, state, sort, category, tag, dataset_kind, master_domain);
    }

    @PostMapping("/datasets")
    public Map<String, Object> create(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid,
                                      @RequestBody Map<String, Object> body) {
        Card card = new Card(
                Objects.toString(body.get("slug"), ""),
                Objects.toString(body.get("title"), ""),
                Objects.toString(body.get("modality"), "表格"),
                Objects.toString(body.get("category"), ""),
                Objects.toString(body.get("task"), ""),
                Objects.toString(body.get("summary"), ""),
                Objects.toString(body.get("readme_md"), ""),
                Objects.toString(body.get("source"), ""),
                Objects.toString(body.get("license"), ""),
                Objects.toString(body.get("tags"), "")
        );
        Long svId = body.get("schema_version_id") instanceof Number n ? n.longValue() : null;
        String kind = Objects.toString(body.get("dataset_kind"), "RAW");
        String domain = Objects.toString(body.get("master_domain"), "");
        String entityKey = Objects.toString(body.get("entity_key_field"), "");
        return datasets.createDataset(principal, wid, card, svId, kind, domain, entityKey);
    }

    @GetMapping("/datasets/{did}")
    public Map<String, Object> get(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long wid, @PathVariable long did) {
        return datasets.getDataset(principal, wid, did);
    }

    @GetMapping("/datasets/{did}/revisions")
    public Map<String, Object> revisions(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable long did) {
        return datasets.getDataset(principal, wid, did);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}")
    public Map<String, Object> revisionDetail(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        return datasets.getRevisionDetail(principal, wid, did, rid);
    }

    @PatchMapping("/datasets/{did}/revisions/{rid}")
    public Map<String, Object> updateCard(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                          @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                          @RequestBody Map<String, Object> body) {
        Card card = new Card(
                Objects.toString(body.get("slug"), null),
                Objects.toString(body.get("title"), ""),
                Objects.toString(body.get("modality"), "表格"),
                Objects.toString(body.get("category"), ""),
                Objects.toString(body.get("task"), ""),
                Objects.toString(body.get("summary"), ""),
                Objects.toString(body.get("readme_md"), ""),
                Objects.toString(body.get("source"), ""),
                Objects.toString(body.get("license"), ""),
                Objects.toString(body.get("tags"), "")
        );
        Long expectedGen = null;
        if (body.get("expected_generation") instanceof Number n) expectedGen = n.longValue();
        else if (ifMatch != null && !ifMatch.isBlank()) {
            try { expectedGen = Long.parseLong(ifMatch.replace("\"", "").strip()); } catch (NumberFormatException ignored) {}
        }
        String changeSummary = body.containsKey("change_summary") ? Objects.toString(body.get("change_summary"), "") : null;
        return datasets.updateCard(principal, wid, did, rid, card, expectedGen, changeSummary);
    }

    @PutMapping("/datasets/{did}/revisions/{rid}/readme")
    public Map<String, Object> updateReadme(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                            @RequestBody Map<String, Object> body) {
        String readmeMd = Objects.toString(body.get("readme_md"), "");
        Long expectedGen = body.get("expected_generation") instanceof Number n ? n.longValue() : null;
        return datasets.updateReadme(principal, wid, did, rid, readmeMd, expectedGen);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/spec")
    public Map<String, Object> spec(@RequestAttribute(Principal.ATTR) Principal principal,
                                    @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        return datasets.getSpec(principal, wid, did, rid);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/manifest")
    public Map<String, Object> manifest(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                        @RequestParam(defaultValue = "") String subset,
                                        @RequestParam(defaultValue = "") String split,
                                        @RequestParam(defaultValue = "") String path,
                                        @RequestParam(defaultValue = "false") boolean includeRelated) {
        return datasets.getManifest(principal, wid, did, rid, subset, split, path, includeRelated);
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/files")
    public Map<String, Object> uploadDirect(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                            @RequestParam("file") MultipartFile file,
                                            @RequestParam(defaultValue = "default") String subset,
                                            @RequestParam(defaultValue = "other") String split,
                                            @RequestParam(defaultValue = "") String path,
                                            @RequestParam(defaultValue = "") String sampleId) throws IOException {
        return datasets.uploadDirectFile(principal, wid, did, rid, file, subset, split, path, sampleId);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/diff")
    public Map<String, Object> diff(@RequestAttribute(Principal.ATTR) Principal principal,
                                    @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                    @RequestParam(required = false) Long base) {
        return datasets.diffRevisions(principal, wid, did, rid, base);
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/changes")
    public Map<String, Object> changes(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                       @RequestBody Map<String, Object> body) {
        return datasets.applyChanges(principal, wid, did, rid, body);
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/{action:fork|submit|reject|publish|withdraw}")
    public Map<String, Object> action(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                      @PathVariable String action,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return datasets.transitionRevision(principal, wid, did, rid, action, body == null ? Map.of() : body);
    }

    @PostMapping("/datasets/{did}/{action:archive|restore}")
    public Map<String, Object> archive(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did, @PathVariable String action) {
        return datasets.archiveDataset(principal, wid, did, "archive".equals(action));
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/files/{assetId}/rows")
    public ResponseEntity<String> rows(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did,
                                       @PathVariable long rid, @PathVariable UUID assetId,
                                       @RequestParam(defaultValue = "1") int page) {
        String json = datasets.getRowsJson(principal, wid, did, rid, assetId, page);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/files/{assetId}/content")
    public ResponseEntity<Resource> download(@RequestAttribute(Principal.ATTR) Principal principal,
                                             @PathVariable long wid, @PathVariable long did,
                                             @PathVariable long rid, @PathVariable UUID assetId,
                                             @RequestHeader(value = "Range", required = false) String rangeHeader) throws IOException {
        var asset = datasets.prepareDownload(principal, wid, did, rid, assetId, rangeHeader);
        long totalLen = asset.bytes();
        String sha = asset.sha256();
        Path path = asset.resolvedPath();

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring(6).strip();
            String[] parts = spec.split("-", -1);
            long start, end;
            try {
                if (parts[0].isEmpty()) {
                    long suffix = Long.parseLong(parts[1]);
                    start = Math.max(0, totalLen - suffix);
                    end = totalLen - 1;
                } else {
                    start = Long.parseLong(parts[0]);
                    end = parts.length > 1 && !parts[1].isEmpty() ? Long.parseLong(parts[1]) : totalLen - 1;
                }
            } catch (NumberFormatException ex) {
                throw new ApiError(416, "RANGE_NOT_SATISFIABLE", "Range 区间无效");
            }
            if (start < 0 || start >= totalLen || end < start) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalLen)
                        .build();
            }
            end = Math.min(end, totalLen - 1);
            long sliceLen = end - start + 1;
            InputStream rafIn = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
            long skipped = 0;
            while (skipped < start) {
                long s = rafIn.skip(start - skipped);
                if (s <= 0) break;
                skipped += s;
            }
            InputStream bounded = new FilterInputStream(rafIn) {
                long rem = sliceLen;
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (rem <= 0) return -1;
                    int r = super.read(b, off, (int) Math.min(len, rem));
                    if (r > 0) rem -= r;
                    return r;
                }
                @Override public int read() throws IOException {
                    if (rem <= 0) return -1;
                    int r = super.read();
                    if (r >= 0) rem--;
                    return r;
                }
            };
            return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalLen)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header("X-Asset-Sha256", sha)
                    .contentLength(sliceLen)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(new InputStreamResource(bounded));
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + assetId + "\"")
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header("X-Asset-Sha256", sha)
                .contentLength(totalLen)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(path));
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/client-verify")
    public Map<String, Object> clientVerify(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                            @RequestBody Map<String, Object> body) {
        return datasets.clientVerify(principal, wid, did, rid, body);
    }

    @GetMapping("/events")
    public Object events(@RequestAttribute(Principal.ATTR) Principal principal,
                         @PathVariable long wid,
                         @RequestParam(required = false) Long dataset,
                         @RequestParam(defaultValue = "200") int limit,
                         @RequestParam(defaultValue = "") String q,
                         @RequestParam(defaultValue = "") String outcome,
                         @RequestParam(required = false) Integer page,
                         @RequestParam(defaultValue = "15") int page_size) {
        if (page != null) {
            return datasets.listEventsPaged(principal, wid, dataset, q, outcome, page, page_size);
        }
        return datasets.listEvents(principal, wid, dataset, limit);
    }

    @PostMapping("/reconcile")
    public Map<String, Object> reconcile(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return datasets.reconcile(principal, wid);
    }
}
