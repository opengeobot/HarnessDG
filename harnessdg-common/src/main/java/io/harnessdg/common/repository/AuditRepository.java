package io.harnessdg.common.repository;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AuditRepository {
    private final JdbcTemplate db;

    public AuditRepository(JdbcTemplate db) {
        this.db = db;
    }

    public void insertEvent(Long workspaceId, Long datasetId, Long revisionId,
                            Long actorId, String actorName, String clientType,
                            String action, String resourceType, String resourceId,
                            UUID taskId, String outcome, String requestId,
                            String detail, String metaJson) {
        db.update("""
                INSERT INTO audit_event(
                    workspace_id, dataset_id, revision_id, actor_id, actor, client_type,
                    action, resource_type, resource_id, task_id, outcome, request_id, detail, meta
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
                """,
                workspaceId, datasetId, revisionId, actorId, actorName, clientType,
                action, resourceType, resourceId, taskId, outcome, requestId, detail, metaJson);
    }
}
