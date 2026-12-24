# syntax=docker/dockerfile:1

# ---------- build stage ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# Mirror of Maven Central for cloud builders that get rate-limited (HTTP 429) by the
# default repo.maven.apache.org endpoint. See docker/settings.xml.
COPY docker/settings.xml /tmp/settings-gcs.xml

COPY pom.xml .
COPY src ./src

# One dependency-resolving build (no separate go-offline layer: it does not fetch every
# POM and left the package step re-downloading over the network).
# -Dmaven.test.skip=true skips test compilation and test-scope artifacts (JUnit,
# Testcontainers) — tests run locally / on CI, never inside the image build.
# Attempts 1-2 use the mirror, attempt 3 falls back to default Central.
RUN for attempt in 1 2 3; do \
      echo "=== maven package attempt $attempt ==="; \
      if [ "$attempt" -lt 3 ]; then SETTINGS="-s /tmp/settings-gcs.xml"; else SETTINGS=""; fi; \
      mvn -B -U $SETTINGS -Dmaven.test.skip=true \
          -Daether.connector.connectTimeout=30000 -Daether.connector.requestTimeout=120000 \
          package && ls -l target/tomato-live.jar && exit 0; \
      echo "=== attempt $attempt failed ==="; sleep 5; \
    done; exit 1

# ---------- runtime stage ----------
FROM eclipse-temurin:21-jre
RUN groupadd --system tomato && useradd --system --gid tomato --uid 1001 tomato
WORKDIR /app
COPY --from=build /build/target/tomato-live.jar app.jar
RUN chown -R tomato:tomato /app
USER tomato
ENV PORT=8080 \
    JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -Xss512k -Djava.security.egd=file:/dev/./urandom"
EXPOSE 8080
# sh -c so $JAVA_OPTS and $PORT are expanded at runtime; Spring binds to $PORT via application.yml.
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]
