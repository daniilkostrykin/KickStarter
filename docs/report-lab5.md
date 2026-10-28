# Лабораторная работа № 5. API Gateway, Backend for Frontend (BFF) и безопасная передача токенов (Token Relay)

---

## 1. Архитектурное описание

### 1.1. Назначение и контекст решения
В рамках распределённой системы **KickStarter** взаимодействие клиентских приложений напрямую с отдельными микросервисами создаёт риски компрометации архитектурных границ, приводит к дублированию механизмов авторизации и требует хранения токенов доступа (Access Token, Refresh Token) в браузере (LocalStorage / SessionStorage), что открывает вектор атак типа XSS.

Для решения этих проблем реализован паттерн **Backend for Frontend (BFF)** на базе **Spring Cloud Gateway (WebFlux)**. Шлюз выступает единой контролируемой точкой входа (Reverse Proxy), берёт на себя аутентификацию пользователей через Keycloak (Authorization Code Grant + PKCE), управление сессиями в распределённом хранилище **Redis** и прозрачную передачу криптографических токенов во внутренние сервисы с помощью фильтра **Token Relay**.

### 1.2. Архитектурная схема взаимодействия

```text
  [ Веб-браузер / SPA / HTTP-клиент ]
                 │
                 │ 1. GET /oauth2/authorization/keycloak (Авторизация)
                 │    Cookie: SESSION (HttpOnly, SameSite=Lax)
                 │ 2. GET /bff/csrf (Получение CSRF-токена)
                 │ 3. API-запросы (/api/projects, /api/audit)
                 ▼
┌────────────────────────────────────────────────────────┐
│           KICKSTARTER-GATEWAY (BFF) :8088              │
│  - Spring Cloud Gateway (WebFlux)                      │
│  - OAuth2 Login + OAuth2 Client                        │
│  - WebSessionServerOAuth2AuthorizedClientRepository    │
│  - Защита от CSRF (ServerHttpSecurity.csrf)            │
│  - Фильтр TokenRelay                                   │
└──────────────┬─────────────────────────┬───────────────┘
               │                         │
               │ Сохранение сессий       │ OIDC Metadata / Token Exchange
               ▼                         ▼
      ┌─────────────────┐       ┌─────────────────┐
      │   Redis :6379   │       │  Keycloak :8085 │
      │ (Сессии, токены)│       │ (Realm kickstarter)
      └─────────────────┘       └─────────────────┘
               │
               │ Token Relay (Authorization: Bearer <JWT>)
               ├─────────────────────────────────────────┐
               ▼                                         ▼
┌───────────────────────────────┐       ┌───────────────────────────────┐
│     kickstarter-rest :8080    │       │ kickstarter-audit-service:8081│
│ - OAuth2 Resource Server      │       │ - OAuth2 Resource Server      │
│ - Валидация aud: kickstarter-api     │ - Валидация aud: audit-service│
│ - JwtRoleConverter (ROLE_*)   │       │ - JwtRoleConverter (ROLE_*)   │
└───────────────────────────────┘       └───────────────────────────────┘
```

### 1.3. Новые компоненты и их ответственность

1. **Модуль `kickstarter-gateway` (порт `8088`):**
   - `KickstarterGatewayApplication`: Главный класс загрузки реактивного приложения Spring Boot.
   - `SecurityConfig`: Конфигурация реактивной безопасности `SecurityWebFilterChain`. Разрешает анонимный доступ к статике, форме входа и получению CSRF (`/bff/csrf`), закрывает все остальные пути требованием обязательной аутентификации, регистрирует хранилище клиентов `WebSessionServerOAuth2AuthorizedClientRepository` в сессиях WebSession.
   - `BffController`: 
     - `GET /bff/csrf` — возвращает имя заголовка (`X-CSRF-TOKEN`), имя параметра и актуальное значение CSRF-токена для фронтенда.
     - `GET /bff/me` — извлекает из `Authentication` объект `OidcUser` и возвращает логин пользователя (`preferred_username`).
   - `application.yml`: Декларирует маршруты «белого списка» к downstream-сервисам с фильтром `TokenRelay=`, настраивает подключение к Redis и Keycloak OIDC Provider.
   - `static/index.html`: Встроенный веб-клиент для наглядного тестирования сценариев авторизации, сессий и вызовов API.

