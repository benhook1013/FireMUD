# Build from the repository root: docker build -f web-client/Dockerfile .
# Dockerfile.dockerignore admits only frontend inputs and their shared TS config.
FROM node:26.15.1-alpine@sha256:5f34ae846dc28d3666d2929d94301a3cf79ca946c36f467525ee869dfb171e33 AS build

WORKDIR /app/web-client
COPY web-client/package.json web-client/package-lock.json ./
RUN npm ci
COPY config/ts/tsconfig.base.json /app/config/ts/tsconfig.base.json
COPY web-client/ ./
# Vite also resolves the shared TS config; type checking runs in the frontend CI lane.
ARG VITE_STRIPE_PUBLISHABLE_KEY
RUN npm exec -- vite build

FROM ghcr.io/nginx/nginx-unprivileged:1.30.5-alpine3.24@sha256:daa17b944bac2b578e962da4c61ad72a59233b3c63abea17113acaf4e6b9aea4

COPY web-client/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/web-client/dist/ /usr/share/nginx/html/

USER 101
EXPOSE 8080
