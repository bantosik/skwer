# syntax=docker/dockerfile:1
# The Skwer server: one jar on a Java runtime cut down to the modules it uses.
# How to run it: docs/CONFIG.md, "Running in a container".

FROM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS build
WORKDIR /src
# Gradle, the Kotlin compiler and the standard library first, in a layer of their own, so a change of the code
# does not download them again (CI keeps this layer in its build cache). Building a one-line stand-in program
# fetches everything the real build needs; Maven Central sometimes answers 429 Too Many Requests, so it is
# tried three times. The real build then runs --offline: it cannot reach Maven Central at all.
COPY kotlin/gradlew kotlin/settings.gradle.kts kotlin/build.gradle.kts kotlin/
COPY kotlin/gradle kotlin/gradle
RUN cd kotlin && mkdir -p src/main/kotlin && echo 'fun main() {}' >src/main/kotlin/Warm.kt \
 && for try in 1 2 3; do ./gradlew --no-daemon -q jar && break; [ "$try" = 3 ] && exit 1; sleep $((try * 30)); done \
 && rm -rf src build
COPY kotlin/src kotlin/src
COPY client/dist client/dist
COPY docs docs
COPY examples examples
RUN cd kotlin && ./gradlew --no-daemon --offline -q jar
# jdeps finds what the code names; Ed25519 (jdk.crypto.ec) and the signal handler (jdk.unsupported) it cannot see.
RUN jlink --add-modules "$(jdeps --ignore-missing-deps --print-module-deps --multi-release 21 kotlin/build/libs/skwer.jar),jdk.crypto.ec,jdk.unsupported" \
      --strip-debug --no-man-pages --no-header-files --compress=zip-9 --output /jre

FROM alpine:3.24@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf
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
