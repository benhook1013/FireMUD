# Spring-cloud-gateway Service Proto (v1)

This directory contains version 1 protocol buffer definitions for the spring cloud gateway service.
They describe the gRPC API exposed by the service.

Generate Java stubs with `./gradlew generateProto` from the repository root.
For details see the [design docs](../../../design/architecture/microservices/spring-cloud-gateway/README.md).

New: gateway_management_service.proto defines remote route APIs.

`connect_token_replay_operator.proto` is the installation operator's private read and reopen surface for connect-token replay admission. It is served only on loopback by the [`playable-dev` browser connection](../../../design/architecture/microservices/spring-cloud-gateway/configuration.md#browser-connection).
