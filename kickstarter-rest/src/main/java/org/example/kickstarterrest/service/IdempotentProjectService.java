package org.example.kickstarterrest.service;

import org.example.kickstarterapicontract.dto.ProjectRequest;
import org.example.kickstarterapicontract.dto.ProjectResponse;
import org.example.kickstarterrest.exception.ApiException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class IdempotentProjectService {
    private static final String OPERATION = "create-project-v1";
    private final JdbcTemplate jdbc;
    private final ProjectService projects;

    public IdempotentProjectService(JdbcTemplate jdbc, ProjectService projects) {
        this.jdbc = jdbc;
        this.projects = projects;
    }

    public record Result(ProjectResponse project, boolean replayed) {}

    private record Stored(String fingerprint, String state, Long projectId, String title,
                          String description, BigDecimal goal, BigDecimal pledged,
                          String status, OffsetDateTime deadline, Long authorId, boolean expired) {}

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 3)
    public Result create(String principal, UUID key, ProjectRequest request) {
        if (principal == null || principal.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "В токене отсутствует идентификатор пользователя");
        }
        // Ожидание конкурирующей транзакции ограничено и не превращается в зависший запрос.
        jdbc.execute("SET LOCAL lock_timeout = '1000ms'");
        jdbc.execute("SET LOCAL statement_timeout = '2000ms'");

        ProjectRequest normalized = new ProjectRequest(
                request.title().trim(),
                request.description().trim(),
                request.goal(),
                request.deadline(),
                request.authorId()
        );
        String fingerprint = fingerprint(normalized);

        int claimed;
        try {
            claimed = jdbc.update("""
                INSERT INTO project_idempotency(principal_id, operation, operation_key, request_fingerprint, state)
                VALUES (?, ?, ?, ?, 'IN_PROGRESS') ON CONFLICT DO NOTHING
                """, principal, OPERATION, key, fingerprint);
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                throw new ApiException(HttpStatus.CONFLICT, "Конкурирующая команда ещё выполняется; повторите тот же ключ позже");
            }
            throw failure;
        }

        if (claimed == 0) {
            Stored stored = jdbc.queryForObject("""
                    SELECT request_fingerprint, state, project_id, response_title, response_description,
                           response_goal, response_pledged, response_status, response_deadline,
                           response_author_id, expires_at <= clock_timestamp() AS expired
                    FROM project_idempotency
                    WHERE principal_id = ? AND operation = ? AND operation_key = ?
                    """, (row, index) -> new Stored(
                            row.getString("request_fingerprint"),
                            row.getString("state"),
                            row.getObject("project_id", Long.class),
                            row.getString("response_title"),
                            row.getString("response_description"),
                            row.getBigDecimal("response_goal"),
                            row.getBigDecimal("response_pledged"),
                            row.getString("response_status"),
                            row.getObject("response_deadline", OffsetDateTime.class),
                            row.getObject("response_author_id", Long.class),
                            row.getBoolean("expired")),
                    principal, OPERATION, key);

            if (stored == null) {
                throw new IllegalStateException("Запись ключа не найдена после конфликта");
            }
            if (stored.expired()) {
                throw new ApiException(HttpStatus.GONE, "Срок ключа истёк; сначала согласуйте результат операции");
            }
            if (!stored.fingerprint().equals(fingerprint)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Ключ уже использован с другими параметрами проекта");
            }
            if (!"COMPLETED".equals(stored.state())) {
                throw new ApiException(HttpStatus.CONFLICT, "Команда с этим ключом ещё выполняется");
            }

            ProjectResponse replayed = ProjectResponse.builder()
                    .id(stored.projectId())
                    .title(stored.title())
                    .description(stored.description())
                    .goal(stored.goal())
                    .pledged(stored.pledged())
                    .status(stored.status())
                    .deadline(stored.deadline())
                    .authorId(stored.authorId())
                    .build();
            return new Result(replayed, true);
        }

        // REQUIRED у ProjectService присоединяется к этой же локальной транзакции PostgreSQL.
        ProjectResponse created = projects.create(normalized);
        int completed = jdbc.update("""
                UPDATE project_idempotency
                SET state = 'COMPLETED',
                    project_id = ?,
                    response_title = ?,
                    response_description = ?,
                    response_goal = ?,
                    response_pledged = ?,
                    response_status = ?,
                    response_deadline = ?,
                    response_author_id = ?
                WHERE principal_id = ? AND operation = ? AND operation_key = ?
                """,
                created.getId(),
                created.getTitle(),
                created.getDescription(),
                created.getGoal(),
                created.getPledged(),
                created.getStatus(),
                created.getDeadline(),
                created.getAuthorId(),
                principal, OPERATION, key);
        if (completed != 1) {
            throw new IllegalStateException("Не удалось сохранить результат команды");
        }
        return new Result(created, false);
    }

    static String fingerprint(ProjectRequest request) {
        String canonical = String.join("|",
                request.title(),
                request.description(),
                request.goal().stripTrailingZeros().toPlainString(),
                request.deadline().toInstant().toString(),
                String.valueOf(request.authorId())
        );
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK обязан предоставлять SHA-256", impossible);
        }
    }
}
