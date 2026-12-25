ARG BASE_IMAGE=ghcr.io/benhook1013/firemud-base:latest@sha256:a7309b5c6c785ea9cf220faa672080cf386a414e458fc8a544b882a00e57f7ec
FROM ${BASE_IMAGE}

WORKDIR /opt/firemud
COPY --chown=0:0 k8s/account-jwt-materializer/build/install/account-jwt-materializer/ /opt/firemud/account-jwt-materializer/
USER 0:0
RUN chmod -R a+rX /opt/firemud/account-jwt-materializer \
    && chmod -R a-w /opt/firemud/account-jwt-materializer \
    && chmod a+x /opt/firemud/account-jwt-materializer/bin/account-jwt-materializer

USER 1000:1000
ENTRYPOINT ["/opt/firemud/account-jwt-materializer/bin/account-jwt-materializer"]
