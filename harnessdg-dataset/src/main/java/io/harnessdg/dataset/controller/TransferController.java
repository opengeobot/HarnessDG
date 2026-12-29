package io.harnessdg.dataset.controller;

import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.TransferService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}")
public class TransferController {
    private final TransferService transfers;

    public TransferController(TransferService transfers) {
        this.transfers = transfers;
    }

    @GetMapping("/transfers")
    public Object list(@RequestAttribute(Principal.ATTR) Principal principal,
                       @PathVariable long wid,
                       @RequestParam(required = false) Integer page,
                       @RequestParam(defaultValue = "10") int page_size) {
        if (page != null) {
            return transfers.listTasksPaged(principal, wid, page, page_size);
        }
        return transfers.listTasks(principal, wid);
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/transfers")
    public Map<String, Object> create(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String idemKey,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return transfers.createTask(principal, wid, did, rid, idemKey, body == null ? Map.of() : body);
    }

    @GetMapping("/transfers/{tid}")
    public Map<String, Object> detail(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable UUID tid) {
        return transfers.getTaskDetail(principal, wid, tid);
    }

    @PutMapping("/transfers/{tid}/manifest/{page}")
    public Map<String, Object> manifest(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @PathVariable long wid, @PathVariable UUID tid, @PathVariable int page,
                                        @RequestBody Map<String, Object> body) {
        return transfers.submitManifestPage(principal, wid, tid, page, body);
    }

    @PostMapping("/transfers/{tid}/preflight")
    public Map<String, Object> preflight(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable UUID tid) {
        return transfers.preflight(principal, wid, tid);
    }

    @PutMapping(value = "/transfers/{tid}/objects/{oid}/parts/{partNum}", consumes = MediaType.ALL_VALUE)
    public Map<String, Object> uploadPart(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @PathVariable long wid, @PathVariable UUID tid,
                                          @PathVariable UUID oid, @PathVariable int partNum,
                                          @RequestHeader(value = "X-Part-Offset", defaultValue = "0") long offset,
                                          @RequestHeader(value = "X-Part-Length", required = false) Integer lengthHeader,
                                          @RequestHeader(value = "X-Part-Sha256") String sha256,
                                          HttpServletRequest req) throws IOException {
        int len = lengthHeader != null ? lengthHeader : req.getContentLength();
        return transfers.uploadPart(principal, wid, tid, oid, partNum, offset, len, sha256, req.getInputStream());
    }

    @GetMapping("/transfers/{tid}/objects/{oid}/parts")
    public Map<String, Object> parts(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @PathVariable UUID tid, @PathVariable UUID oid) {
        return transfers.listObjectParts(principal, wid, tid, oid);
    }

    @PostMapping("/transfers/{tid}/objects/{oid}/complete")
    public Map<String, Object> completeObject(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable UUID tid, @PathVariable UUID oid) {
        return transfers.completeObject(principal, wid, tid, oid);
    }

    @PostMapping("/transfers/{tid}/complete")
    public ResponseEntity<Map<String, Object>> complete(@RequestAttribute(Principal.ATTR) Principal principal,
                                                        @PathVariable long wid, @PathVariable UUID tid) {
        var res = transfers.completeTask(principal, wid, tid);
        boolean done = res.containsKey("batch_code") || "INGESTED".equals(res.get("state")) || res.containsKey("code");
        return ResponseEntity.status(done ? HttpStatus.OK : HttpStatus.ACCEPTED).body(res);
    }

    @PostMapping("/transfers/{tid}/{action:pause|resume|cancel}")
    public Map<String, Object> transition(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @PathVariable long wid, @PathVariable UUID tid, @PathVariable String action) {
        return transfers.transitionTask(principal, wid, tid, action);
    }

    @GetMapping("/transfers/{tid}/receipt")
    public Map<String, Object> receipt(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable UUID tid) {
        return transfers.getReceipt(principal, wid, tid);
    }

    @GetMapping("/transfers/{tid}/errors")
    public List<Map<String, Object>> errors(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable UUID tid) {
        return transfers.getErrors(principal, wid, tid);
    }
}