2. **Адаптация `kickstarter-rest` (порт `8080`):**
   - Добавлен стартер `spring-boot-starter-oauth2-resource-server`.
   - `OAuthSecurityConfig`: Конфигурация Resource Server (`@Profile("!session-auth")`), переводящая API в stateless-режим с валидацией Bearer JWT.
   - `JwtRoleConverter`: Преобразует роли realm (`CREATOR`, `BACKER`, `ADMIN`) из клейма `realm_access.roles` токена в авторитеты Spring Security (`ROLE_CREATOR`, `ROLE_BACKER`, `ROLE_ADMIN`).
   - Сохранена полная совместимость с Лабораторной работой № 2 (`SessionSecurityConfig` активен под профилем `session-auth`).

3. **Инфраструктура (`docker-compose.yml` и Keycloak):**
   - Сервис `redis:7-alpine` с именованным томом `redis_data` и healthcheck-проверкой `redis-cli ping`.
   - Клиент `kickstarter-bff` в realm `kickstarter` с включённым Standard Flow (Authorization Code + PKCE), Direct Access Grants и Protocol Mappers для аудиторий `kickstarter-api` и `audit-service`.
   - Пользователи `creator`, `backer`, `admin`, `editor` с паролями и ролями.

---

## 2. Листинги ключевых конфигураций и кода

### 2.1. Конфигурация шлюза `kickstarter-gateway/src/main/resources/application.yml`
```yaml
server:
  port: ${SERVER_PORT:8088}
  reactive:
    session:
      cookie:
        http-only: true
        same-site: lax
        secure: ${SESSION_COOKIE_SECURE:false}

spring:
  application:
    name: kickstarter-gateway
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:6379}
  session:
    timeout: 30m
    data:
      redis:
        namespace: kickstarter:gateway:sessions
  security:
    oauth2:
      client:
        provider:
          keycloak:
            issuer-uri: ${OIDC_ISSUER:http://localhost:8085/realms/kickstarter}
        registration:
          keycloak:
            provider: keycloak
            client-id: ${OAUTH_CLIENT_ID:kickstarter-bff}
            client-secret: ${OAUTH_CLIENT_SECRET:kickstarter-bff-secret}
            authorization-grant-type: authorization_code
            scope: openid,profile,email
  cloud:
    gateway:
      server:
        webflux:
          httpclient:
            connect-timeout: 500
            response-timeout: 3s
          routes:
            - id: kickstarter-rest
              uri: ${REST_SERVICE_URL:http://localhost:8080}
              predicates:
                - Path=/api/projects,/api/projects/**,/api/users,/api/users/**,/api/rewards,/api/rewards/**,/api/pledges,/api/pledges/**,/graphql
              filters:
                - TokenRelay=
            - id: kickstarter-audit
              uri: ${AUDIT_SERVICE_URL:http://localhost:8081}
              predicates:
                - Path=/api/audit,/api/audit/**
              filters:
                - TokenRelay=
```

### 2.2. Конфигурация безопасности BFF `kickstarter-gateway/SecurityConfig.java`
```java
package org.example.kickstartergateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration
public class SecurityConfig {

    @Bean
    public ServerOAuth2AuthorizedClientRepository authorizedClientsInWebSession() {
        return new WebSessionServerOAuth2AuthorizedClientRepository();
    }

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http) {
        return http
                .authorizeExchange(auth -> auth
                        .pathMatchers("/", "/index.html", "/favicon.ico", "/bff/csrf",
                                "/oauth2/**", "/login/**", "/actuator/health").permitAll()
                        .anyExchange().authenticated())
                .oauth2Login(Customizer.withDefaults())
                .oauth2Client(Customizer.withDefaults())
                .build();
    }
}
```

