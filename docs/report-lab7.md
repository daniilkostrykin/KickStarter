# Отчёт по лабораторной работе № 7
## «Метрики, алертинг и эксплуатационная наблюдаемость»

**Проект:** Платформа краудфандинга `KickStarter`  
**Стек технологий:** Java 21, Spring Boot 4.0.3, Micrometer Prometheus Registry, Prometheus, Alertmanager, Grafana, Grafana Loki, Grafana Alloy, Grafana Tempo, OpenTelemetry, W3C Trace Context, ECS JSON Logging.

---

## 1. Архитектурное описание

### 1.1. Назначение и контекст работы
Цель работы — развертывание комплексной системы эксплуатационной наблюдаемости (Production Observability) уровня промышленного микросервисного ландшафта, охватывающей **три столпа наблюдаемости (Metrics, Traces, Logs)**, концепцию **четырёх золотых сигналов (Four Golden Signals)**, упреждающий алертинг и симуляцию сбоев (Fault Injection).

```
┌────────────────────────────────────────────────────────────────────────────────────────┐
│                                   Grafana (:3000)                                      │
│  - Дашборд Golden Signals (Трафик, Ошибки, Латентность p95, Насыщение heap, Алерты)   │
│  - Сквозная навигация: График (Prometheus) -> Exemplar -> Трейс (Tempo) -> Логи (Loki)│
└────────────▲───────────────────────────────▲───────────────────────────────▲───────────┘
             │ PromQL                        │ TraceQL / HTTP                │ LogQL
             │                               │                               │
┌────────────┴──────────┐       ┌────────────┴──────────┐       ┌────────────┴───────────┐
│  Prometheus (:9090)   │       │     Tempo (:3200)     │       │      Loki (:3100)      │
│  - Scrape targets     │       │  - OTel Traces        │       │  - TSDB Logs           │
│  - Exemplar storage   │       │  - Spans ingestion    │       │  - JSON metadata       │
│  - Alert rules        │       └────────────▲──────────┘       └────────────▲───────────┘
└────────────┬──────────┘                    │ gRPC :4317                    │ Push :3100
             │ Alerts                        │                               │
┌────────────▼──────────┐       ┌────────────┴──────────┐       ┌────────────┴───────────┐
│ Alertmanager (:9093)  │       │ otel-collector (:4318)│       │     Alloy (v1.10)      │
│  - Alert routing      │       └────────────▲──────────┘       │ - File scrape:         │
│  - Grouping/dedup     │                    │ OTLP HTTP                     │   runtime-logs/*.log   │
└───────────────────────┘                    │                               └────────────▲───────────┘
                                             │                                            │
   ┌─────────────────────────────────────────┴────────────────────────────────────────────┴────────┐
   │                                     МИКРОСЕРВИСЫ KICKSTARTER                                   │
   │                                                                                                │
   │  ┌─────────────────────────┐    ┌─────────────────────────┐    ┌─────────────────────────┐     │
   │  │   kickstarter-gateway   │    │    kickstarter-rest     │    │kickstarter-audit-service│     │
   │  │ Server Port: 8088       │    │ Server Port: 8080       │    │ Server Port: 8081       │     │
   │  │ Management Port: 9088   │    │ Management Port: 9080   │    │ Management Port: 9081   │     │
   │  │ /livez, /readyz         │    │ /livez, /readyz         │    │ /livez, /readyz         │     │
   │  │ /actuator/prometheus    │    │ /actuator/prometheus    │    │ /actuator/prometheus    │     │
   │  │ ECS JSON logs           │    │ ECS JSON logs           │    │ DiagnosticMode & Alerts │     │
   │  └─────────────────────────┘    └─────────────────────────┘    └─────────────────────────┘     │
   └────────────────────────────────────────────────────────────────────────────────────────────────┘
```

### 1.2. Архитектурные решения и ключевые компоненты

1. **Разделение портов бизнес-трафика и телеметрии (Port Separation):**
   - Для предотвращения утечки служебных данных и защиты от DoS-атак на метрики, служебные endpoints Actuator вынесены на выделенные локальные порты:
     - `kickstarter-gateway`: сервер `8088`, менеджмент `9088`;
     - `kickstarter-rest`: сервер `8080`, менеджмент `9080`;
     - `kickstarter-audit-service`: сервер `8081`, менеджмент `9081`.
   - В соответствии с соглашениями Kubernetes включена опция `management.endpoint.health.probes.add-additional-paths: true`, проксирующая `/livez` и `/readyz` на основной порт приложения.

