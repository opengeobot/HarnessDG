package io.harnessdg.dictionary.controller;

import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import io.harnessdg.dictionary.service.DictionaryService;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.common.exception.ApiError.check;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}")
public class DictionaryController {
    private final DictionaryService dicts;

    public DictionaryController(DictionaryService dicts) {
        this.dicts = dicts;
    }

    @GetMapping("/dictionaries/options")
    public Map<String, List<Map<String, Object>>> dictionaryOptions(@RequestAttribute(Principal.ATTR) Principal principal,
                                                                    @PathVariable long wid,
                                                                    @RequestParam(defaultValue = "") String codes) {
        List<String> requested = codes.isBlank() ? List.of() : Arrays.asList(codes.split(","));
        return dicts.getPublishedOptions(principal, wid, requested);
    }

    @GetMapping("/dictionaries")
    public Object listDictionaries(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long wid,
                                   @RequestParam(defaultValue = "") String q,
                                   @RequestParam(defaultValue = "") String category,
                                   @RequestParam(required = false) Integer page,
                                   @RequestParam(defaultValue = "10") int page_size) {
        var list = dicts.listDictionaries(principal, wid, q, category);
        if (page != null) {
            return PageResult.slice(list, page, page_size, 10, 100);
        }
        return list;
    }

    @PostMapping("/dictionaries")
    public Map<String, Object> createDictionary(@RequestAttribute(Principal.ATTR) Principal principal,
                                                @PathVariable long wid,
                                                @RequestBody Map<String, String> body) {
        return dicts.createDictionary(wid, principal, body);
    }

    @GetMapping("/dictionaries/{did}")
    public Map<String, Object> getDictionary(@RequestAttribute(Principal.ATTR) Principal principal,
                                             @PathVariable long wid, @PathVariable long did) {
        return dicts.getDictionary(principal, wid, did);
    }

    @PostMapping("/dictionaries/{did}/versions")
    public Map<String, Object> forkDictionary(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long did,
                                              @RequestBody(required = false) Map<String, Object> body) {
        Integer fromVer = (body != null && body.get("from_version") instanceof Number n) ? n.intValue() : null;
        return dicts.createDraftVersion(wid, did, fromVer, principal);
    }

    @GetMapping("/dictionaries/{did}/versions/{vid}/items")
    public List<Map<String, Object>> listItems(@RequestAttribute(Principal.ATTR) Principal principal,
                                               @PathVariable long wid, @PathVariable long did, @PathVariable long vid) {
        return dicts.listItems(principal, wid, did, vid);
    }