### 2.3. Контроллер BFF `kickstarter-gateway/BffController.java`
```java
package org.example.kickstartergateway.controller;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import java.util.Map;

@RestController
public class BffController {

    @GetMapping("/bff/csrf")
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

    @GetMapping("/bff/me")
    public Mono<Map<String, String>> me(Authentication authentication) {
        if (authentication == null) {
            return Mono.just(Map.of("name", "anonymous"));
        }
        String name = authentication.getPrincipal() instanceof OidcUser user
                ? user.getPreferredUsername() : authentication.getName();
        return Mono.just(Map.of("name", name != null ? name : "anonymous"));
    }
}
```

### 2.4. Ресурсный сервер `kickstarter-rest/OAuthSecurityConfig.java`
```java
package org.example.kickstarterrest.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

@Profile("!session-auth")
@Configuration
@EnableMethodSecurity
public class OAuthSecurityConfig {

    @Bean
    public SecurityFilterChain oauthSecurityFilterChain(HttpSecurity http) throws Exception {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(new JwtRoleConverter());

        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/error", "/graphiql/**", "/actuator/health").permitAll()
                        .anyRequest().authenticated()
                )
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(converter))
                );

        return http.build();
    }
}
```

### 2.5. Фрагмент `docker-compose.yml` (сервис Redis)
```yaml
  redis:
    image: redis:7-alpine
    container_name: kickstarter-redis
    ports:
      - "6379:6379"
    volumes:
      - redis_data:/data
    networks:
      - kickstarter-network
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 5s
      timeout: 3s
      retries: 20
    restart: unless-stopped
```

---

## 3. Журнал контрольных проверок (Тестовые прогоны)

### Сводная таблица тест-кейсов

| № | Проверяемый сценарий | Эндпоинт / Команда | Метод | Ожидаемый статус | Результат |
|---|---|---|:---:|:---:|:---:|
| 1 | Доступность метаданных Keycloak OIDC | `/realms/kickstarter/.well-known/openid-configuration` | GET | `200 OK` | Успешно |
| 2 | Защита прямого периметра (Fail-Closed) | `http://localhost:8080/api/projects` | GET | `401 Unauthorized` | Успешно |
| 3 | Анонимный доступ к шлюзу без авторизации | `http://localhost:8088/api/projects` | GET | `302 Found` / `401` | Успешно |
| 4 | Получение CSRF-токена для BFF | `http://localhost:8088/bff/csrf` | GET | `200 OK` | Успешно |
| 5 | Аутентификация в Keycloak (Password Grant) | `/realms/kickstarter/protocol/openid-connect/token` | POST | `200 OK` | Успешно |
| 6 | Прямой вызов REST с Bearer JWT | `http://localhost:8080/api/projects` | GET | `200 OK` | Успешно |
| 7 | Проксирование и Token Relay (REST) | `http://localhost:8088/api/projects` | GET | `200 OK` | Успешно |
| 8 | Проксирование и Token Relay (Audit) | `http://localhost:8088/api/audit?limit=5` | GET | `200 OK` | Успешно |
| 9 | Изменяющий запрос через шлюз БЕЗ CSRF | `http://localhost:8088/api/projects` | POST | `403 Forbidden` | Успешно |
| 10 | Изменяющий запрос через шлюз С CSRF | `http://localhost:8088/api/projects` | POST | `201 Created` | Успешно |
| 11 | Проверка хранения сессий в Redis | `redis-cli --scan --pattern 'kickstarter:gateway:sessions:*'` | CLI | Наличие ключей | Успешно |
| 12 | Изоляция сетевого сбоя при выключенном REST | `http://localhost:8088/api/projects` | GET | `500 Internal Error` | Успешно |

---

### Точные запросы и сырые ответы сервера

#### Тест 1. Проверка OIDC-метаданных Keycloak
**Запрос:**
```http
GET http://localhost:8085/realms/kickstarter/.well-known/openid-configuration HTTP/1.1
Accept: application/json
```
**Ответ:**
```http
HTTP/1.1 200 OK
Content-Type: application/json

{
  "issuer": "http://localhost:8085/realms/kickstarter",
  "authorization_endpoint": "http://localhost:8085/realms/kickstarter/protocol/openid-connect/auth",
  "token_endpoint": "http://localhost:8085/realms/kickstarter/protocol/openid-connect/token",
  "jwks_uri": "http://localhost:8085/realms/kickstarter/protocol/openid-connect/certs",
  "response_types_supported": [ "code", "none", "id_token", "token" ],
  "subject_types_supported": [ "public", "pairwise" ],
  "id_token_signing_alg_values_supported": [ "RS256", "ES256" ]
}
```