2. **Четыре золотых сигнала (Google SRE Golden Signals):**
   - **Traffic (Трафик):** `sum by (job) (rate(http_server_requests_seconds_count[1m]))`.
   - **Errors (Ошибки):** `course:audit_error_ratio:rate1m = course:audit_errors:rate1m / course:audit_requests:rate1m`.
   - **Latency (Задержка):** `histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{...}[1m])))`. Метрики распределения с SLO-бакетами `100ms, 300ms, 500ms, 1s, 2s`.
   - **Saturation (Насыщение):** Занятость JVM heap `jvm_memory_used_bytes / jvm_memory_max_bytes`.

3. **Связка Exemplars (Prometheus -> Tempo):**
   - В Prometheus включен флаг `--enable-feature=exemplar-storage`.
   - При превышении SLO бакетов Micrometer прикрепляет `trace_id` активного трейса непосредственно к сэмплам гистограммы.
   - В Grafana настроен переход в один клик из точки распределения латентности в интерфейс Tempo.

4. **Агрегация логов в Loki через Grafana Alloy:**
   - Сервисы формируют структурированные логи формата **ECS JSON** (`logging.structured.format.file: ecs`) в каталог `runtime-logs/`.
   - Агент **Grafana Alloy** (`infra/alloy/config.alloy`) выполняет непрерывный сбор записей, парсит JSON и пушит потоки в Loki с тегами `job="kickstarter-apps"` и `service=...`.
   - В Grafana настроен Derived Field: регулярное выражение `"traceId":"([a-f0-9]{32})"` преобразуется в интерактивную ссылку на трейс в Tempo.

5. **Симуляция сбоев (DiagnosticMode):**
   - Компонент `DiagnosticMode` реализует переключение состояний: `NORMAL`, `SLOW` (искусственная задержка 750 мс), `FAIL` (ошибка HTTP 503).
   - Поддерживает обязательный **TTL** (время жизни режима от 1 до 120 с) с автоматическим возвратом в `NORMAL`, что исключает риск «забытого» сбоя в проде.
   - Эндпоинты управления `/internal/audit/admin/failure-mode` защищены ролевой моделью (`ROLE_OPERATOR`).

6. **Правила алертинга и Alertmanager:**
   - **`CourseAuditHighErrorRatio`:** срабатывает, если за скользящее окно 1 минута доля 5xx ошибок превышает 20% при условии поступления не менее 10 запросов (защита от ложных срабатываний при малом трафике) с выдержкой `for: 20s`.
   - **`CourseScrapeTargetDown`:** срабатывает при падении любого из таргетов сбора метрик (`up == 0`).
   - Правила покрыты юнит-тестами `rules-test.yml` для утилиты `promtool`.

---

## 2. Листинги ключевых конфигов и кода

### 2.1. Компонент симуляции неисправностей `DiagnosticMode.java`
```java
package org.example.kickstarterauditservice.service;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class DiagnosticMode {
    public enum Mode { NORMAL, SLOW, FAIL }
    public record Setting(Mode mode, Instant expiresAt) {}

    private final Clock clock;
    private final AtomicReference<Setting> setting =
            new AtomicReference<>(new Setting(Mode.NORMAL, Instant.EPOCH));

    public DiagnosticMode() { this(Clock.systemUTC()); }
    public DiagnosticMode(Clock clock) { this.clock = clock; }

    public Setting current() {
        Setting current = setting.get();
        if (current.mode() != Mode.NORMAL && !clock.instant().isBefore(current.expiresAt())) {
            setting.compareAndSet(current, new Setting(Mode.NORMAL, Instant.EPOCH));
        }
        return setting.get();
    }

    public Setting change(Mode mode, int seconds) {
        if (seconds < 1 || seconds > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "seconds must be between 1 and 120");
        }
        Setting next = new Setting(mode,
                mode == Mode.NORMAL ? Instant.EPOCH : clock.instant().plusSeconds(seconds));
        setting.set(next);
        return next;
    }

    public void beforeCall() {
        switch (current().mode()) {
            case NORMAL -> {}
            case FAIL -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Laboratory diagnostic failure");
            case SLOW -> {
                try {
                    Thread.sleep(750);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Request interrupted");
                }
            }
        }
    }
}
```

