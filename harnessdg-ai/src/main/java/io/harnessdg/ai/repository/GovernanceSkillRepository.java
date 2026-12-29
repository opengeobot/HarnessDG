package io.harnessdg.ai.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class GovernanceSkillRepository {
    private final JdbcTemplate db;

    public GovernanceSkillRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<Map<String, Object>> listAccessibleSkills(long wid) {
        return db.queryForList("""
                SELECT s.*, w.name AS workspace_name, w.code AS workspace_code,
                       u.display_name AS creator_name
                FROM ai_governance_skill s
                JOIN workspace w ON w.id = s.workspace_id
                LEFT JOIN app_user u ON u.id = s.created_by
                WHERE (s.workspace_id = ? OR (s.visibility = 'PLATFORM' AND s.state = 'PUBLISHED'))
                ORDER BY (CASE WHEN s.state='PUBLISHED' THEN 0 WHEN s.state='DRAFT' THEN 1 ELSE 2 END),
                         s.usage_count DESC, s.updated_at DESC
                """, wid);
    }

    public List<Map<String, Object>> findAccessibleSkill(long sid, long wid) {
        return db.queryForList("""
                SELECT s.*, w.name AS workspace_name, w.code AS workspace_code,
                       u.display_name AS creator_name
                FROM ai_governance_skill s
                JOIN workspace w ON w.id = s.workspace_id
                LEFT JOIN app_user u ON u.id = s.created_by
                WHERE s.id = ? AND (s.workspace_id = ? OR (s.visibility = 'PLATFORM' AND s.state = 'PUBLISHED'))
                """, sid, wid);
    }

    public List<Map<String, Object>> findAccessibleSkillRaw(long sid, long wid) {
        return db.queryForList("""
                SELECT * FROM ai_governance_skill
                WHERE id = ? AND (workspace_id = ? OR (visibility = 'PLATFORM' AND state = 'PUBLISHED'))
                """, sid, wid);
    }

    public List<Map<String, Object>> listRecentJobsForSkill(long wid, long sid) {
        return db.queryForList("""
                SELECT j.id, j.code, j.name, j.job_type, j.state, j.created_at
                FROM ai_governance_job j
                WHERE j.workspace_id = ? AND j.skill_id = ?
                ORDER BY j.created_at DESC LIMIT 20
                """, wid, sid);
    }

    public int countSkillByCode(long wid, String code) {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM ai_governance_skill WHERE workspace_id=? AND code=?", Integer.class, wid, code);
        return n == null ? 0 : n;
    }

    public long insertSkill(long wid, String code, String name, String category, String mode,
                            String visibility, int version, String state, String tags, String summary,
                            String skillMd, String tplJson, String modalitiesJson, String etlStepsJson,
                            String recProvider, UUID sourceJobId, long actorId) {
        return db.queryForObject("""
                INSERT INTO ai_governance_skill(
                    workspace_id, code, name, category, applicable_mode, visibility, version, state,
                    tags, summary, skill_md, pipeline_template, supported_modalities, etl_steps_template,
                    recommended_provider, source_job_id, created_by, updated_by
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name, category, mode, visibility, version, state,
                tags, summary, skillMd, tplJson, modalitiesJson, etlStepsJson, recProvider, sourceJobId, actorId, actorId);
    }

    public Map<String, Object> lockSkill(long sid, long wid) {
        return db.queryForMap("SELECT * FROM ai_governance_skill WHERE id=? AND workspace_id=? FOR UPDATE", sid, wid);
    }

    public void updateSkill(long sid, String name, String category, String mode, String visibility,
                            int version, String tags, String summary, String skillMd, String tplJson,
                            String modalitiesJson, String etlStepsJson,
                            String recProvider, long actorId) {
        db.update("""
                UPDATE ai_governance_skill
                SET name=?, category=?, applicable_mode=?, visibility=?, version=?,
                    tags=?, summary=?, skill_md=?, pipeline_template=?::jsonb,
                    supported_modalities=?::jsonb, etl_steps_template=?::jsonb,
                    recommended_provider=?, updated_by=?, updated_at=now()
                WHERE id=?
                """, name, category, mode, visibility, version, tags, summary, skillMd, tplJson,
                modalitiesJson, etlStepsJson, recProvider, actorId, sid);
    }

    public void updateSkillState(long sid, String nextState, long actorId) {
        db.update("UPDATE ai_governance_skill SET state=?, updated_by=?, updated_at=now() WHERE id=?",
                nextState, actorId, sid);
    }

    public void unlinkSkillFromJobs(long sid) {
        db.update("UPDATE ai_governance_job SET skill_id=NULL WHERE skill_id=?", sid);
    }

    public void deleteSkill(long sid) {
        db.update("DELETE FROM ai_governance_skill WHERE id=?", sid);
    }

    public void incrementUsage(long sid) {
        db.update("UPDATE ai_governance_skill SET usage_count = usage_count + 1 WHERE id=?", sid);
    }
}
