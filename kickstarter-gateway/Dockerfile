FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /app

COPY pom.xml .
COPY kickstarter-api-contract/pom.xml kickstarter-api-contract/pom.xml
COPY kickstarter-events-contract/pom.xml kickstarter-events-contract/pom.xml
COPY kickstarter-grpc-contract/pom.xml kickstarter-grpc-contract/pom.xml
COPY kickstarter-rest/pom.xml kickstarter-rest/pom.xml
COPY kickstarter-gateway/pom.xml kickstarter-gateway/pom.xml
COPY kickstarter-audit-service/pom.xml kickstarter-audit-service/pom.xml
COPY kickstarter-grpc-server/pom.xml kickstarter-grpc-server/pom.xml
COPY kickstarter-enrichment-client/pom.xml kickstarter-enrichment-client/pom.xml
COPY kickstarter-notification-service/pom.xml kickstarter-notification-service/pom.xml

RUN --mount=type=cache,target=/root/.m2 mvn dependency:go-offline -B || true

COPY . .

RUN --mount=type=cache,target=/root/.m2 mvn package -pl kickstarter-gateway -am -DskipTests

FROM eclipse-temurin:21-jre-alpine

WORKDIR /app

RUN addgroup -g 10001 -S appgroup && \
    adduser -u 10001 -S appuser -G appgroup

COPY --from=builder --chown=appuser:appgroup /app/kickstarter-gateway/target/kickstarter-gateway-0.0.1-SNAPSHOT.jar app.jar

USER appuser

EXPOSE 8088 9088

CMD ["java", "-jar", "app.jar"]
