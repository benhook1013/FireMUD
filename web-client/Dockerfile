# Build from the repository root: docker build -f web-client/Dockerfile .
# Dockerfile.dockerignore admits only frontend inputs and their shared TS config.
FROM node:24.24.0-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f AS build

WORKDIR /app/web-client
COPY web-client/package.json web-client/package-lock.json ./
RUN npm ci
COPY config/ts/tsconfig.base.json /app/config/ts/tsconfig.base.json
COPY web-client/ ./
# Vite also resolves the shared TS config; type checking runs in the frontend CI lane.
ARG VITE_STRIPE_PUBLISHABLE_KEY
RUN npm exec -- vite build

FROM ghcr.io/nginx/nginx-unprivileged:1.31.11-alpine3.24@sha256:7ed6972cf804e680256d3dabe6e60e74eb47ea5ca385e9bb82e49d534cc9d6c5

COPY web-client/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/web-client/dist/ /usr/share/nginx/html/

USER 101
EXPOSE 8080
