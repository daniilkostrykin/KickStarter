package org.example.kickstarterrest.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.kickstarterrest.config.AuditSettings;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientResponseException;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditRetryTest {

    private static AuditSettings settings() {
        return new AuditSettings(
                "http://localhost:8666",
                Duration.ofMillis(200),
                Duration.ofMillis(800),
                Duration.ofMillis(2600),
                Duration.ofMillis(100),
                2,
                Duration.ofMillis(10),
                Duration.ofMillis(100),
                0.0
        );
    }

    @Test
    void retriesOnceOnTimeoutAndSucceeds() {
        var registry = new SimpleMeterRegistry();
        var clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        var settings = settings();
        var retry = new AuditRetry(settings, registry, System::nanoTime, new RetryDelay(settings, clock, () -> 0.5));
        var calls = new AtomicInteger();

        String result = retry.execute(() -> {
            if (calls.incrementAndGet() == 1) {
                throw new RuntimeException(new HttpTimeoutException("timed out"));
            }
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(registry.counter("kickstarter.audit.retries").count()).isEqualTo(1.0);
        assertThat(registry.counter("kickstarter.audit.attempts", "result", "timeout").count()).isEqualTo(1.0);
        assertThat(registry.counter("kickstarter.audit.attempts", "result", "success").count()).isEqualTo(1.0);
        assertThat(registry.counter("kickstarter.audit.operations", "result", "success").count()).isEqualTo(1.0);
    }

    @Test
    void doesNotRetryOnNonRetryableClientError() {
        var registry = new SimpleMeterRegistry();
        var clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        var settings = settings();
        var retry = new AuditRetry(settings, registry, System::nanoTime, new RetryDelay(settings, clock, () -> 0.5));
        var calls = new AtomicInteger();

        assertThatThrownBy(() -> retry.execute(() -> {
            calls.incrementAndGet();
            throw new RestClientResponseException("bad", HttpStatus.BAD_REQUEST, "Bad Request",
                    HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        })).isInstanceOf(RestClientResponseException.class);

        assertThat(calls.get()).isEqualTo(1);
        assertThat(registry.counter("kickstarter.audit.retries").count()).isEqualTo(0.0);
        assertThat(registry.counter("kickstarter.audit.attempts", "result", "rejected").count()).isEqualTo(1.0);
        assertThat(registry.counter("kickstarter.audit.operations", "result", "failure").count()).isEqualTo(1.0);
    }

    @Test
    void rejectsRetryWhenRetryAfterExceedsBudget() {
        var registry = new SimpleMeterRegistry();
        var clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        var settings = settings();
        var ticker = new AtomicLong(1_000_000L);
        var retry = new AuditRetry(settings, registry, ticker::get, new RetryDelay(settings, clock, () -> 0.5));
        var calls = new AtomicInteger();

        var headers = new HttpHeaders();
        headers.set("Retry-After", "10");

        assertThatThrownBy(() -> retry.execute(() -> {
            calls.incrementAndGet();
            throw new RestClientResponseException("busy", HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                    headers, new byte[0], StandardCharsets.UTF_8);
        })).isInstanceOf(TimeBudget.Exhausted.class);

        assertThat(calls.get()).isEqualTo(1);
        assertThat(registry.counter("kickstarter.audit.retries").count()).isEqualTo(0.0);
        assertThat(registry.counter("kickstarter.audit.operations", "result", "budget_exhausted").count()).isEqualTo(1.0);
    }

    @Test
    void retriesOnConnectException() {
        var registry = new SimpleMeterRegistry();
        var clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        var settings = settings();
        var retry = new AuditRetry(settings, registry, System::nanoTime, new RetryDelay(settings, clock, () -> 0.5));
        var calls = new AtomicInteger();

        assertThatThrownBy(() -> retry.execute(() -> {
            calls.incrementAndGet();
            throw new RuntimeException(new ConnectException("refused"));
        })).isInstanceOf(RuntimeException.class);

        assertThat(calls.get()).isEqualTo(2);
        assertThat(registry.counter("kickstarter.audit.retries").count()).isEqualTo(1.0);
        assertThat(registry.counter("kickstarter.audit.attempts", "result", "connection").count()).isEqualTo(2.0);
        assertThat(registry.counter("kickstarter.audit.operations", "result", "failure").count()).isEqualTo(1.0);
    }
}
