pluginManagement {
    repositories {
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "firemud"

include("common-data-runtime")
project(":common-data-runtime").projectDir = File("services/common-data-runtime")

include("common-platform-core")
project(":common-platform-core").projectDir = File("services/common-platform-core")

include("common-redis-contracts")
project(":common-redis-contracts").projectDir = File("services/common-redis-contracts")

include("common-saga")
project(":common-saga").projectDir = File("services/common-saga")

include("common-temporal")
project(":common-temporal").projectDir = File("services/common-temporal")

include("common-security")
project(":common-security").projectDir = File("services/common-security")

include("common-test-support")
project(":common-test-support").projectDir = File("services/common-test-support")

include("common-web-support")
project(":common-web-support").projectDir = File("services/common-web-support")

include("account-service")
project(":account-service").projectDir = File("services/account-service")

include("automation-scripting-service")
project(":automation-scripting-service").projectDir = File("services/automation-scripting-service")

include("entity-management-service")
project(":entity-management-service").projectDir = File("services/entity-management-service")

include("game-design-service")
project(":game-design-service").projectDir = File("services/game-design-service")

include("game-logic-service")
project(":game-logic-service").projectDir = File("services/game-logic-service")

include("game-session-service")
project(":game-session-service").projectDir = File("services/game-session-service")

include("logging-admin-service")
project(":logging-admin-service").projectDir = File("services/logging-admin-service")

include("recovery-controller-service")
project(":recovery-controller-service").projectDir = File("services/recovery-controller-service")

include("social-groups-service")
project(":social-groups-service").projectDir = File("services/social-groups-service")

include("spring-cloud-gateway")
project(":spring-cloud-gateway").projectDir = File("services/spring-cloud-gateway")

include("tcp-proxy-service")
project(":tcp-proxy-service").projectDir = File("services/tcp-proxy-service")

include("world-management-service")
project(":world-management-service").projectDir = File("services/world-management-service")

include("hosted-environment-identity-controller")
project(":hosted-environment-identity-controller").projectDir =
    file("services/hosted-environment-identity-controller")

val includeLoadTesting = providers.gradleProperty("includeLoadTesting")
    .map(String::toBooleanStrictOrNull)
    .orElse(true)
    .get()

if (includeLoadTesting) {
    include("load-testing")
    project(":load-testing").projectDir = File("dev-tools/load-testing")
}

// Source-only one-shot custodian; no runtime or deployment enrollment.
include("account-jwt-materializer")
project(":account-jwt-materializer").projectDir = file("k8s/account-jwt-materializer")