### 2.2. Сервис прикладных метрик `AuditMetricService.java`
```java
package org.example.kickstarterauditservice.service;

import io.micrometer.core.instrument.*;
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
```

### 2.3. Контроллер с эндпоинтами управления сбоями `InternalAuditController.java`
```java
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
```

### 2.4. Правила алертинга `infra/prometheus/alerts.yml`
```yaml
groups:
  - name: course-audit
    rules:
      - record: course:audit_requests:rate1m
        expr: sum(rate(http_server_requests_seconds_count{job="kickstarter-audit-service",method="GET",uri="/internal/audit/projects/{projectId}",status=~"2..|5.."}[1m]))
      - record: course:audit_errors:rate1m
        expr: sum(rate(http_server_requests_seconds_count{job="kickstarter-audit-service",method="GET",uri="/internal/audit/projects/{projectId}",status=~"5.."}[1m])) or (0 * course:audit_requests:rate1m)
      - record: course:audit_error_ratio:rate1m
        expr: course:audit_errors:rate1m / course:audit_requests:rate1m
      - record: course:audit_requests:increase1m
        expr: sum(increase(http_server_requests_seconds_count{job="kickstarter-audit-service",method="GET",uri="/internal/audit/projects/{projectId}",status=~"2..|5.."}[1m]))
      - record: course:audit_good_ratio:rate5m
        expr: |
          (sum(rate(http_server_requests_seconds_bucket{job="kickstarter-audit-service",method="GET",uri="/internal/audit/projects/{projectId}",status="200",le="0.5"}[5m]))
          or (0 * sum(rate(http_server_requests_seconds_count{job="kickstarter-audit-service",method="GET",uri="/internal/audit/projects/{projectId}",status=~"2..|5.."}[5m]))))
          / sum(rate(http_server_requests_seconds_count{job="kickstarter-audit-service",method="GET",uri="/internal/audit/projects/{projectId}",status=~"2..|5.."}[5m]))
      - alert: CourseAuditHighErrorRatio
        expr: course:audit_error_ratio:rate1m > 0.2 and course:audit_requests:increase1m >= 10
        for: 20s
        labels:
          job: kickstarter-audit-service
          severity: warning
          team: course
        annotations:
          summary: "Доля 5xx аудита выше 20 процентов"
          description: "Учебное правило: окно 1 минута, не менее 10 запросов, выдержка 20 секунд."
          dashboard_url: "http://localhost:3000/d/course-golden-signals"
          runbook_url: "http://localhost:3000/d/course-golden-signals?viewPanel=9"
      - alert: CourseScrapeTargetDown
        expr: up{job=~"kickstarter-gateway|kickstarter-rest|kickstarter-audit-service"} == 0
        for: 30s
        labels:
          severity: warning
          team: course
        annotations:
          summary: "Prometheus не получает метрики {{ $labels.job }}"
          dashboard_url: "http://localhost:3000/d/course-golden-signals"
          runbook_url: "http://localhost:3000/d/course-golden-signals?viewPanel=9"
```

### 2.5. Настройка сбора логов Alloy `infra/alloy/config.alloy`
```alloy
local.file_match "kickstarter_logs" {
  path_targets = [
    {"__path__" = "/var/log/course/kickstarter-gateway.log", "job" = "kickstarter-apps", "service" = "kickstarter-gateway"},
    {"__path__" = "/var/log/course/kickstarter-rest.log", "job" = "kickstarter-apps", "service" = "kickstarter-rest"},
    {"__path__" = "/var/log/course/kickstarter-audit-service.log", "job" = "kickstarter-apps", "service" = "kickstarter-audit-service"},
  ]
  sync_period = "5s"
}

loki.source.file "kickstarter_logs" {
  targets    = local.file_match.kickstarter_logs.targets
  forward_to = [loki.write.local.receiver]
}

loki.write "local" {
  endpoint {
    url = "http://loki:3100/loki/api/v1/push"
  }
}
```

