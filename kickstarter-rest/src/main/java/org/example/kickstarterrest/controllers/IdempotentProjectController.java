package org.example.kickstarterrest.controllers;

import jakarta.validation.Valid;
import org.example.kickstarterapicontract.dto.ProjectRequest;
import org.example.kickstarterapicontract.dto.ProjectResponse;
import org.example.kickstarterrest.exception.ApiException;
import org.example.kickstarterrest.service.IdempotentProjectService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.UUID;

@RestController
public class IdempotentProjectController {
    private final IdempotentProjectService projects;

    public IdempotentProjectController(IdempotentProjectService projects) {
        this.projects = projects;
    }

    @PostMapping("/api/projects/idempotent")
    @PreAuthorize("hasAnyRole('CREATOR', 'ADMIN')")
    public ResponseEntity<ProjectResponse> create(Principal principal,
            @RequestHeader("Idempotency-Key") String rawKey,
            @Valid @RequestBody ProjectRequest request) {
        if (!rawKey.matches("(?i)^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Idempotency-Key должен быть полным UUID без кавычек");
        }
        String principalId = principal != null ? principal.getName() : null;
        if ((principalId == null || principalId.isBlank())
                && principal instanceof JwtAuthenticationToken jwt) {
            principalId = jwt.getToken().getClaimAsString("preferred_username");
            if (principalId == null || principalId.isBlank()) {
                principalId = jwt.getToken().getClaimAsString("azp");
            }
        }
        var result = projects.create(principalId, UUID.fromString(rawKey), request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotency-Replayed", Boolean.toString(result.replayed()))
                .body(result.project());
    }
}