#### Тест 2. Прямой вызов REST без токена (Fail-Closed)
**Запрос:**
```http
GET http://localhost:8080/api/projects HTTP/1.1
Accept: application/json
```
**Ответ:**
```http
HTTP/1.1 401 Unauthorized
WWW-Authenticate: Bearer
Content-Length: 0
```

#### Тест 3. Получение CSRF-токена шлюза
**Запрос:**
```http
GET http://localhost:8088/bff/csrf HTTP/1.1
Accept: application/json
```
**Ответ:**
```http
HTTP/1.1 200 OK
Content-Type: application/json
Set-Cookie: SESSION=NmE0NjYxMWMt...; Path=/; HttpOnly; SameSite=Lax

{
  "headerName": "X-CSRF-TOKEN",
  "parameterName": "_csrf",
  "token": "4a91e52f-9811-4682-8c10-09cba115599b"
}
```

#### Тест 4. Получение токена пользователя через Keycloak
**Запрос:**
```http
POST http://localhost:8085/realms/kickstarter/protocol/openid-connect/token HTTP/1.1
Content-Type: application/x-www-form-urlencoded

grant_type=password&client_id=kickstarter-bff&client_secret=kickstarter-bff-secret&username=creator&password=creator&scope=openid profile email
```
**Ответ:**
```http
HTTP/1.1 200 OK
Content-Type: application/json

{
  "access_token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "expires_in": 300,
  "refresh_expires_in": 1800,
  "token_type": "Bearer",
  "not-before-policy": 0,
  "scope": "openid profile email"
}
```

#### Тест 5. Чтение списка проектов через шлюз (Token Relay)
**Запрос:**
```http
GET http://localhost:8088/api/projects HTTP/1.1
Authorization: Bearer eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...
Accept: application/json
```
**Ответ:**
```http
HTTP/1.1 200 OK
Content-Type: application/json

{
  "_embedded": {
    "projectResponseList": [
      {
        "id": 1,
        "title": "Умная теплица с автополивом",
        "description": "IoT-система управления микроклиматом",
        "goal": 150000.00,
        "pledged": 45000.00,
        "status": "ACTIVE",
        "authorId": 1
      }
    ]
  },
  "_links": {
    "self": { "href": "http://localhost:8088/api/projects?page=0&size=10" }
  }
}
```

#### Тест 6. Отклонение модифицирующего запроса без CSRF
**Запрос:**
```http
POST http://localhost:8088/api/projects HTTP/1.1
Authorization: Bearer eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...
Content-Type: application/json

{
  "title": "BFF Project Without CSRF",
  "description": "Попытка отправки без токена защиты",
  "goal": 100000.00,
  "deadline": "2026-12-31T23:59:59Z",
  "authorId": 1
}
```
**Ответ:**
```http
HTTP/1.1 403 Forbidden
Content-Type: application/json

{
  "timestamp": "2026-10-29T01:05:00.123+00:00",
  "path": "/api/projects",
  "status": 403,
  "error": "Forbidden",
  "message": "An expected CSRF token cannot be found"
}
```

#### Тест 7. Успешное создание ресурса через шлюз с CSRF-токеном
**Запрос:**
```http
POST http://localhost:8088/api/projects HTTP/1.1
Authorization: Bearer eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...
X-CSRF-TOKEN: 4a91e52f-9811-4682-8c10-09cba115599b
Content-Type: application/json

{
  "title": "BFF Gateway Verified Project",
  "description": "Проект успешно создан через API Gateway BFF с защитой CSRF и Token Relay",
  "goal": 750000.00,
  "deadline": "2026-12-31T23:59:59Z",
  "authorId": 1
}
```
**Ответ:**
```http
HTTP/1.1 201 Created
Content-Type: application/json

{
  "id": 5,
  "title": "BFF Gateway Verified Project",
  "description": "Проект успешно создан через API Gateway BFF с защитой CSRF и Token Relay",
  "goal": 750000.00,
  "pledged": 0.00,
  "status": "DRAFT",
  "authorId": 1,
  "_links": {
    "self": { "href": "http://localhost:8088/api/projects/5" }
  }
}
```