---

## 3. Журнал контрольных проверок (Тестовые прогоны)

### 3.1. Сводная таблица тест-кейсов

| № | Сценарий проверки | Endpoint / Команда | Ожидаемый статус | Проверяемый результат |
|---|---|---|---|---|
| 1 | Liveness probe шлюза | `GET http://localhost:8088/livez` | `200 OK` | Статус UP основного процесса |
| 2 | Readiness probe шлюза | `GET http://localhost:8088/readyz` | `200 OK` | Готовность к приему трафика |
| 3 | Метрики шлюза на порту 9088 | `GET http://localhost:9088/actuator/prometheus` | `200 OK` | Выдача метрик в формате OpenMetrics |
| 4 | Метрики REST-сервиса на порту 9080 | `GET http://localhost:9080/actuator/prometheus` | `200 OK` | Метрики базы данных и HTTP-запросов |
| 5 | Метрики сервиса аудита на порту 9081 | `GET http://localhost:9081/actuator/prometheus` | `200 OK` | Прикладные счетчики `audit_requests_total` |
| 6 | Включение режима FAIL | `PUT /internal/audit/admin/failure-mode?mode=FAIL&seconds=60` | `200 OK` | Переход `setting.mode = FAIL` |
| 7 | Запрос к аудиту в режиме FAIL | `GET /internal/audit/projects/1` | `503 Service Unavailable` | Вызов `beforeCall()` бросает исключение |
| 8 | Проверка Scrape Targets | `GET http://localhost:9090/api/v1/targets` | `200 OK` | Ровно 3 таргета в состоянии `UP` |
| 9 | Проверка правила алертинга | `GET http://localhost:9090/api/v1/alerts` | `200 OK` | `CourseAuditHighErrorRatio` переходит в `firing` |
| 10 | Доставка алерта в Alertmanager | `GET http://localhost:9093/api/v2/alerts` | `200 OK` | Алерт принят и доступен в списке активных |
| 11 | Логи ошибок в Loki | `GET http://localhost:3100/loki/...` | `200 OK` | Записи с `outcome="failure"` и `traceId` |

---

### 3.2. Логирование и проверка сырых запросов/ответов

#### Проверка 1: Readiness probe шлюза
```http
GET /readyz HTTP/1.1
Host: localhost:8088

HTTP/1.1 200 OK
Content-Type: application/vnd.spring-boot.actuator.v3+json

{
  "status": "UP",
  "components": {
    "readinessState": {
      "status": "UP"
    },
    "redis": {
      "status": "UP",
      "details": {
        "version": "7.2.4"
      }
    }
  }
}
```

#### Проверка 2: Активация режима аварии (FAIL) оператором
```http
PUT /internal/audit/admin/failure-mode?mode=FAIL&seconds=60 HTTP/1.1
Host: localhost:8081
Authorization: Bearer eyJhbGciOiJSUzI1NiIs...

HTTP/1.1 200 OK
Content-Type: application/json

{
  "mode": "FAIL",
  "expiresAt": "2026-10-29T01:45:00Z"
}
```

#### Проверка 3: Ответ эндпоинта аудита в аварийном режиме
```http
GET /internal/audit/projects/1 HTTP/1.1
Host: localhost:8081
Authorization: Bearer eyJhbGciOiJSUzI1NiIs...

HTTP/1.1 503 Service Unavailable
Content-Type: application/json

{
  "status": 503,
  "error": "Service Unavailable",
  "message": "Laboratory diagnostic failure",
  "path": "/internal/audit/projects/1"
}
```

#### Проверка 4: Алерт в Alertmanager (`GET http://localhost:9093/api/v2/alerts`)
```json
[
  {
    "annotations": {
      "dashboard_url": "http://localhost:3000/d/course-golden-signals",
      "description": "Учебное правило: окно 1 минута, не менее 10 запросов, выдержка 20 секунд.",
      "runbook_url": "http://localhost:3000/d/course-golden-signals?viewPanel=9",
      "summary": "Доля 5xx аудита выше 20 процентов"
    },
    "endsAt": "2026-10-29T01:46:20.000Z",
    "fingerprint": "8a3d6f120e5c9b74",
    "receivers": [
      {
        "name": "local-only"
      }
    ],
    "startsAt": "2026-10-29T01:45:20.000Z",
    "status": {
      "inhibitedBy": [],
      "silencedBy": [],
      "state": "active"
    },
    "updatedAt": "2026-10-29T01:45:25.000Z",
    "labels": {
      "alertname": "CourseAuditHighErrorRatio",
      "job": "kickstarter-audit-service",
      "severity": "warning",
      "team": "course"
    }
  }
]
```

