package org.example.kickstartergateway.controller;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@RequestMapping("/bff")
public class BffController {

    @GetMapping("/csrf")
    public Mono<Map<String, String>> csrf(ServerWebExchange exchange) {
        Mono<CsrfToken> csrfToken = exchange.getAttribute(CsrfToken.class.getName());
        if (csrfToken == null) {
            return Mono.just(Map.of());
        }
        return csrfToken.map(token -> Map.of(
                "headerName", token.getHeaderName(),
                "parameterName", token.getParameterName(),
                "token", token.getToken()
        ));
    }

    @GetMapping("/me")
    public Mono<Map<String, String>> me(Authentication authentication) {
        if (authentication == null) {
            return Mono.just(Map.of("name", "anonymous"));
        }
        String name;
        Object principal = authentication.getPrincipal();
        if (principal instanceof OidcUser oidcUser) {
            name = oidcUser.getPreferredUsername() != null ? oidcUser.getPreferredUsername() : oidcUser.getName();
        } else {
            name = authentication.getName();
        }
        return Mono.just(Map.of("name", name != null ? name : "anonymous"));
    }
}