    @PutMapping("/dictionaries/{did}/versions/{vid}/items")
    public Map<String, Object> saveItems(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable long did, @PathVariable long vid,
                                         @RequestBody Map<String, Object> body) {
        boolean dryRun = Boolean.TRUE.equals(body.get("dry_run"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> raw = (List<Map<String, Object>>) body.getOrDefault("items", List.of());
        List<DictionaryService.ItemRow> items = raw.stream().map(m -> new DictionaryService.ItemRow(
                Objects.toString(m.get("code"), ""),
                Objects.toString(m.get("label"), ""),
                Objects.toString(m.get("aliases"), ""),
                Objects.toString(m.get("parent_code"), ""),
                m.get("sort_order") instanceof Number n ? n.intValue() : 0,
                Objects.toString(m.get("status"), "ACTIVE"),
                Objects.toString(m.get("description"), "")
        )).toList();
        return dicts.replaceItems(wid, did, vid, items, principal, dryRun);
    }

    @GetMapping("/dictionaries/template")
    public ResponseEntity<byte[]> csvTemplate(@PathVariable long wid) {
        String csv = "\uFEFFcode,label,aliases,parent_code,sort_order,status,description\n"
                + "WATER,水体,水面|湖泊,,10,ACTIVE,自然水域\n"
                + "ROAD,道路用地,公路|街道,,20,ACTIVE,硬化道路\n";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"dictionary_template.csv\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/dictionaries/{did}/versions/{vid}/import")
    public Map<String, Object> importCsv(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable long did, @PathVariable long vid,
                                         @RequestParam("file") MultipartFile file,
                                         @RequestParam(defaultValue = "false") boolean dryRun) throws IOException {
        check(!file.isEmpty(), "CSV 文件不能为空");
        List<DictionaryService.ItemRow> items = DictionaryService.parseItemsCsv(file.getInputStream());
        return dicts.replaceItems(wid, did, vid, items, principal, dryRun);
    }

    @GetMapping("/dictionaries/{did}/versions/{vid}/export")
    public ResponseEntity<byte[]> exportCsv(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable long did, @PathVariable long vid) {
        var exported = dicts.exportCsv(principal, wid, did, vid);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + exported.filename() + "\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(exported.bytes());
    }

    @GetMapping("/dictionaries/{did}/versions/{vid}/impact")
    public Map<String, Object> impact(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable long did, @PathVariable long vid) {
        return dicts.impact(principal, wid, did, vid);
    }

    @PostMapping("/dictionaries/{did}/versions/{vid}/publish")
    public Map<String, Object> publish(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did, @PathVariable long vid,
                                       @RequestBody(required = false) Map<String, String> body) {
        return dicts.publish(wid, did, vid, body == null ? "" : body.get("note"), principal);
    }

    @GetMapping("/fields")
    public Object listFields(@RequestAttribute(Principal.ATTR) Principal principal,
                             @PathVariable long wid,
                             @RequestParam(defaultValue = "") String q,
                             @RequestParam(required = false) Integer page,
                             @RequestParam(defaultValue = "10") int page_size) {
        var list = dicts.listFields(principal, wid);
        String kw = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        if (!kw.isEmpty()) {
            list = list.stream().filter(f -> (Objects.toString(f.get("code"), "") + " "
                    + Objects.toString(f.get("name"), "") + " "
                    + Objects.toString(f.get("dict_code"), "")).toLowerCase(Locale.ROOT).contains(kw)).toList();
        }
        if (page != null) {
            return PageResult.slice(list, page, page_size, 10, 100);
        }
        return list;
    }

    @PostMapping("/fields")
    public Map<String, Object> createField(@RequestAttribute(Principal.ATTR) Principal principal,
                                           @PathVariable long wid, @RequestBody Map<String, Object> body) {
        return dicts.createField(principal, wid, body);
    }

    @GetMapping("/schemas")
    public Object listSchemas(@RequestAttribute(Principal.ATTR) Principal principal,
                              @PathVariable long wid,
                              @RequestParam(defaultValue = "") String q,
                              @RequestParam(required = false) Integer page,
                              @RequestParam(defaultValue = "10") int page_size) {
        var list = dicts.listSchemas(principal, wid);
        String kw = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        if (!kw.isEmpty()) {
            list = list.stream().filter(s -> (Objects.toString(s.get("code"), "") + " "
                    + Objects.toString(s.get("name"), "")).toLowerCase(Locale.ROOT).contains(kw)).toList();
        }
        if (page != null) {
            return PageResult.slice(list, page, page_size, 10, 100);
        }
        return list;
    }

    @PostMapping("/schemas")
    public Map<String, Object> createSchema(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @RequestBody Map<String, Object> body) {
        return dicts.createSchema(principal, wid, body);
    }

    @GetMapping("/schemas/{sid}/v/{n}")
    public Map<String, Object> getSchemaVersion(@RequestAttribute(Principal.ATTR) Principal principal,
                                                @PathVariable long wid, @PathVariable long sid, @PathVariable int n) {
        return dicts.getSchemaVersion(principal, wid, sid, n);
    }

    @PostMapping("/schemas/{sid}/versions/{svId}/publish")
    public Map<String, Object> publishSchema(@RequestAttribute(Principal.ATTR) Principal principal,
                                             @PathVariable long wid, @PathVariable long sid, @PathVariable long svId) throws Exception {
        return dicts.publishSchema(principal, wid, sid, svId);
    }
}
