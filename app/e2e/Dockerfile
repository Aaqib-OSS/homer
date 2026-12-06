# Test-runner image for the black-box E2E suite; the build context is the repo root, as for app/Dockerfile.
# Gradle and the :e2e dependencies warm in a layer before the test sources, so editing a test never re-downloads.

# The Gradle user home the image starts from: empty, unless a build passes its own as build context
# `gradle-home`, as CI's E2E job does with main's dependency cache (ADR-0084).
FROM scratch AS gradle-home

FROM eclipse-temurin:25-jdk-alpine-3.24@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78

RUN apk add --no-cache bash

WORKDIR /e2e

COPY app/gradle ./gradle
COPY app/gradlew app/gradle.properties app/settings.gradle.kts ./
COPY app/buildSrc ./buildSrc
COPY app/e2e/build.gradle.kts ./e2e/build.gradle.kts

COPY --from=gradle-home / /root/.gradle/

# Empty dirs stand in for the other projects and :e2e has no sources yet: this caches deps.
RUN mkdir -p app agentdebug homer-runner runner-protocol architecture && \
    ./gradlew :e2e:dependencies :e2e:testClasses --no-daemon

COPY app/e2e ./e2e

RUN ./gradlew :e2e:testClasses --no-daemon

# Without a server to test, the suite fails here rather than skipping every test and passing.
ENV E2E_REQUIRED=true

ENTRYPOINT ["./gradlew", ":e2e:test", "--no-daemon"]
