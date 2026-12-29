package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
class AuditService {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    AuditService(JdbcTemplate db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    String currentRequestId() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            HttpServletRequest req = sra.getRequest();
            return Objects.toString(req.getAttribute(RequestIdFilter.ATTR), "");
        }
        return "";
    }

    void record(Long workspaceId, Long datasetId, Long revisionId, Principal actor,
                String action, String resourceType, String resourceId,
                UUID taskId, String outcome, String detail, Map<String, Object> meta) {
        recordRaw(
                workspaceId, datasetId, revisionId,
                actor == null ? null : actor.userId(),
                actor == null ? "anonymous" : actor.username(),
                actor == null ? "WEB" : actor.clientType(),
                action, resourceType, resourceId == null ? "" : resourceId,
                taskId, outcome == null ? "SUCCESS" : outcome,
                detail == null ? "" : detail,
                meta
        );
    }

    void recordRaw(Long workspaceId, Long datasetId, Long revisionId,
                   Long actorId, String actorName, String clientType,
                   String action, String resourceType, String resourceId,
                   UUID taskId, String outcome, String detail, Map<String, Object> meta) {
        String metaJson = "{}";
        if (meta != null && !meta.isEmpty()) {
            try {
                metaJson = mapper.writeValueAsString(meta);
            } catch (Exception ignored) {
                metaJson = "{}";
            }
        }
        String safeDetail = detail == null ? "" : (detail.length() > 500 ? detail.substring(0, 500) : detail);
        db.update("""
                INSERT INTO audit_event(
                    workspace_id, dataset_id, revision_id, actor_id, actor, client_type,
                    action, resource_type, resource_id, task_id, outcome, request_id, detail, meta
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
                """,
                workspaceId, datasetId, revisionId, actorId,
                actorName == null ? "system" : actorName,
                clientType == null ? "WEB" : clientType,
                action, resourceType == null ? "system" : resourceType,
                resourceId == null ? "" : resourceId,
                taskId, outcome == null ? "SUCCESS" : outcome,
                currentRequestId(), safeDetail, metaJson
        );
    }
}
