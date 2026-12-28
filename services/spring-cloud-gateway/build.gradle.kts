
import org.springframework.boot.gradle.tasks.run.BootRun

apply(from = "${rootDir}/gradle/proto-convention.gradle")

dependencies {
    annotationProcessor(libs.mapstruct.processor)
    annotationProcessor(libs.lombok)
    annotationProcessor(libs.lombok.mapstruct.binding)
    compileOnly(libs.lombok)
    compileOnly(libs.spotbugs.annotations)
    implementation(libs.mapstruct)
    implementation(libs.spring.boot.starter)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.cloud.gateway)
    implementation(libs.grpc.spring.boot.starter)
    implementation(libs.spring.boot.starter.data.redis.reactive)
    implementation(project(":common-platform-core"))
    implementation(project(":common-security"))
    implementation(project(":common-redis-contracts"))
    implementation(libs.jjwt.api)
    runtimeOnly(libs.jjwt.impl)
    runtimeOnly(libs.jjwt.jackson)
    runtimeOnly("io.grpc:grpc-netty:${libs.versions.grpc.get()}")
    implementation(libs.opentelemetry.api)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.exporter.otlp)
    testImplementation(testFixtures(project(":common-test-support")))
    testImplementation("io.projectreactor:reactor-test:3.9.1")
    testImplementation(libs.spring.boot.starter.websocket)
    testImplementation(libs.spring.boot.starter.webflux)
    testImplementation(libs.h2)
    testImplementation(libs.testcontainers.junit.jupiter)
    testRuntimeOnly("io.grpc:grpc-netty:${libs.versions.grpc.get()}")
}

tasks.named<BootRun>("bootRun") {
    val activeProfile =
        System.getProperty("spring.profiles.active") ?: System.getenv("SPRING_PROFILES_ACTIVE")

    if (!activeProfile.isNullOrBlank()) {
        systemProperty("spring.profiles.active", activeProfile)
    }
}
