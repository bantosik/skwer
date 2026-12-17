# syntax=docker/dockerfile:1
# The Skwer server: one jar on a Java runtime cut down to the modules it uses.
# How to run it: docs/CONFIG.md, "Running in a container".

FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /src
# Gradle and the Kotlin compiler first, so a change of the code does not download them again.
COPY kotlin/gradlew kotlin/settings.gradle.kts kotlin/build.gradle.kts kotlin/
COPY kotlin/gradle kotlin/gradle
RUN cd kotlin && ./gradlew --no-daemon -q help
COPY kotlin/src kotlin/src
COPY client/dist client/dist
COPY docs docs
COPY examples examples
RUN cd kotlin && ./gradlew --no-daemon -q jar
# jdeps finds what the code names; Ed25519 (jdk.crypto.ec) and the signal handler (jdk.unsupported) it cannot see.
RUN jlink --add-modules "$(jdeps --ignore-missing-deps --print-module-deps --multi-release 21 kotlin/build/libs/skwer.jar),jdk.crypto.ec,jdk.unsupported" \
      --strip-debug --no-man-pages --no-header-files --compress=zip-9 --output /jre

FROM alpine:3.21
RUN adduser -D -H -u 10001 skwer && mkdir /data && chown skwer /data
COPY --from=build /jre /opt/jre
COPY --from=build /src/kotlin/build/libs/skwer.jar /app/skwer.jar
USER skwer
ENV SKWER_ADDR=:8080 SKWER_DATA=/data
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s CMD wget -qO /dev/null http://127.0.0.1:8080/health || exit 1
ENTRYPOINT ["/opt/jre/bin/java", "-XX:+ExitOnOutOfMemoryError", "-XX:MaxRAMPercentage=75", "-jar", "/app/skwer.jar"]
CMD ["serve"]
