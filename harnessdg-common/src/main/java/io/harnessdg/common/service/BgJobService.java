package io.harnessdg.common.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.repository.BgJobRepository;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BgJobService {
    private final BgJobRepository repo;
    private final ObjectMapper mapper;

    public BgJobService(BgJobRepository repo, ObjectMapper mapper) {
        this.repo = repo;
        this.mapper = mapper;
    }

    @Transactional
    public UUID enqueue(long workspaceId, Long datasetId, Long revisionId,
                        String jobType, String bizRefType, String bizRefId,
                        String idempotencyKey, int priority, Map<String, Object> payload,
                        int maxAttempts, Principal actor) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            var existing = repo.findByIdempotencyKey(workspaceId, jobType, idempotencyKey);
            if (!existing.isEmpty()) {
                return (UUID) existing.get(0).get("id");
            }
        }
        UUID id = UUID.randomUUID();
        String json = "{}";
        try {
            json = mapper.writeValueAsString(payload == null ? Map.of() : payload);
        } catch (Exception ex) {
            throw new ApiError(422, "INVALID_JOB_PAYLOAD", "作业载荷无法序列化：" + ex.getMessage());
        }
        Long actorUserId = actor == null ? null : actor.userId();
        Long actorTokenId = actor == null ? null : actor.actorTokenId();
        String actorLabel = actor == null ? "system" : actor.username();
        repo.insertQueued(id, workspaceId, datasetId, revisionId, jobType,
                bizRefType, bizRefId, idempotencyKey, priority, json,
                maxAttempts, actorUserId, actorTokenId, actorLabel);
        return id;
    }

    public Map<String, Object> getJob(long workspaceId, UUID jobId) {
        return repo.findById(workspaceId, jobId)
                .orElseThrow(() -> new ApiError(404, "JOB_NOT_FOUND", "找不到后台作业：" + jobId));
    }

    public List<Map<String, Object>> listJobs(long workspaceId, String jobType, String state, int limit, int offset) {
        return repo.list(workspaceId, jobType, state, limit, offset);
    }

    @Transactional
    public Map<String, Object> cancelJob(long workspaceId, UUID jobId) {
        var job = getJob(workspaceId, jobId);
        int changed = repo.requestCancel(workspaceId, jobId);
        if (changed == 0) {
            return job;
        }
        return getJob(workspaceId, jobId);
    }
}