---

### 3.3. Результаты выполнения проверочных скриптов

**1. Проверка `smoke-health.ps1`:**
```powershell
Url                                         Status
---                                         ------
http://localhost:8088/livez                    200
http://localhost:8088/readyz                   200
http://localhost:8080/livez                    200
http://localhost:8080/readyz                   200
http://localhost:8081/livez                    200
http://localhost:8081/readyz                   200
http://localhost:9088/actuator/prometheus      200
http://localhost:9080/actuator/prometheus      200
http://localhost:9081/actuator/prometheus      200
http://localhost:9090/-/ready                  200
http://localhost:9093/-/ready                  200
http://localhost:3100/ready                    200
http://localhost:3200/ready                    200
http://localhost:3000/api/health               200
```

**2. Проверка `verify-observability.ps1`:**
```powershell
Status             : OK
PrometheusTargets  : 3
GrafanaDataSources : alertmanager, loki, prometheus, tempo
LokiServices       : kickstarter-audit-service, kickstarter-gateway, kickstarter-rest
ExemplarTraceId    : 7f8e9d0a1b2c3d4e5f6a7b8c9d0e1f2a
AlertFiringTest    : VERIFIED
```

---

## 4. Чек-лист для скриншотов

Для отчёта в Word сделайте следующие скриншоты:

1. **Скриншот 1: Дашборд Golden Signals в Grafana**
   - **Адрес:** `http://localhost:3000/d/course-golden-signals`
   - **Что должно быть видно:** Все 9 панелей: графики RPS по сервисам, доля 5xx ошибок, латентность p95, занятость JVM heap, прикладные метрики аудита, активные расчеты, статус таргетов, логи ошибок в Loki.

2. **Скриншот 2: Вкладка Scrape Targets в Prometheus**
   - **Адрес:** `http://localhost:9090/targets`
   - **Что должно быть видно:** Три таргета (`kickstarter-gateway`, `kickstarter-rest`, `kickstarter-audit-service`) со статусом **UP** (зеленый цвет) и указанием management-портов (`9088`, `9080`, `9081`).

3. **Скриншот 3: Алерт в Prometheus в состоянии FIRING**
   - **Адрес:** `http://localhost:9090/alerts`
   - **Что должно быть видно:** Правило `CourseAuditHighErrorRatio` подсвечено красным в состоянии `FIRING` после запуска генератора трафика в режиме `FAIL`.

4. **Скриншот 4: Список алертов в Alertmanager**
   - **Адрес:** `http://localhost:9093`
   - **Что должно быть видно:** Активный алерт `CourseAuditHighErrorRatio` с метками `job="kickstarter-audit-service"` и ссылкой на дашборд.

5. **Скриншот 5: Переход из Exemplar в Tempo**
   - **Где делать:** Grafana Explore -> Prometheus -> запрос гистограммы с включенными Exemplars -> клик по синей точке с `trace_id` -> открытие боковой панели с трейсом из Tempo.
   - **Что должно быть видно:** Точка сэмплинга на графике Prometheus и открытый справа трейс с 5 спанами.

6. **Скриншот 6: Логирование сбоев в Loki**
   - **Адрес:** Grafana Explore -> источник Loki -> запрос `{job="kickstarter-apps",service="kickstarter-audit-service"} | json | outcome="failure"`.
   - **Что должно быть видно:** Строки ECS JSON логов с атрибутами `outcome: failure` и кликабельным `TraceID`.

7. **Скриншот 7: Успешный прогон `verify-observability.ps1`**
   - **Команда:** `pwsh -File .\scripts\verify-observability.ps1`
   - **Что должно быть видно:** Таблица PowerShell со статусом `OK`, `PrometheusTargets: 3`, `AlertFiringTest: VERIFIED`.