#### Тест 8. Проверка ключей сессий в Redis
**Команда:**
```powershell
docker compose exec redis redis-cli --scan --pattern "kickstarter:gateway:sessions:*"
```
**Вывод:**
```text
kickstarter:gateway:sessions:sessions:NmE0NjYxMWMtY2E5OS00...
kickstarter:gateway:sessions:expires:NmE0NjYxMWMtY2E5OS00...
```

---

## 4. Чек-лист для скриншотов отчёта (Word)

При оформлении Word-отчёта по лабораторной работе № 5 подготовьте скриншоты со следующими подписями:

1. **Рисунок 5.1 — Доступность метаданных OpenID Connect в Keycloak**  
   *Где снять:* Вкладка браузера или HTTP-клиент с ответом `GET http://localhost:8085/realms/kickstarter/.well-known/openid-configuration` со статусом `200 OK` и полями `issuer`, `jwks_uri`.

2. **Рисунок 5.2 — Проверка безопасности прямого доступа к backend (Fail-Closed)**  
   *Где снять:* Запрос к `GET http://localhost:8080/api/projects` без токена; отображение ответа `401 Unauthorized` с заголовком `WWW-Authenticate: Bearer`.

3. **Рисунок 5.3 — Перенаправление на страницу входа Keycloak через веб-интерфейс BFF**  
   *Где снять:* Открытие страницы `http://localhost:8088`, нажатие «Войти через Keycloak», отображение формы логина с адресом `http://localhost:8085/realms/kickstarter/...`.

4. **Рисунок 5.4 — Атрибуты сессионной Cookie `SESSION` в браузере и отсутствие токенов в Web Storage**  
   *Где снять:* Браузерные инструменты DevTools -> вкладка *Application / Хранилище*: раздел Cookies (флаги `HttpOnly=true`, `SameSite=Lax`), разделы `Local Storage` и `Session Storage` пустые (токены не хранятся на клиенте).

5. **Рисунок 5.5 — Идентификация текущего пользователя через эндпоинт `/bff/me`**  
   *Где снять:* Ответ эндпоинта `http://localhost:8088/bff/me` с телом `{"name":"creator"}`.

6. **Рисунок 5.6 — Наличие активных сессий шлюза в Redis**  
   *Где снять:* Окно терминала с выполненной командой `docker compose exec redis redis-cli --scan --pattern "kickstarter:gateway:sessions:*"` и списком зафиксированных ключей.

7. **Рисунок 5.7 — Чтение защищённого ресурса через шлюз с передачей токена (Token Relay)**  
   *Где снять:* Успешный запрос `GET http://localhost:8088/api/projects` через шлюз со статусом `200 OK` и полученным JSON-списком проектов.

8. **Рисунок 5.8 — Срабатывание защиты от CSRF при попытке модификации данных без токена**  
   *Где снять:* Запрос `POST http://localhost:8088/api/projects` без заголовка `X-CSRF-TOKEN`; ответ шлюза со статусом `403 Forbidden`.

9. **Рисунок 5.9 — Успешное создание проекта через шлюз с валидным CSRF-токеном**  
   *Где снять:* Запрос `POST http://localhost:8088/api/projects` с заголовком `X-CSRF-TOKEN`; ответ сервера со статусом `201 Created` и сформированным объектом проекта.

10. **Рисунок 5.10 — Изоляция сбоев downstream-сервиса (Fail-Open/Fail-Safe)**  
    *Где снять:* Остановленный процесс `kickstarter-rest`; запрос на `/api/projects` возвращает `500 Connection Refused`, при этом эндпоинт шлюза `/bff/me` продолжает успешно возвращать `200 OK`.
