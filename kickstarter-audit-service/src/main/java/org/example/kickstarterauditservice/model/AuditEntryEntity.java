package org.example.kickstarterauditservice.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "audit_entries")
public class AuditEntryEntity {

    @Id
    private UUID id;

    @Column(name = "event_type", nullable = false, length = 120)
    private String eventType;

    @Column(nullable = false, length = 120)
    private String source;

    @Column(nullable = false, columnDefinition = "text")
    private String description;

    @Column(name = "event_occurred_at", nullable = false)
    private Instant eventOccurredAt;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    @Column(nullable = false, columnDefinition = "text")
    private String payload;

    protected AuditEntryEntity() {
    }

    public AuditEntryEntity(UUID id,
                            String eventType,
                            String source,
                            String description,
                            Instant eventOccurredAt,
                            Instant receivedAt,
                            String payload) {
        this.id = id;
        this.eventType = eventType;
        this.source = source;
        this.description = description;
        this.eventOccurredAt = eventOccurredAt;
        this.receivedAt = receivedAt;
        this.payload = payload;
    }

    public UUID getId() {
        return id;
    }

    public String getEventType() {
        return eventType;
    }

    public String getSource() {
        return source;
    }

    public String getDescription() {
        return description;
    }

    public Instant getEventOccurredAt() {
        return eventOccurredAt;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }

    public String getPayload() {
        return payload;
    }
}
