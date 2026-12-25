# syntax=docker/dockerfile:1.7
# Build from repository root. Diagnostic image ONLY; not a production issuer.
FROM eclipse-temurin:21.0.13_9-jdk-noble@sha256:bc12ebd88ffa6dda0092940e179365b05aef8d813b867f9df5a1f168c9a44feb AS build
WORKDIR /workspace
COPY backend/.mvn/wrapper/maven-wrapper.properties backend/.mvn/wrapper/maven-wrapper.properties
COPY backend/mvnw backend/mvnw
COPY backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionPermitVerifier.java backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionPermitVerifier.java
COPY backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionAuthorityReader.java backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionAuthorityReader.java
COPY backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionTrustStore.java backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionTrustStore.java
COPY backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionFrozenManifest.java backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionFrozenManifest.java
COPY backend/src/main/java/ru/safeai/gateway/chat/service/ChatErasureLimits.java backend/src/main/java/ru/safeai/gateway/chat/service/ChatErasureLimits.java
COPY attestation-service/pom.xml attestation-service/pom.xml
COPY attestation-service/src/ attestation-service/src/
# Bootstrap only: bounded retries with visible download errors. Keep the pinned
# Wrapper and shared Maven cache; never retry or skip a failing package/test run.
# Java checks are mandatory; actual PostgreSQL integration runs outside the build.
RUN --mount=type=cache,target=/root/.m2 \
    set -eu; \
    cd backend; chmod +x mvnw; \
    for attempt in 1 2 3 4; do \
        if MVNW_VERBOSE=true timeout --kill-after=5s 90s ./mvnw --version; then break; fi; \
        if [ "$attempt" -eq 4 ]; then \
            echo "Maven Wrapper bootstrap failed after 4 attempts" >&2; exit 1; \
        fi; \
        sleep "$((attempt * 5))"; \
    done; \
    ./mvnw --batch-mode --no-transfer-progress -f ../attestation-service/pom.xml clean package

FROM eclipse-temurin:21.0.13_9-jre-noble@sha256:b4f9d2a0bc273417cf5219b7b832bbf0493ed500b7b57d5001d9f83374659060 AS runtime
LABEL org.opencontainers.image.title="SafeAI Attestation Lab" \
      org.opencontainers.image.description="Diagnostic only; no production permit issuer"
WORKDIR /app
RUN ID="" VERSION_ID="" && . /etc/os-release && \
    test "$ID" = ubuntu && test "$VERSION_ID" = 24.04 && \
    test ! -e /usr/bin/pebble && test ! -L /usr/bin/pebble && \
    apt-get -o Acquire::Retries=0 update && \
    apt-get -o Acquire::Retries=0 upgrade -y && \
    rm -rf /var/lib/apt/lists/* && \
    groupadd --system --gid 10001 safeai && \
    useradd --system --uid 10001 --gid safeai --home-dir /app --shell /usr/sbin/nologin safeai
COPY --from=build /workspace/attestation-service/target/safeai-attestation-lab.jar /app/app.jar
COPY --from=build /workspace/attestation-service/target/lib/ /app/lib/
USER 10001:10001
ENV LANG=C.UTF-8 LC_ALL=C.UTF-8 JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
STOPSIGNAL SIGTERM
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
CMD ["--help"]
