# Build with the Gradle wrapper, so the build always uses the version this repo is pinned to.
FROM eclipse-temurin:21 AS build
WORKDIR /home/gradle/gropius-backend
ADD . .
ARG module
RUN ./gradlew --no-daemon clean ${module}:build

FROM eclipse-temurin:21
ARG module
# run as an unprivileged user (fixed uid, no login shell, no home directory content)
RUN groupadd --system --gid 10001 gropius \
    && useradd --system --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin gropius
WORKDIR /home/java
COPY --from=build /home/gradle/gropius-backend/${module}/build/libs/${module}.jar app.jar
USER 10001:10001
# exec form: java is PID 1 and receives SIGTERM directly (graceful shutdown)
ENTRYPOINT ["java", "-jar", "/home/java/app.jar"]
