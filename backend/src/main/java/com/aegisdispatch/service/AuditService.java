package com.aegisdispatch.service;

import com.aegisdispatch.model.AuditLog;
import com.aegisdispatch.repository.AuditLogRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
public class AuditService {

    private final AuditLogRepository repo;

    public AuditService(AuditLogRepository repo) {
        this.repo = repo;
    }

    public void log(String actor, String action, String type, UUID id, String previous, String next, String metadata) {
        logSecurity(null, actor, action, type, id, id != null ? id.toString() : null, null, previous, next, metadata);
    }

    public void logSecurity(
            UUID actorId,
            String actor,
            String action,
            String entityType,
            UUID entityId,
            String target,
            String ip,
            String previousState,
            String newState,
            String metadata
    ) {
        AuditLog a = new AuditLog();
        a.setActorId(actorId);
        a.setActor(actor != null ? actor : "system");
        a.setAction(action);
        a.setEntityType(entityType);
        a.setEntityId(entityId);
        a.setTarget(target);
        a.setIp(ip);
        a.setPreviousState(previousState);
        a.setNewState(newState);
        a.setMetadata(metadata);
        a.setCreatedAt(Instant.now());
        repo.save(a);
    }
}
