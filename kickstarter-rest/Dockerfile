# Взять полный образ с Maven 3.9.9 и JDK 21 для стадии сборки и назвать её builder
FROM maven:3.9.9-eclipse-temurin-21 AS builder

# Задать рабочую директорию /app внутри контейнера сборки
WORKDIR /app

# Скопировать корневой pom.xml (в нём описаны все модули проекта)
COPY pom.xml .
# Скопировать только pom.xml всех дочерних модулей, чтобы закэшировать слой зависимостей отдельно от кода
COPY kickstarter-api-contract/pom.xml kickstarter-api-contract/pom.xml
COPY kickstarter-events-contract/pom.xml kickstarter-events-contract/pom.xml
COPY kickstarter-grpc-contract/pom.xml kickstarter-grpc-contract/pom.xml
COPY kickstarter-rest/pom.xml kickstarter-rest/pom.xml
COPY kickstarter-gateway/pom.xml kickstarter-gateway/pom.xml
COPY kickstarter-audit-service/pom.xml kickstarter-audit-service/pom.xml
COPY kickstarter-grpc-server/pom.xml kickstarter-grpc-server/pom.xml
COPY kickstarter-enrichment-client/pom.xml kickstarter-enrichment-client/pom.xml
COPY kickstarter-notification-service/pom.xml kickstarter-notification-service/pom.xml

# Скачать внешние зависимости Maven в кэш BuildKit (/root/.m2 не попадёт в слои образа); игнорировать ошибку локальных несобранных модулей
RUN --mount=type=cache,target=/root/.m2 mvn dependency:go-offline -B || true

# Скопировать весь исходный код проекта (за вычетом файлов из .dockerignore)
COPY . .

# Собрать только модуль kickstarter-rest и нужные ему локальные модули (-am), пропустив тесты и переиспользуя кэш .m2
RUN --mount=type=cache,target=/root/.m2 mvn package -pl kickstarter-rest -am -DskipTests

# Начать чистую финальную стадию только с JRE 21 на базе лёгкого Alpine Linux (без Maven и компилятора JDK)
FROM eclipse-temurin:21-jre-alpine

# Задать рабочую директорию /app в финальном контейнере
WORKDIR /app

# Создать системную группу и непривилегированного пользователя (UID/GID 10001), чтобы не запускать сервис от root
RUN addgroup -g 10001 -S appgroup && \
    adduser -u 10001 -S appuser -G appgroup

# Перенести из стадии builder только готовый JAR-файл и сразу назначить владельцем appuser
COPY --from=builder --chown=appuser:appgroup /app/kickstarter-rest/target/kickstarter-rest-0.0.1-SNAPSHOT.jar app.jar

# Переключить выполнение всех последующих команд и самого процесса на пользователя appuser
USER appuser

# Задокументировать открываемые приложением порты (8080 — REST API, 9080 — Actuator/метрики)
EXPOSE 8080 9080

# Запустить приложение в exec-форме (PID 1), чтобы Java напрямую получала SIGTERM и корректно завершалась
CMD ["java", "-jar", "app.jar"]