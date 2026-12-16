package org.example.kickstarterauditservice;

import io.micrometer.core.instrument.MeterRegistry;
import org.example.kickstarterauditservice.config.RabbitMQConfig;
import org.example.kickstarterauditservice.listener.AuditEventListener;
import org.example.kickstartereventscontract.EventEnvelope;
import org.example.kickstartereventscontract.ProjectEvent;
import org.example.kickstartereventscontract.RoutingKeys;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "management.server.port=0",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost/dummy-jwks"
})
@Testcontainers(disabledWithoutDocker = true)
class AuditDeliveryIntegrationTest {

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    static final RabbitMQContainer BROKER = new RabbitMQContainer("rabbitmq:4.0-management-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.username", DB::getUsername);
        r.add("spring.datasource.password", DB::getPassword);
        r.add("spring.rabbitmq.host", BROKER::getHost);
        r.add("spring.rabbitmq.port", () -> BROKER.getMappedPort(5672));
        r.add("spring.rabbitmq.username", () -> "guest");
        r.add("spring.rabbitmq.password", () -> "guest");
    }

    @Autowired
    AuditEventListener listener;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    JsonMapper jsonMapper;

    @Autowired
    MeterRegistry meters;

    private EventEnvelope<ProjectEvent> event() {
        var payload = new ProjectEvent.Created(
                42L,
                "Test Project",
                "Description",
                new BigDecimal("10000"),
                OffsetDateTime.now().plusDays(10),
                1L
        );
        return EventEnvelope.wrap(payload, "kickstarter-rest", RoutingKeys.PROJECT_CREATED);
    }

    private Message message(EventEnvelope<ProjectEvent> event) {
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        return new Message(jsonMapper.writeValueAsBytes(event), properties);
    }

    private int count(String table, String column, UUID id) {
        return jdbc.queryForObject("select count(*) from " + table + " where " + column + "=?", Integer.class, id);
    }

    private void await(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void duplicateBrokerDeliveriesProduceOneEffect() throws Exception {
        var event = event();
        UUID eventId = UUID.fromString(event.metadata().eventId());
        double duplicatesBefore = meters.counter("kickstarter.audit.events", "result", "duplicate").count();
        for (int i = 0; i < 3; i++) {
            rabbit.send(RoutingKeys.EXCHANGE, RoutingKeys.PROJECT_CREATED, message(event));
        }
        await(() -> count("audit_entries", "id", eventId) == 1);
        await(() -> meters.counter("kickstarter.audit.events", "result", "duplicate").count() >= duplicatesBefore + 2);
        assertThat(count("processed_messages", "event_id", eventId)).isOne();
    }

    @Test
    void concurrentDeliveriesAreClaimedAtomically() throws Exception {
        var event = event();
        UUID eventId = UUID.fromString(event.metadata().eventId());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await();
                listener.handleEvent(message(event));
                return true;
            });
            var b = pool.submit(() -> {
                start.await();
                listener.handleEvent(message(event));
                return true;
            });
            start.countDown();
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
        }
        assertThat(count("audit_entries", "id", eventId)).isOne();
        assertThat(count("processed_messages", "event_id", eventId)).isOne();
    }

    @Test
    void effectFailureRollsBackInboxAndAllowsLaterRetry() {
        var event = event();
        UUID eventId = UUID.fromString(event.metadata().eventId());
        jdbc.execute("alter table audit_entries add constraint test_reject_audit check (id <> '" + eventId + "')");
        try {
            assertThatThrownBy(() -> listener.handleEvent(message(event))).isInstanceOf(RuntimeException.class);
            assertThat(count("processed_messages", "event_id", eventId)).isZero();
        } finally {
            jdbc.execute("alter table audit_entries drop constraint test_reject_audit");
        }
        listener.handleEvent(message(event));
        assertThat(count("audit_entries", "id", eventId)).isOne();
    }

    @Test
    void unknownOptionalFieldIsAccepted() {
        var event = event();
        UUID eventId = UUID.fromString(event.metadata().eventId());
        String payload = jsonMapper.writeValueAsString(event);
        payload = payload.substring(0, payload.length() - 1) + ",\"optionalProducerField\":\"value\"}";
        listener.handleEvent(new Message(payload.getBytes(StandardCharsets.UTF_8), message(event).getMessageProperties()));
        assertThat(count("audit_entries", "id", eventId)).isOne();
    }

    @Test
    void invalidPayloadIsDeadLetteredWithoutInboxEffect() throws Exception {
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        rabbit.send(RoutingKeys.EXCHANGE, RoutingKeys.PROJECT_CREATED,
                new Message("{\"invalid\":true}".getBytes(StandardCharsets.UTF_8), properties));
        Message dead = rabbit.receive(RabbitMQConfig.AUDIT_DLQ, 15000);
        assertThat(dead).isNotNull();
        assertThat(dead.getMessageProperties().getHeaders()).containsKey("x-death");
    }
}
