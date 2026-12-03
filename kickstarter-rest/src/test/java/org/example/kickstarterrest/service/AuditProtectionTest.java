package org.example.kickstarterrest.service;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.kickstarterrest.config.AuditSettings;
import org.example.kickstarterrest.config.ResilienceSettings;
import org.example.kickstarterrest.service.AuditClient.ProjectAuditResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditProtectionTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Long projectId = 1L;

    private AuditProtection protection(int capacity, int permits) {
        var settings = new AuditSettings(
                "http://localhost:8666",
                Duration.ofMillis(200),
                Duration.ofMillis(800),
                Duration.ofMillis(2600),
                Duration.ofMillis(100),
                2,
                Duration.ZERO,
                Duration.ZERO,
                0.0
        );
        var retry = new AuditRetry(settings, registry, System::nanoTime,
                new RetryDelay(settings, Clock.systemUTC(), () -> 0.5));
        return new AuditProtection(retry, new ResilienceSettings(10, 5, 50,
                Duration.ofSeconds(10), 2, capacity, permits, Duration.ofHours(1)), registry);
    }

    private ProjectAuditResponse success() {
        return new ProjectAuditResponse(projectId, List.of("PROJECT_CREATED"));
    }

    @Test
    void opensAfterFiveLogicalFailuresAndDoesNotCallDependencyWhileOpen() {
        var guard = protection(4, 100);
        var attempts = new AtomicInteger();
        for (int i = 0; i < 5; i++) {
            var response = guard.execute(projectId, () -> {
                attempts.incrementAndGet();
                throw new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE);
            });
            assertThat(response.degraded()).isTrue();
            assertThat(response.reason()).isEqualTo("DEPENDENCY_UNAVAILABLE");
        }
        assertThat(attempts).hasValue(10);
        assertThat(guard.breaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(5);
        assertThat(guard.breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        var blocked = guard.execute(projectId, () -> {
            attempts.incrementAndGet();
            return success();
        });
        assertThat(blocked.reason()).isEqualTo("CIRCUIT_OPEN");
        assertThat(blocked.events()).isEmpty();
        assertThat(attempts).hasValue(10);
        assertThat(registry.get("kickstarter.audit.breaker.state").tag("state", "open").gauge().value()).isOne();
    }

    @Test
    void twoSuccessfulProbesCloseBreakerAndNormalResultsAreNotDegraded() {
        var guard = protection(4, 100);
        guard.breaker().transitionToOpenState();
        guard.breaker().transitionToHalfOpenState();
        assertThat(guard.execute(projectId, this::success).degraded()).isFalse();
        assertThat(guard.breaker().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(guard.execute(projectId, this::success).degraded()).isFalse();
        assertThat(guard.breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void failedProbeReopensBreakerAfterProbeSample() {
        var guard = protection(4, 100);
        guard.breaker().transitionToOpenState();
        guard.breaker().transitionToHalfOpenState();
        guard.execute(projectId, () -> {
            throw new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE);
        });
        guard.execute(projectId, this::success);
        assertThat(guard.breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 409, 422})
    void requestErrorsAreNotSuccessfulFallbacksOrBreakerFailures(int status) {
        var guard = protection(4, 100);
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> guard.execute(projectId, () -> {
                throw new HttpClientErrorException(HttpStatus.valueOf(status));
            })).isInstanceOf(HttpClientErrorException.class);
        }
        assertThat(guard.breaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(guard.breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(registry.get("kickstarter.audit.results").tag("outcome", "success").counter().count()).isZero();
    }

    @Test
    void saturationRejectsLocallyReleasesSlotsAndDoesNotPoisonBreaker() throws Exception {
        var guard = protection(2, 100);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<ProjectAuditResponse> task = () -> guard.execute(projectId, () -> {
                entered.countDown();
                try {
                    if (!release.await(2, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test release timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return success();
            });
            var a = pool.submit(task);
            var b = pool.submit(task);
            try {
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                var rejected = guard.execute(projectId, () -> {
                    throw new AssertionError("network must not run");
                });
                assertThat(rejected.reason()).isEqualTo("CAPACITY_LIMIT");
                assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isZero();
                assertThat(guard.breaker().getMetrics().getNumberOfFailedCalls()).isZero();
            } finally {
                release.countDown();
            }
            assertThat(a.get(2, TimeUnit.SECONDS).degraded()).isFalse();
            assertThat(b.get(2, TimeUnit.SECONDS).degraded()).isFalse();
        } finally {
            pool.shutdownNow();
        }
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
        assertThat(guard.execute(projectId, this::success).degraded()).isFalse();
    }

    @Test
    void rateRejectionDoesNotUseBulkheadOrRetryAndIsMeasured() {
        var guard = protection(2, 2);
        guard.execute(projectId, this::success);
        guard.execute(projectId, this::success);
        var result = guard.execute(projectId, () -> {
            throw new AssertionError("network must not run");
        });
        assertThat(result.reason()).isEqualTo("RATE_LIMIT");
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
        assertThat(guard.breaker().getMetrics().getNumberOfBufferedCalls()).isEqualTo(2);
        assertThat(registry.get("kickstarter.audit.results").tag("outcome", "RATE_LIMIT").counter().count()).isOne();
        assertThat(registry.get("kickstarter.audit.retries").counter().count()).isZero();
    }

    @Test
    void timeoutHasStableReasonAndDoesNotInventEvents() {
        var guard = protection(4, 100);
        var result = guard.execute(projectId, () -> {
            throw new ResourceAccessException("read", new HttpTimeoutException("timed out"));
        });
        assertThat(result.projectId()).isEqualTo(projectId);
        assertThat(result.degraded()).isTrue();
        assertThat(result.reason()).isEqualTo("DEPENDENCY_TIMEOUT");
        assertThat(result.events()).isEmpty();
    }

    @Test
    void deterministicApplicationDefectIsNotHiddenByFallback() {
        var guard = protection(4, 100);
        assertThatThrownBy(() -> guard.execute(projectId, () -> {
            throw new IllegalArgumentException("bug");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThat(guard.breaker().getMetrics().getNumberOfBufferedCalls()).isZero();
    }
}
