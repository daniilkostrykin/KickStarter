package org.example.kickstarterrest.event;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.kickstarterapicontract.dto.ProjectResponse;
import org.example.kickstartereventscontract.EventEnvelope;
import org.example.kickstartereventscontract.ProjectEvent;
import org.example.kickstartereventscontract.RoutingKeys;
import org.example.kickstarterrest.entity.OutboxEventEntity;
import org.example.kickstarterrest.repository.OutboxEventRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class ProjectEventPublisher {

    private static final String SOURCE = "kickstarter-rest";
    private final OutboxEventRepository outboxEventRepository;
    private final JsonMapper jsonMapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishCreated(ProjectResponse project) {
        var event = new ProjectEvent.Created(
                project.getId(),
                project.getTitle(),
                project.getDescription(),
                project.getGoal(),
                project.getDeadline(),
                project.getAuthorId()
        );
        append(RoutingKeys.PROJECT_CREATED, event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishUpdated(ProjectResponse project) {
        var event = new ProjectEvent.Updated(
                project.getId(),
                project.getTitle(),
                project.getPledged(),
                project.getStatus() != null ? project.getStatus() : "UNKNOWN"
        );
        append(RoutingKeys.PROJECT_UPDATED, event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishDeleted(Long projectId, String title) {
        var event = new ProjectEvent.Deleted(
                projectId,
                title
        );
        append(RoutingKeys.PROJECT_DELETED, event);
    }

    private void append(String routingKey, ProjectEvent event) {
        EventEnvelope<ProjectEvent> envelope = EventEnvelope.wrap(event, SOURCE, routingKey);
        UUID eventId = UUID.fromString(envelope.metadata().eventId());
        String payload = jsonMapper.writeValueAsString(envelope);
        outboxEventRepository.save(new OutboxEventEntity(
                eventId,
                routingKey,
                routingKey,
                payload,
                envelope.metadata().timestamp()
        ));
        log.info("Событие записано в Outbox: {} [eventId={}]", routingKey, eventId);
    }
}