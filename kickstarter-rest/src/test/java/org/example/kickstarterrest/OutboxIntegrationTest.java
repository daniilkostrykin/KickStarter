package org.example.kickstarterrest;

import org.example.kickstarterapicontract.dto.ProjectRequest;
import org.example.kickstartereventscontract.RoutingKeys;
import org.example.kickstarterrest.event.OutboxRelay;
import org.example.kickstarterrest.service.ProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {"management.server.port=0", "app.outbox.enabled=false"})
@ActiveProfiles("session-auth")
@Testcontainers(disabledWithoutDocker = true)
class OutboxIntegrationTest {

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
    ProjectService projects;

    @Autowired
    OutboxRelay relay;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager manager;

    private ProjectRequest request() {
        String title = "Outbox Project " + UUID.randomUUID().toString().substring(0, 8);
        return new ProjectRequest(
                title,
                "Transactional Outbox integration test",
                new BigDecimal("50000"),
                OffsetDateTime.now().plusDays(30),
                1L
        );
    }

    @Test
    void businessRowAndEventCommitTogether() {
        var project = projects.create(request());
        assertThat(jdbc.queryForObject(
                "select count(*) from outbox_events where payload::jsonb->'payload'->>'projectId'=?",
                Integer.class, project.getId().toString())).isOne();
    }

    @Test
    void outboxInsertFailureRollsBackBusinessRow() {
        var input = request();
        jdbc.execute("alter table outbox_events add constraint test_reject_outbox check (event_type <> 'project.created') not valid");
        try {
            assertThatThrownBy(() -> projects.create(input)).isInstanceOf(RuntimeException.class);
            assertThat(jdbc.queryForObject("select count(*) from projects where title=?",
                    Integer.class, input.title())).isZero();
        } finally {
            jdbc.execute("alter table outbox_events drop constraint test_reject_outbox");
        }
    }

    @Test
    void outerRollbackRemovesBothRows() {
        var input = request();
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            projects.create(input);
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("select count(*) from projects where title=?",
                Integer.class, input.title())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where payload::jsonb->'payload'->>'title'=?",
                Integer.class, input.title())).isZero();
    }

    @Test
    void mandatoryReturnRemainsPendingThenSameEventIsDelivered() {
        var project = projects.create(request());
        UUID eventId = jdbc.queryForObject(
                "select id from outbox_events where payload::jsonb->'payload'->>'projectId'=?",
                UUID.class, project.getId().toString());
        String key = "unbound." + UUID.randomUUID();
        jdbc.update("update outbox_events set routing_key=? where id=?", key, eventId);

        relay.publishOne(eventId);
        assertThat(jdbc.queryForObject("select published_at is null from outbox_events where id=?",
                Boolean.class, eventId)).isTrue();
        assertThat(jdbc.queryForObject("select attempt_count from outbox_events where id=?",
                Integer.class, eventId)).isOne();

        var admin = new RabbitAdmin(rabbit.getConnectionFactory());
        String queue = "test." + UUID.randomUUID();
        admin.declareQueue(new Queue(queue, true));
        admin.declareBinding(new Binding(queue, Binding.DestinationType.QUEUE,
                RoutingKeys.EXCHANGE, key, null));

        relay.publishOne(eventId);
        assertThat(jdbc.queryForObject("select published_at is not null from outbox_events where id=?",
                Boolean.class, eventId)).isTrue();
        Message delivered = rabbit.receive(queue, 5000);
        assertThat(delivered).isNotNull();
        assertThat(delivered.getMessageProperties().getMessageId()).isEqualTo(eventId.toString());
        assertThat(delivered.getMessageProperties().getReceivedDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
    }
}
