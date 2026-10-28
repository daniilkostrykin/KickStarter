package org.example.kickstarterrest.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.springframework.security.oauth2.client.web.client.RequestAttributeClientRegistrationIdResolver.clientRegistrationId;
import static org.springframework.security.oauth2.client.web.client.RequestAttributePrincipalResolver.principal;

@Service
@Profile("!session-auth")
public class AuditClient {
    private static final Logger log = LoggerFactory.getLogger(AuditClient.class);
    private final RestClient auditRestClient;

    public AuditClient(RestClient auditRestClient) {
        this.auditRestClient = auditRestClient;
    }

    public ProjectAuditResponse getProjectAudit(Long projectId) {
        log.info("Calling audit-service for projectId={}", projectId);
        return auditRestClient.get()
                .uri("/internal/audit/projects/{projectId}", projectId)
                .attributes(clientRegistrationId("audit"))
                .attributes(principal("kickstarter-rest"))
                .retrieve()
                .body(ProjectAuditResponse.class);
    }

    public record ProjectAuditResponse(Long projectId, List<String> events) {}
}
