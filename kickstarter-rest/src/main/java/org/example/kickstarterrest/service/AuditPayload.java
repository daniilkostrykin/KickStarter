package org.example.kickstarterrest.service;

import java.util.List;

// Контракт внутреннего сервиса аудита не содержит признаков деградации kickstarter-rest.
public record AuditPayload(Long projectId, List<String> events) {
    public AuditPayload {
        if (projectId == null || events == null) {
            throw new IllegalArgumentException("Неполный ответ сервиса аудита");
        }
        events = List.copyOf(events);
    }
}
