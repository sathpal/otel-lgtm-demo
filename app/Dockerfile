# ── Stage 1: Build ────────────────────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-21-alpine AS build

WORKDIR /build
# Cache dependencies first (layer caching optimization)
COPY pom.xml .
RUN mvn dependency:go-offline -q

# Then build the application
COPY src ./src
RUN mvn package -DskipTests -q

# ── Stage 2: Runtime ──────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app

# Download the OpenTelemetry Java Agent.
#
# HOW THE AGENT WORKS:
# The -javaagent flag causes the JVM to load this JAR before application code.
# The agent uses Java's Instrumentation API to bytecode-patch frameworks like:
# - Spring MVC (creates HTTP server spans automatically)
# - JDBC (creates database spans)
# - Logback (injects trace_id/span_id into MDC for every log call)
# - Micrometer (enables exemplar capture for histogram metrics)
#
# Configuration is via environment variables (see docker-compose.yml):
# - OTEL_SERVICE_NAME: the service.name attribute on all telemetry
# - OTEL_EXPORTER_OTLP_ENDPOINT: where to send traces and logs
# - OTEL_METRICS_EXPORTER=none: we use Micrometer/Prometheus instead
# - OTEL_LOGS_EXPORTER=otlp: send structured logs to Alloy via OTLP
RUN apk add --no-cache wget && \
    wget -q -O opentelemetry-javaagent.jar \
      "https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.10.0/opentelemetry-javaagent.jar" && \
    apk del wget

COPY --from=build /build/target/telemetry-demo-*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", \
  "-javaagent:/app/opentelemetry-javaagent.jar", \
  "-jar", "/app/app.jar"]
