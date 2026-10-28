package org.example.kickstarterauditservice.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.example.kickstarterauditservice.controller.InternalAuditController.ProjectAuditResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class AuditMetricService {
    private static final Logger log = LoggerFactory.getLogger(AuditMetricService.class);
    private final DiagnosticMode diagnostics;
    private final MeterRegistry registry;
    private final AtomicInteger active = new AtomicInteger();
    private final Map<String, Counter> requests;
    private final Map<String, Timer> durations;

    public AuditMetricService(DiagnosticMode diagnostics, MeterRegistry registry) {
        this.diagnostics = diagnostics;
        this.registry = registry;
        requests = Map.of(
                "success", registry.counter("audit.requests", "result", "success"),
                "failure", registry.counter("audit.requests", "result", "failure"));
        durations = Map.of("success", timer("success"), "failure", timer("failure"));
        Gauge.builder("audit.active", active, AtomicInteger::get)
                .description("Currently executing audit operations")
                .register(registry);
    }

    private Timer timer(String result) {
        return Timer.builder("audit.processing")
                .description("Audit processing time, excluding HTTP and authentication")
                .tag("result", result)
                .serviceLevelObjectives(Duration.ofMillis(500), Duration.ofSeconds(1))
                .publishPercentileHistogram()
                .register(registry);
    }

    public ProjectAuditResponse processProjectAudit(Long projectId) {
        active.incrementAndGet();
        Timer.Sample sample = Timer.start(registry);
        String result = "failure";
        try {
            diagnostics.beforeCall();
            ProjectAuditResponse response = new ProjectAuditResponse(
                    projectId, List.of("PROJECT_CREATED", "PROJECT_AUDITED"));
            result = "success";
            log.atInfo().addKeyValue("event", "audit.completed")
                    .addKeyValue("outcome", result).log("Audit completed");
            return response;
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("event", "audit.failed")
                    .addKeyValue("outcome", result)
                    .addKeyValue("failureType", failure.getClass().getSimpleName())
                    .log("Audit failed");
            throw failure;
        } finally {
            sample.stop(durations.get(result));
            requests.get(result).increment();
            active.decrementAndGet();
        }
    }
}
