package org.example.kickstarterauditservice.controller;

import org.example.kickstarterauditservice.service.AuditMetricService;
import org.example.kickstarterauditservice.service.DiagnosticMode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/internal/audit")
public class InternalAuditController {

    private final AuditMetricService auditMetricService;
    private final DiagnosticMode diagnostics;

    public InternalAuditController(AuditMetricService auditMetricService, DiagnosticMode diagnostics) {
        this.auditMetricService = auditMetricService;
        this.diagnostics = diagnostics;
    }

    @GetMapping("/projects/{projectId}")
    @PreAuthorize("hasRole('SERVICE')")
    public ProjectAuditResponse getProjectAudit(@PathVariable Long projectId) {
        return auditMetricService.processProjectAudit(projectId);
    }

    @PutMapping("/admin/failure-mode")
    @PreAuthorize("hasRole('OPERATOR')")
    public DiagnosticMode.Setting changeMode(@RequestParam DiagnosticMode.Mode mode,
                                             @RequestParam(defaultValue = "90") int seconds) {
        return diagnostics.change(mode, seconds);
    }

    @GetMapping("/admin/failure-mode")
    @PreAuthorize("hasRole('OPERATOR')")
    public DiagnosticMode.Setting currentMode() {
        return diagnostics.current();
    }

    @GetMapping("/admin/info")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, String> info() {
        return Map.of("service", "kickstarter-audit-service", "status", "ok");
    }

    public record ProjectAuditResponse(Long projectId, List<String> events) {}
}
