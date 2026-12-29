package io.harnessdg;

import java.util.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.ApiError.check;

@RestController
@RequestMapping("/api")
class Api {
    private final Catalog catalog;
    private final JdbcTemplate db;

    Api(Catalog catalog, JdbcTemplate db) {
        this.catalog = catalog;
        this.db = db;
    }

    @GetMapping("/me")
    Actor me(@RequestAttribute Actor actor) { return actor; }

    @GetMapping("/datasets")
    Object list(@RequestAttribute Actor actor) {
        return db.queryForList("""
                SELECT * FROM (SELECT DISTINCT ON (dataset_id) * FROM catalog
                WHERE ? OR (NOT archived AND state='PUBLISHED') ORDER BY dataset_id, number DESC) latest
                ORDER BY updated_at DESC, dataset_id DESC
                """, !actor.reader());
    }

    @GetMapping("/datasets/{id}")
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    Object detail(@RequestAttribute Actor actor, @PathVariable long id, @RequestParam(required=false) Integer version) {
        var versions = db.queryForList("""
                SELECT r.id,r.number,r.state FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE d.id=? AND (? OR (NOT d.archived AND r.state='PUBLISHED')) ORDER BY r.number DESC
                """, id,!actor.reader());
        var selected = versions.stream().filter(v -> version == null || version.equals(v.get("number"))).findFirst()
                .orElseThrow(() -> new ApiError(404, "未找到可见版本"));
        long rev = (long)selected.get("id");
        var card = catalog.revision(rev, actor);
        var files = catalog.files(rev);
        return Map.of("card", card, "versions", versions, "files", files, "blockers", catalog.blockers(card, files));
    }

    @PostMapping("/datasets")
    @Transactional
    Object create(@RequestAttribute Actor actor, @RequestBody Card card) {
        actor.require("editor");
        return Map.of("id", catalog.create(actor, card));
    }

    @PutMapping("/versions/{id}")
    @Transactional
    void edit(@RequestAttribute Actor actor, @PathVariable long id, @RequestBody Card card) {
        actor.require("editor");
        catalog.update(actor, id, card);
    }

    @PostMapping("/versions/{id}/{action:submit|reject|publish|fork}")
    @Transactional
    void change(@RequestAttribute Actor actor, @PathVariable long id, @PathVariable String action,
                @RequestBody(required=false) Map<String,String> input) {
        catalog.transition(actor,id,action,Card.clean(input == null ? "" : input.get("note"),500));
    }

    @PostMapping("/datasets/{id}/{action:archive|restore}")
    @Transactional
    void archive(@RequestAttribute Actor actor, @PathVariable long id, @PathVariable String action) {
        actor.require("reviewer");
        boolean archive = action.equals("archive");
        Boolean current = db.queryForObject("SELECT archived FROM dataset WHERE id=? FOR UPDATE", Boolean.class, id);
        if (Boolean.valueOf(archive).equals(current))
            throw new ApiError(409, "归档状态已变化，请刷新");
        db.update("UPDATE dataset SET archived=? WHERE id=?", archive, id);
        catalog.log(actor, id, null, action, "");
    }

