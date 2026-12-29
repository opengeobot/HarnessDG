package io.harnessdg.common.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.repository.AuditRepository;
import io.harnessdg.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
public class AuditService {
    private final AuditRepository auditRepository;
    private final ObjectMapper mapper;

    public AuditService(AuditRepository auditRepository, ObjectMapper mapper) {
        this.auditRepository = auditRepository;
        this.mapper = mapper;
    }

    public String currentRequestId() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            HttpServletRequest req = sra.getRequest();
            return Objects.toString(req.getAttribute(RequestIdFilter.ATTR), "");
        }
        return "";
    }

    public void record(Long workspaceId, Long datasetId, Long revisionId, Principal actor,
                       String action, String resourceType, String resourceId,
                       UUID taskId, String outcome, String detail, Map<String, Object> meta) {
        recordRaw(
                workspaceId, datasetId, revisionId,
                (actor == null || actor.userId() <= 0) ? null : actor.userId(),
                actor == null ? "anonymous" : actor.username(),
                actor == null ? "WEB" : actor.clientType(),
                action, resourceType, resourceId == null ? "" : resourceId,
                taskId, outcome == null ? "SUCCESS" : outcome,
                detail == null ? "" : detail,
                meta
        );
    }

    public void recordRaw(Long workspaceId, Long datasetId, Long revisionId,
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
        auditRepository.insertEvent(
                workspaceId, datasetId, revisionId, actorId,
                actorName == null ? "system" : actorName,
                clientType == null ? "WEB" : clientType,
                action, resourceType == null ? "system" : resourceType,
                resourceId == null ? "" : resourceId,
                taskId, outcome == null ? "SUCCESS" : outcome,
                currentRequestId(), safeDetail, metaJson);
    }
}
