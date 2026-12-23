# syntax=docker/dockerfile:1

# ---------- build stage ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package && ls -l target/tomato-live.jar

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
