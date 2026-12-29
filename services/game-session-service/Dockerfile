ARG BASE_IMAGE=ghcr.io/benhook1013/firemud-base:latest@sha256:a7309b5c6c785ea9cf220faa672080cf386a414e458fc8a544b882a00e57f7ec
FROM ${BASE_IMAGE}
USER root
WORKDIR /app
COPY --chmod=644 *.jar /app/
# Gradle emits proof-only JARs alongside the executable Spring Boot JAR.
RUN set -e; \
    candidates="$(find /app -maxdepth 1 -type f -name 'game-session-service-*.jar' ! -name '*-plain.jar' ! -name '*-test-fixtures.jar' ! -name '*-classes-proof.jar')"; \
    test -n "${candidates}"; \
    test "$(printf '%s\n' "${candidates}" | wc -l)" -eq 1; \
    jar="${candidates}"; \
    test -n "${jar}"; \
    mv "${jar}" /app/app.jar; \
    find /app -maxdepth 1 -type f -name '*.jar' ! -name 'app.jar' -delete; \
    chown firemud:firemud /app/app.jar; \
    chmod 644 /app/app.jar
COPY --from=repo_root --chmod=755 dev-tools/wait-for-it.sh /usr/local/bin/wait-for-it.sh
COPY --from=repo_root --chmod=755 docker/start-service.sh /usr/local/bin/start-service.sh
USER firemud
# The tick executor keeps a batch open for both DRAINED and ENTITY_DISPATCHED effects.
LABEL net.firedevops.firemud.play.tick-effects="entity-dispatched-v1"
ENTRYPOINT ["/usr/local/bin/start-service.sh"]
