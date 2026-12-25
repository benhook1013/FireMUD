plugins {
    `java-library`
    `java-test-fixtures`
    alias(libs.plugins.spring.boot) apply false
}

dependencies {
    testImplementation(project(":common-platform-core"))
    testImplementation(libs.spring.boot.starter.webflux)
    testImplementation(libs.testcontainers.postgresql)
    testFixturesImplementation(project(":common-platform-core"))
    testFixturesImplementation(libs.bouncycastle.pkix)
    testFixturesImplementation(libs.spring.boot.starter.test)
    testFixturesImplementation(libs.spring.boot.starter.webflux)
    testFixturesImplementation(libs.spring.boot.starter.websocket)
    testFixturesImplementation(libs.testcontainers.junit.jupiter)
    testFixturesImplementation(libs.testcontainers.postgresql)
    testFixturesCompileOnly(libs.spotbugs.annotations)
    // Only the first-walk startup contract uses these; every service under test already has them.
    testFixturesCompileOnly(libs.opentelemetry.api)
    testFixturesCompileOnly(libs.spring.boot.starter.actuator)
    testFixturesCompileOnly(libs.grpc.spring.boot.starter)
    testFixturesCompileOnly(libs.junit.platform.launcher)
    testImplementation(libs.junit.platform.launcher)
    testFixturesImplementation("io.grpc:grpc-netty-shaded:${libs.versions.grpc.get()}")
}
