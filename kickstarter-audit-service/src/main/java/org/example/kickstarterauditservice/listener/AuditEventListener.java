package org.example.kickstarterauditservice.listener;

import io.micrometer.core.instrument.MeterRegistry;
import org.example.kickstarterauditservice.config.RabbitMQConfig;
import org.example.kickstarterauditservice.model.AuditEntry;
import org.example.kickstarterauditservice.model.AuditEntryEntity;
import org.example.kickstarterauditservice.repository.AuditEntryRepository;
import org.example.kickstarterauditservice.repository.ProcessedMessageRepository;
import org.example.kickstarterauditservice.storage.AuditStorage;
import org.example.kickstartereventscontract.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/**
 * Единый слушатель доменных событий из RabbitMQ с паттерном Transactional Inbox.
 *
 * Гарантирует локальную идемпотентность в PostgreSQL:
 * попытка захвата eventId в processed_messages (INSERT ... ON CONFLICT DO NOTHING)
 * и сохранение записи аудита выполняются в одной транзакции БД.
 */
@Component
public class AuditEventListener {

    private static final Logger log = LoggerFactory.getLogger(AuditEventListener.class);
    private static final int MAX_MESSAGE_BYTES = 65_536;

    private final AuditEntryRepository entries;
    private final ProcessedMessageRepository inbox;
    private final AuditStorage auditStorage;
    private final JsonMapper jsonMapper;
    private final MeterRegistry meters;

    public AuditEventListener(AuditEntryRepository entries,
                              ProcessedMessageRepository inbox,
                              AuditStorage auditStorage,
                              JsonMapper jsonMapper,
                              MeterRegistry meters) {
        this.entries = entries;
        this.inbox = inbox;
        this.auditStorage = auditStorage;
        this.jsonMapper = jsonMapper;
        this.meters = meters;
    }

    @Transactional
    @RabbitListener(queues = RabbitMQConfig.AUDIT_QUEUE, messageConverter = "")
    public void handleEvent(Message message) {
        meters.counter("kickstarter.audit.attempts").increment();

        if (!"application/json".equals(message.getMessageProperties().getContentType())
                || message.getBody().length > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("Ожидается JSON размером до 64 КиБ");
        }

        JsonNode root = jsonMapper.readTree(message.getBody());
        JsonNode metaNode = root.get("metadata");
        JsonNode payloadNode = root.get("payload");
        if (metaNode == null || metaNode.isNull() || payloadNode == null || payloadNode.isNull()) {
            throw new IllegalArgumentException("Отсутствуют обязательные секции metadata или payload");
        }

        EventMetadata metadata = jsonMapper.readerFor(EventMetadata.class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(metaNode);

        if (metadata.eventId() == null || metadata.eventId().isBlank()
                || metadata.eventType() == null || metadata.eventType().isBlank()
                || metadata.source() == null || metadata.source().isBlank()
                || metadata.timestamp() == null) {
            throw new IllegalArgumentException("Некорректные обязательные поля metadata");
        }

        UUID eventId = UUID.fromString(metadata.eventId());
        String description = buildDescription(metadata.eventType(), payloadNode);
        Instant receivedAt = Instant.now();

        boolean duplicate = inbox.claim(eventId, receivedAt) == 0;
        if (!duplicate) {
            entries.saveAndFlush(new AuditEntryEntity(
                    eventId,
                    metadata.eventType(),
                    metadata.source(),
                    description,
                    metadata.timestamp(),
                    receivedAt,
                    new String(message.getBody(), StandardCharsets.UTF_8)
            ));
        }

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("kickstarter.audit.events", "result", duplicate ? "duplicate" : "processed").increment();
                if (!duplicate) {
                    auditStorage.save(new AuditEntry(
                            0,
                            metadata.eventId(),
                            metadata.eventType(),
                            metadata.source(),
                            metadata.timestamp(),
                            receivedAt,
                            description
                    ));
                }
                log.atInfo()
                        .addKeyValue("event", duplicate ? "audit.duplicate" : "audit.committed")
                        .addKeyValue("eventId", eventId)
                        .addKeyValue("eventType", metadata.eventType())
                        .log(duplicate ? "Дубликат события пропущен" : "Событие сохранено в аудит");
            }
        });
    }

    private String buildDescription(String eventType, JsonNode payloadNode) {
        return switch (eventType) {
            case RoutingKeys.PROJECT_CREATED -> {
                ProjectEvent.Created e = readPayload(payloadNode, ProjectEvent.Created.class);
                if (e.projectId() == null || e.title() == null || e.title().isBlank()
                        || e.goal() == null || e.authorId() == null) {
                    throw new IllegalArgumentException("Отсутствуют обязательные поля события project.created");
                }
                yield String.format("Создан проект «%s» (цель: %s, автор id=%d)",
                        e.title(), e.goal(), e.authorId());
            }
            case RoutingKeys.PROJECT_UPDATED -> {
                ProjectEvent.Updated e = readPayload(payloadNode, ProjectEvent.Updated.class);
                if (e.projectId() == null || e.title() == null || e.title().isBlank()) {
                    throw new IllegalArgumentException("Отсутствуют обязательные поля события project.updated");
                }
                yield String.format("Обновлен проект id=%d «%s» (статус: %s, собрано: %s)",
                        e.projectId(), e.title(), e.status(), e.pledged());
            }
            case RoutingKeys.PROJECT_DELETED -> {
                ProjectEvent.Deleted e = readPayload(payloadNode, ProjectEvent.Deleted.class);
                if (e.projectId() == null) {
                    throw new IllegalArgumentException("Отсутствует projectId в событии project.deleted");
                }
                yield String.format("Удален проект id=%d «%s»", e.projectId(), e.title());
            }
            case RoutingKeys.PLEDGE_CREATED -> {
                PledgeEvent.Created e = readPayload(payloadNode, PledgeEvent.Created.class);
                yield String.format("Новый взнос id=%d на сумму %s (проект id=%d, статус: %s)",
                        e.pledgeId(), e.amount(), e.projectId(), e.status());
            }
            case RoutingKeys.REWARD_CREATED -> {
                RewardEvent.Created e = readPayload(payloadNode, RewardEvent.Created.class);
                yield String.format("Добавлена награда «%s» (от %s) для проекта id=%d",
                        e.title(), e.minPrice(), e.projectId());
            }
            case RoutingKeys.USER_CREATED -> {
                UserEvent.Created e = readPayload(payloadNode, UserEvent.Created.class);
                yield String.format("Зарегистрирован пользователь «%s» (email: %s)",
                        e.username(), e.email());
            }
            case "project.enriched" -> {
                long projectId = payloadNode.path("projectId").asLong(0);
                double successChance = payloadNode.path("successProbability").asDouble(0.0);
                yield String.format("Проект (ID: %d) прошел аналитику! Шанс на успешные сборы: %.1f%%",
                        projectId, successChance);
            }
            default -> throw new IllegalArgumentException("Неподдерживаемый тип события: " + eventType);
        };
    }

    private <T> T readPayload(JsonNode payloadNode, Class<T> type) {
        return jsonMapper.readerFor(type)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(payloadNode);
    }
}
