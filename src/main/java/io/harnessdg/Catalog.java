package io.harnessdg;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static io.harnessdg.ApiError.check;

@Service
class Catalog {
    final JdbcTemplate db;
    final LocalStore store;
    Catalog(JdbcTemplate db, LocalStore store) {
        this.db = db;
        this.store = store;
    }

    void log(Actor actor, long dataset, Long revision, String action, String detail) {
        db.update("INSERT INTO audit_event(dataset_id,revision_id,actor,action,detail) VALUES (?,?,?,?,?)",
                dataset, revision, actor.name(), action, detail);
    }

    Map<String,Object> revision(long id, Actor actor) {
        return db.queryForMap("SELECT * FROM catalog WHERE id=? AND (? OR (NOT archived AND state='PUBLISHED'))",
                id, !actor.reader());
    }

    // Always lock the parent before changing the manifest, review state or archive flag.
    Map<String,Object> lock(long id, Actor actor, String expected) {
        db.queryForObject("""
            SELECT d.id FROM dataset d JOIN revision r ON d.id=r.dataset_id
            WHERE r.id=? FOR UPDATE OF d
            """, Long.class, id);
        var rev = revision(id, actor);
        if ((boolean)rev.get("archived") || !expected.equals(rev.get("state")))
            throw new ApiError(409, "版本状态已变化或数据集已归档，请刷新");
        return rev;
    }

    List<Map<String,Object>> files(long revision) {
        return db.queryForList("""
                SELECT a.*,f.filename,f.subset,f.split FROM revision_file f JOIN asset a ON a.id=f.asset_id
                WHERE f.revision_id=? ORDER BY f.subset,f.split,f.filename
                """, revision);
    }

    List<String> blockers(Map<String,Object> rev, List<Map<String,Object>> files) {
        List<String> missing = new ArrayList<>();
        if (files.isEmpty()) missing.add("至少添加一个文件");
        if (files.stream().map(f -> f.get("sha256")).distinct().count() < files.size())
            missing.add("移除内容相同的重复文件");
        if (rev.get("task").toString().isBlank()) missing.add("填写任务");
        if (rev.get("summary").toString().isBlank()) missing.add("填写简介及用途");
        if (rev.get("source").toString().isBlank()) missing.add("填写数据来源");
        if (rev.get("license").toString().isBlank()) missing.add("填写授权条件");
        return missing;
    }

    void verify(Map<String,Object> rev) {
        var files = files((long)rev.get("id"));
        var issues = blockers(rev, files);
        check(issues.isEmpty(), String.join("，", issues));
        for (var f : files) store.verified((UUID)f.get("id"), (String)f.get("sha256"));
    }

    void touch(long revision) {
        db.update("UPDATE revision SET updated_at=clock_timestamp() WHERE id=?", revision);
    }

    long create(Actor actor, Card card) {
        check(card.slug()!=null && card.slug().matches("[a-z0-9][a-z0-9_-]{0,39}/[a-z0-9][a-z0-9_-]{0,54}"),
                "标识格式为 team/name，使用小写字母、数字、短横线或下划线");
        long dataset = db.queryForObject("INSERT INTO dataset(slug,owner_name) VALUES (?,?) RETURNING id",
                Long.class, card.slug(), actor.name());
        long revision = db.queryForObject("""
                INSERT INTO revision(dataset_id,number,title,modality,task,summary,source,license,tags)
                VALUES (?,1,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, dataset, card.title(), card.modality(), card.task(), card.summary(),
                card.source(), card.license(), card.tags());
        log(actor, dataset, revision, "create", card.slug());
        return dataset;
    }

    void update(Actor actor, long revision, Card card) {
        var rev = lock(revision, actor, "DRAFT");
        check(card.slug() == null || card.slug().equals(rev.get("slug")), "数据集标识不可变更");
        db.update("""
                UPDATE revision SET title=?,modality=?,task=?,summary=?,source=?,license=?,tags=?,
                updated_at=clock_timestamp() WHERE id=?
                """, card.title(), card.modality(), card.task(), card.summary(), card.source(),
                card.license(), card.tags(), revision);
        log(actor, (long)rev.get("dataset_id"), revision, "edit", card.title());
    }

    void transition(Actor actor, long id, String action, String note) {
        boolean editorial = action.equals("submit") || action.equals("fork");
        actor.require(editorial ? "editor" : "reviewer");
        var rev = lock(id, actor, switch (action) {
            case "fork" -> "PUBLISHED";
            case "submit" -> "DRAFT";
            default -> "REVIEW";
        });
        long dataset = (long)rev.get("dataset_id");
        if (action.equals("fork")) {
            long last = db.queryForObject("SELECT max(number) FROM revision WHERE dataset_id=?", Long.class, dataset);
            if (last != (int)rev.get("number")) throw new ApiError(409, "只能从最新发布版本派生草稿");
            long draft = db.queryForObject("""
                    INSERT INTO revision(dataset_id,number,title,modality,task,summary,source,license,tags)
                    SELECT dataset_id,number+1,title,modality,task,summary,source,license,tags FROM revision
                    WHERE id=? RETURNING id
                    """, Long.class, id);
            db.update("""
                    INSERT INTO revision_file SELECT ?,asset_id,filename,subset,split
                    FROM revision_file WHERE revision_id=?
                    """, draft, id);
            log(actor, dataset, draft, action, "来自 v" + last);
            return;
        }
        String next = switch (action) {
            case "submit" -> "REVIEW";
            case "publish" -> "PUBLISHED";
            case "reject" -> "DRAFT";
            default -> throw new ApiError(400, "操作无效");
        };
        if (action.equals("reject")) check(!note.isBlank(), "请输入退回原因");
        else verify(rev);
        db.update("UPDATE revision SET state=?,note=?,updated_at=clock_timestamp() WHERE id=?", next,note,id);
        log(actor, dataset, id, action, note);
    }
}
