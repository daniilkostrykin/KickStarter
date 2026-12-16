package org.example.kickstarterrest.event;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.example.kickstartereventscontract.RoutingKeys;
import org.example.kickstarterrest.entity.OutboxEventEntity;
import org.example.kickstarterrest.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxEventRepository repository;
    private final RabbitTemplate rabbit;
    private final ObservationRegistry observations;
    private final MeterRegistry meters;
    private final AtomicLong pendingCount = new AtomicLong(-1);
    private final AtomicReference<Instant> oldestPending = new AtomicReference<>();

    public OutboxRelay(OutboxEventRepository repository,
                       RabbitTemplate rabbit,
                       ObservationRegistry observations,
                       MeterRegistry meters) {
        this.repository = repository;
        this.rabbit = rabbit;
        this.observations = observations;
        this.meters = meters;

        Gauge.builder("kickstarter.outbox.pending", pendingCount,
                        value -> value.get() < 0 ? Double.NaN : value.get())
                .register(meters);
        Gauge.builder("kickstarter.outbox.oldest.age", oldestPending, value -> {
            if (pendingCount.get() < 0) {
                return Double.NaN;
            }
            Instant oldest = value.get();
            return oldest == null ? 0 : Math.max(0, Duration.between(oldest, Instant.now()).toMillis() / 1000.0);
        }).baseUnit("seconds").register(meters);
    }

    @Scheduled(fixedDelayString = "${app.outbox.fixed-delay:1000}")
    public void publishBatch() {
        for (OutboxEventEntity event : repository.pending(Instant.now())) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            Observation.createNotStarted("outbox.publish", observations)
                    .observe(() -> publishOne(event.getId()));
        }
        oldestPending.set(repository.oldestPending());
        pendingCount.set(repository.countByPublishedAtIsNull());
    }

    /**
     * Публикует одно событие из Outbox вне транзакции БД, чтобы не удерживать соединения.
     * Использует Publisher Confirms + mandatory returns; при сбое интервал повтора растёт экспоненциально (1..30 с).
     */
    public void publishOne(UUID eventId) {
        OutboxEventEntity event = repository.findById(eventId).orElseThrow();
        if (event.getPublishedAt() != null) {
            return;
        }
        long delaySeconds = Math.min(30, 1L << Math.min(event.getAttemptCount(), 5));
        if (repository.beginAttempt(eventId, Instant.now().plusSeconds(delaySeconds)) == 0) {
            return;
        }
        try {
            CorrelationData correlation = new CorrelationData(eventId.toString());
            MessageProperties properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setContentEncoding(StandardCharsets.UTF_8.name());
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId(eventId.toString());
            Message message = new Message(event.getPayload().getBytes(StandardCharsets.UTF_8), properties);

            rabbit.send(RoutingKeys.EXCHANGE, event.getRoutingKey(), message, correlation);

            var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (!confirm.ack() || correlation.getReturned() != null) {
                throw new IllegalStateException("Публикация не подтверждена или сообщение возвращено брокером");
            }
            repository.markPublished(eventId, Instant.now());
            meters.counter("kickstarter.outbox.publications", "result", "confirmed").increment();
            log.atInfo()
                    .addKeyValue("event", "outbox.published")
                    .addKeyValue("eventId", eventId)
                    .addKeyValue("routingKey", event.getRoutingKey())
                    .log("Брокер подтвердил публикацию");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            meters.counter("kickstarter.outbox.publications", "result", "retry").increment();
            log.atWarn()
                    .addKeyValue("event", "outbox.retry")
                    .addKeyValue("eventId", eventId)
                    .addKeyValue("failureType", failure.getClass().getSimpleName())
                    .addKeyValue("nextDelaySeconds", delaySeconds)
                    .log("Публикация будет повторена");
        }
    }
}
