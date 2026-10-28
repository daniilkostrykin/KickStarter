package org.example.kickstarterrest.controllers;

import org.example.kickstarterrest.service.AuditClient;
import org.example.kickstarterrest.service.ProjectService;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("!session-auth")
@RequestMapping("/api/projects")
public class ProjectAuditController {

    private final ProjectService projectService;
    private final AuditClient auditClient;

    public ProjectAuditController(ProjectService projectService, AuditClient auditClient) {
        this.projectService = projectService;
        this.auditClient = auditClient;
    }

    @GetMapping("/{id}/audit")
    @PreAuthorize("hasAnyRole('BACKER', 'CREATOR', 'ADMIN')")
    public AuditClient.ProjectAuditResponse getProjectAudit(@PathVariable Long id) {
        projectService.findById(id);
        return auditClient.getProjectAudit(id);
    }
}
