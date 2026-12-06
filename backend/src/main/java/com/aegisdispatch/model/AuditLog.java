package com.aegisdispatch.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "audit_logs")
public class AuditLog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "actor_id")
    private UUID actorId;

    private String actor;
    private String action;

    @Column(name = "entity_type")
    private String entityType;

    @Column(name = "entity_id")
    private UUID entityId;

    private String target;

    @Column(name = "previous_state")
    private String previousState;

    @Column(name = "new_state")
    private String newState;

    private String ip;
    private String metadata;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public UUID getActorId() { return actorId; }
    public void setActorId(UUID actorId) { this.actorId = actorId; }
    public String getActor() { return actor; }
    public void setActor(String v) { actor = v; }
    public String getAction() { return action; }
    public void setAction(String v) { action = v; }
    public String getEntityType() { return entityType; }
    public void setEntityType(String v) { entityType = v; }
    public UUID getEntityId() { return entityId; }
    public void setEntityId(UUID v) { entityId = v; }
    public String getTarget() { return target; }
    public void setTarget(String target) { this.target = target; }
    public String getPreviousState() { return previousState; }
    public void setPreviousState(String v) { previousState = v; }
    public String getNewState() { return newState; }
    public void setNewState(String v) { newState = v; }
    public String getIp() { return ip; }
    public void setIp(String ip) { this.ip = ip; }
    public String getMetadata() { return metadata; }
    public void setMetadata(String v) { metadata = v; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant v) { createdAt = v; }
}
