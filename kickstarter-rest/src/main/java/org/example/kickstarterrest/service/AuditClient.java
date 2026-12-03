package org.example.kickstarterrest.service;

import org.example.kickstarterrest.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;

@Service
@Profile("!session-auth")
public class AuditClient {
    private static final Logger log = LoggerFactory.getLogger(AuditClient.class);
    private final RestClient auditRestClient;
    private final AuditProtection protection;
    private final OAuth2AuthorizedClientManager clients;

    public AuditClient(RestClient auditRestClient, AuditProtection protection, OAuth2AuthorizedClientManager clients) {
        this.auditRestClient = auditRestClient;
        this.protection = protection;
        this.clients = clients;
    }

    public ProjectAuditResponse getProjectAudit(Long projectId) {
        log.info("Calling audit-service for projectId={}", projectId);
        try {
            // Получение/обновление токена не повторяется вместе с бизнес-GET.
            var client = clients.authorize(OAuth2AuthorizeRequest.withClientRegistrationId("audit")
                    .principal("kickstarter-rest").build());
            if (client == null) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "Не удалось получить сервисную идентичность");
            }
            return protection.execute(projectId, () -> {
                var response = auditRestClient.get()
                        .uri("/internal/audit/projects/{projectId}", projectId)
                        .headers(headers -> headers.setBearerAuth(client.getAccessToken().getTokenValue()))
                        .retrieve()
                        .body(AuditPayload.class);
                if (response == null) {
                    throw new ApiException(HttpStatus.BAD_GATEWAY, "Пустой ответ сервиса аудита");
                }
                if (!projectId.equals(response.projectId())) {
                    throw new ApiException(HttpStatus.BAD_GATEWAY, "Ответ аудита относится к другому проекту");
                }
                return new ProjectAuditResponse(response.projectId(), response.events());
            });
        } catch (TimeBudget.Exhausted exhausted) {
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, exhausted.getMessage());
        } catch (RestClientException | OAuth2AuthorizationException failure) {
            String result = HttpFailures.result(failure);
            log.atWarn().addKeyValue("event", "audit.unavailable")
                    .addKeyValue("outcome", result).log("Сервис аудита недоступен");
            throw new ApiException(result.equals("timeout") ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY,
                    "Сервис аудита недоступен; причина: " + result);
        }
    }

    public record ProjectAuditResponse(Long projectId, List<String> events, boolean degraded, String reason) {
        public ProjectAuditResponse(Long projectId, List<String> events) {
            this(projectId, events, false, null);
        }
    }
}
