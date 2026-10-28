package org.example.kickstarterauditservice;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.kickstarterauditservice.service.AuditMetricService;
import org.example.kickstarterauditservice.service.DiagnosticMode;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditMetricServiceTest {
    @Test
    void completedAndFailedCallsHaveBoundedTagsAndReleaseActiveGauge() {
        var registry = new SimpleMeterRegistry();
        try {
            var mode = new DiagnosticMode();
            var service = new AuditMetricService(mode, registry);
            for (int i = 0; i < 5; i++) {
                service.processProjectAudit((long) (i + 1));
            }
            mode.change(DiagnosticMode.Mode.FAIL, 30);
            assertThatThrownBy(() -> service.processProjectAudit(999L))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(registry.get("audit.requests").tag("result", "success").counter().count())
                    .isEqualTo(5);
            assertThat(registry.get("audit.requests").tag("result", "failure").counter().count())
                    .isEqualTo(1);
            assertThat(registry.get("audit.processing").tag("result", "failure").timer().count())
                    .isEqualTo(1);
            assertThat(registry.get("audit.active").gauge().value()).isZero();
            assertThat(registry.getMeters()).allSatisfy(meter ->
                    assertThat(meter.getId().getTags()).allSatisfy(tag -> {
                        assertThat(tag.getKey()).isIn("result", "le");
                        if (tag.getKey().equals("result")) {
                            assertThat(tag.getValue()).isIn("success", "failure");
                        } else {
                            assertThat(tag.getValue()).isIn("0.5", "1");
                        }
                    }));
        } finally {
            registry.close();
        }
    }
}
