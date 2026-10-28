package org.example.kickstarterauditservice.controller;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/internal/audit")
public class InternalAuditController {

    @GetMapping("/projects/{projectId}")
    @PreAuthorize("hasRole('SERVICE')")
    public ProjectAuditResponse getProjectAudit(@PathVariable Long projectId) {
        return new ProjectAuditResponse(projectId, List.of("PROJECT_CREATED", "PROJECT_AUDITED"));
    }

    public record ProjectAuditResponse(Long projectId, List<String> events) {}
}
