# ---- Build stage -------------------------------------------------------------
# Multi-stage so the JDK, Maven, and the local repository never reach the runtime
# image. Final image ships a JRE and one jar.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# Dependencies are copied and resolved before the source. Docker caches this layer,
# so editing a .java file does not re-download the dependency tree on every build.
COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# ---- Runtime stage -----------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

# Never run as root: a container escape should not land on a privileged uid.
RUN addgroup -S app && adduser -S -G app app
COPY --from=build /build/target/*.jar app.jar
RUN chown -R app:app /app
USER app

EXPOSE 8080

# MaxRAMPercentage rather than a fixed -Xmx: the JVM then sizes the heap from the
# container's cgroup memory limit, so the same image is correct at 512Mi and at 4Gi.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC -XX:MaxGCPauseMillis=100"

HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=3 \
  CMD wget -qO- http://localhost:8080/actuator/health | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