    @PostMapping("/versions/{id}/files")
    @Transactional
    void upload(@RequestAttribute Actor actor, @PathVariable long id, @RequestParam MultipartFile file,
                @RequestParam(defaultValue="default") String subset, @RequestParam(defaultValue="other") String split) {
        actor.require("editor");
        subset = subset == null ? "default" : subset.strip();
        split = split == null ? "other" : split.strip();
        String name = Card.clean(file.getOriginalFilename(),200);
        check(!name.isBlank() && !Set.of(".","..").contains(name) && !name.contains("/")
                && !name.contains("\\") && name.chars().noneMatch(Character::isISOControl), "文件名无效");
        check(subset.matches("[\\p{L}0-9_-]{1,64}"), "子集名仅允许字母、汉字、数字、下划线和短横线");
        check(Set.of("train","validation","test","other").contains(split), "分片类型无效");
        if (file.getSize() > 64L * 1024 * 1024) throw new ApiError(413, "单个文件不能超过 64 MiB");
        check(!file.isEmpty(), "不接受空文件");
        String ext = name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        String kind = name.contains(".") ? switch (ext) {
            case "csv","json","jsonl" -> ext;
            case "jpg","jpeg","png","webp","gif" -> "image";
            case "wav","mp3","ogg","flac" -> "audio";
            case "mp4","webm" -> "video";
            case "txt","md" -> "text";
            default -> "binary";
        } : "binary";
        var rev = catalog.lock(id,actor,"DRAFT");
        Integer existing = db.queryForObject(
                "SELECT count(*) FROM revision_file WHERE revision_id=? AND subset=? AND split=? AND filename=?",
                Integer.class, id, subset, split, name);
        if (existing != null && existing > 0)
            throw new ApiError(409, "同子集与分片下已存在同名文件：" + name);
        UUID asset = catalog.store.ingest(file, kind);
        db.update("INSERT INTO revision_file VALUES (?,?,?,?,?)",id,asset,name,subset,split);
        catalog.touch(id);
        catalog.log(actor,(long)rev.get("dataset_id"),id,"upload",name + " · " + asset);
    }

    @DeleteMapping("/versions/{id}/files/{asset}")
    @Transactional
    void unlink(@RequestAttribute Actor actor, @PathVariable long id, @PathVariable UUID asset) {
        actor.require("editor");
        var rev = catalog.lock(id,actor,"DRAFT");
        String name = db.queryForObject("DELETE FROM revision_file WHERE revision_id=? AND asset_id=? RETURNING filename",
                String.class,id,asset);
        catalog.touch(id);
        catalog.log(actor,(long)rev.get("dataset_id"),id,"unlink",name + " · " + asset);
    }

    private Map<String,Object> visibleFile(long id, UUID asset, Actor actor) {
        return db.queryForMap("""
                SELECT d.id AS dataset_id, f.filename,a.sha256,a.row_count FROM revision_file f
                JOIN asset a ON a.id=f.asset_id JOIN revision r ON r.id=f.revision_id
                JOIN dataset d ON d.id=r.dataset_id WHERE f.revision_id=? AND f.asset_id=?
                AND NOT d.archived AND (? OR r.state='PUBLISHED')
                """, id,asset,!actor.reader());
    }

    @GetMapping("/versions/{id}/files/{asset}/rows")
    @Transactional
    Object rows(@RequestAttribute Actor actor, @PathVariable long id, @PathVariable UUID asset,
                @RequestParam(defaultValue="1") int page) {
        check(page >= 1 && page <= 2500, "页码无效");
        var file = visibleFile(id,asset,actor);
        var rows = db.queryForList("""
                SELECT payload::text FROM data_row WHERE asset_id=? AND ordinal>? ORDER BY ordinal LIMIT 20
                """,String.class,asset,(page-1)*20);
        catalog.log(actor,(long)file.get("dataset_id"),id,"preview",file.get("filename")+" · "+asset+" · "+page);
        // Keep PostgreSQL numeric precision in the HTTP payload.
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body("{\"total\":"+file.get("row_count")+",\"rows\":["+String.join(",",rows)+"]}");
    }

    @GetMapping("/versions/{id}/files/{asset}/content")
    @Transactional
    ResponseEntity<?> download(@RequestAttribute Actor actor, @PathVariable long id, @PathVariable UUID asset) {
        var file = visibleFile(id,asset,actor);
        var path = catalog.store.verified(asset,(String)file.get("sha256"));
        catalog.log(actor,(long)file.get("dataset_id"),id,"access",file.get("filename")+" · "+asset);
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename=\"" + asset + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(new FileSystemResource(path));
    }

    @GetMapping("/events")
    Object events(@RequestAttribute Actor actor, @RequestParam(required=false) Long dataset) {
        if (actor.reader()) throw new ApiError(403, "仅编辑和审核员可查阅审计记录");
        return db.queryForList("""
                SELECT e.*,d.slug,r.number FROM audit_event e JOIN dataset d ON e.dataset_id=d.id
                LEFT JOIN revision r ON e.revision_id=r.id
                WHERE e.dataset_id=coalesce(?,e.dataset_id) ORDER BY e.id DESC LIMIT 200
                """, dataset);
    }
}
