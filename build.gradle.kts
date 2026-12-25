import com.github.gradle.node.npm.task.NpmTask
import com.github.gradle.node.task.NodeTask
import com.github.spotbugs.snom.SpotBugsTask
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import java.io.File
import java.net.URI
import groovy.json.JsonSlurper
import org.gradle.buildconfiguration.tasks.UpdateDaemonJvm
import org.gradle.platform.Architecture
import org.gradle.platform.BuildPlatformFactory
import org.gradle.platform.OperatingSystem
import org.flywaydb.gradle.FlywayExtension
import org.springframework.boot.gradle.tasks.run.BootRun
import org.gradle.testing.jacoco.tasks.JacocoReport

buildscript {
    repositories {
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
    }
    dependencies {
        // The Flyway Gradle plugin resolves database support from the buildscript classpath,
        // not from each service's runtime dependencies.
        classpath("org.flywaydb:flyway-database-postgresql:13.15.0")
        classpath("org.postgresql:postgresql:42.7.15")
    }
}

plugins {
    java
    id("com.github.node-gradle.node") version "7.1.0"
    alias(libs.plugins.protobuf) apply false
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.flyway) apply false
    id("com.diffplug.spotless") version "8.12.0"
    id("checkstyle")
    id("com.github.spotbugs") version "6.5.15"
    jacoco
}

node {
    version.set(
        providers.fileContents(layout.projectDirectory.file(".node-version"))
            .asText
            .get()
            .trim()
    )
    // Don't download Node in CI; use the version provided by the environment
    download.set(System.getenv("CI") == null)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

// The maintenance helper validates official Adoptium metadata; Gradle owns serialization.
providers.gradleProperty("daemonJvmDownloadUrlsFile").orNull?.let { metadataPath ->
    val metadata = JsonSlurper().parse(file(metadataPath)) as Map<*, *>
    val urls = metadata.entries.associate { (platform, url) ->
        val parts = (platform as String).split(".")
        require(parts.size == 2) { "Invalid daemon JVM platform" }
        BuildPlatformFactory.of(Architecture.valueOf(parts[1]), OperatingSystem.valueOf(parts[0])) to URI(url as String)
    }
    tasks.named<UpdateDaemonJvm>("updateDaemonJvm") {
        toolchainDownloadUrls.set(urls)
    }
}

// Compile the actual remote Buf output against the same catalog-managed Java runtimes.
// Service builds retain their canonical Gradle protoc generation path.
val bufGeneratedJavaClasspath = configurations.create("bufGeneratedJavaClasspath")

dependencies {
    bufGeneratedJavaClasspath(libs.protobuf.java)
    bufGeneratedJavaClasspath(libs.grpc.protobuf)
    bufGeneratedJavaClasspath(libs.grpc.stub)
    bufGeneratedJavaClasspath("javax.annotation:javax.annotation-api:1.3.2")
}

tasks.register<JavaCompile>("compileBufGeneratedJava") {
    description = "Verify remote Buf Java output against the catalog runtimes on Java 25"
    group = "verification"
    source(fileTree(providers.gradleProperty("bufGeneratedJavaDir").getOrElse("protos/gen/java")) { include("**/*.java") })
    classpath = bufGeneratedJavaClasspath
    destinationDirectory.set(layout.buildDirectory.dir("buf-generated-classes"))
    options.release.set(25)
    javaCompiler.set(javaToolchains.compilerFor {
        languageVersion.set(JavaLanguageVersion.of(25))
    })
}

val fullCheck = project.hasProperty("fullCheck") || System.getenv("CI") != null
val slowServiceCiPartitionCounts = mapOf("account-service" to 4, "game-session-service" to 4, "world-management-service" to 2)
val slowServiceCiModules = slowServiceCiPartitionCounts.keys
val slowServiceCiPartition = providers.gradleProperty("slowServiceCiPartition").orNull
val slowServiceCiPartitionModule = providers.gradleProperty("slowServiceCiPartitionModule").orNull
if ((slowServiceCiPartition == null) != (slowServiceCiPartitionModule == null)) {
    throw GradleException("slowServiceCiPartition and slowServiceCiPartitionModule must be supplied together")
}
if (slowServiceCiPartitionModule != null) {
    val partitionCount = slowServiceCiPartitionCounts[slowServiceCiPartitionModule]
        ?: throw GradleException("slowServiceCiPartitionModule must name an allowed slow service")
    if (slowServiceCiPartition !in (1..partitionCount).map { it.toString() }) {
        throw GradleException("slowServiceCiPartition is outside the selected module partition range")
    }
}

val checkstyleToolVersion = "14.5.0"
val spotbugsToolVersion = "4.10.5"
val platformSettingsMetadataFiles = listOf(
    file("services/game-session-service/src/main/resources/META-INF/additional-spring-configuration-metadata.json"),
    file("services/game-logic-service/src/main/resources/META-INF/additional-spring-configuration-metadata.json")
)
val platformSettingsPublicationSpec = file("config/settings/platform-settings-publication.json")
val platformSettingsGeneratorScript = file("dev-tools/docs/generate-platform-settings-docs.py")
val checkedInPlatformSettingsSchema = file("design/architecture/generated/platform-settings-schema.json")
val checkedInPlatformSettingsReference = file("design/architecture/generated/platform-settings-reference.md")

allprojects {
    repositories {
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
    }
}

checkstyle {
    configFile = rootProject.file("config/checkstyle/checkstyle.xml")
    toolVersion = checkstyleToolVersion
}

spotbugs {
    toolVersion.set(spotbugsToolVersion)
    // Preserve full analysis while keeping the auxiliary classpath out of one OS-limited argument.
    useAuxclasspathFile.set(true)
}

subprojects {
    apply(plugin = "java")
    apply(plugin = "com.diffplug.spotless")
    apply(plugin = "checkstyle")
    apply(plugin = "com.github.spotbugs")
    apply(plugin = "jacoco")
    group = "net.firedevops.firemud"
    version = project.property("version") as String

    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")

    plugins.withId("java") {
        the<JavaPluginExtension>().toolchain.languageVersion.set(JavaLanguageVersion.of(25))
        val sourceSets = the<SourceSetContainer>()
        sourceSets.named("test") {
            compileClasspath += sourceSets.named("main").get().output
            runtimeClasspath += output + sourceSets.named("main").get().output
        }
        val integrationTestsDir = file("src/test/java/integration")
        val crossServiceTestsDir = file("src/test/java/crossservice")
        val categorizedTestRootsExist = integrationTestsDir.exists() || crossServiceTestsDir.exists()
        tasks.withType<JavaCompile>().configureEach {
            options.release.set(25)
            if (name.contains("Test")) {
                // Ignore the current @MockBean removal warnings until Spring Boot 4.0 lands so tests stay clean.
                options.compilerArgs.add("-Xlint:-removal")
            }
        }
        testing {
            suites {
                named<JvmTestSuite>("test") {
                    useJUnitJupiter()
                    sources {
                        java {
                            setSrcDirs(listOf(file("src/test/java")))
                            exclude("integration/**", "crossservice/**")
                        }
                        resources {
                            setSrcDirs(listOf(file("src/test/resources")))
                        }
                    }
                }

                if (integrationTestsDir.exists()) {
                    register<JvmTestSuite>("integrationTest") {
                        useJUnitJupiter()
                        dependencies {
                            implementation(project())
                        }
                        sources {
                            java.setSrcDirs(listOf(integrationTestsDir))
                            resources.setSrcDirs(listOf(file("src/test/resources")))
                        }
                        targets {
                            all {
                                testTask.configure {
                                    shouldRunAfter(tasks.named("test"))
                                }
                            }
                        }
                    }
                    configurations.named("integrationTestImplementation").configure {
                        extendsFrom(configurations.named("testImplementation").get())
                    }
                    configurations.named("integrationTestRuntimeOnly").configure {
                        extendsFrom(configurations.named("testRuntimeOnly").get())
                    }
                    tasks.named("check") {
                        dependsOn("integrationTest")
                    }
                }

                if (crossServiceTestsDir.exists()) {
                    register<JvmTestSuite>("crossServiceTest") {
                        useJUnitJupiter()
                        dependencies {
                            implementation(project())
                        }
                        sources {
                            java.setSrcDirs(listOf(crossServiceTestsDir))
                            resources.setSrcDirs(listOf(file("src/test/resources")))
                        }
                        targets {
                            all {
                                testTask.configure {
                                    shouldRunAfter(tasks.named("test"))
                                }
                            }
                        }
                    }
                    configurations.named("crossServiceTestImplementation").configure {
                        extendsFrom(configurations.named("testImplementation").get())
                    }
                    configurations.named("crossServiceTestRuntimeOnly").configure {
                        extendsFrom(configurations.named("testRuntimeOnly").get())
                    }
                    tasks.named("check") {
                        dependsOn("crossServiceTest")
                    }
                }
            }
        }
        if (categorizedTestRootsExist) {
            tasks.withType<JavaCompile>().configureEach {
                if (name == "compileTestJava" || name == "compileIntegrationTestJava" || name == "compileCrossServiceTestJava") {
                    // Categorized test roots have produced stale cache hits where selectors miss real test classes.
                    outputs.cacheIf { false }
                }
            }
        }
    }

    if (projectDir.parentFile.name == "services" &&
        !name.startsWith("common-") &&
        name != "hosted-environment-identity-controller") {
        apply(plugin = "org.springframework.boot")
        apply(plugin = "org.flywaydb.flyway")

        dependencies {
            implementation(libs.findLibrary("spring.boot.flyway").get())
            implementation(libs.findLibrary("flyway-core").get())
            implementation(libs.findLibrary("flyway-database-postgresql").get())
            implementation(libs.findLibrary("postgresql").get())
            add("developmentOnly", libs.findLibrary("h2").get())
            testRuntimeOnly(libs.findLibrary("h2").get())
        }

        tasks.named<BootRun>("bootRun") {
            val activeProfile =
                System.getProperty("spring.profiles.active")
                    ?: System.getenv("SPRING_PROFILES_ACTIVE")
            if (!activeProfile.isNullOrBlank()) {
                systemProperty("spring.profiles.active", activeProfile)
            }
        }

        tasks.withType<Test>().configureEach {
            systemProperty(
                "spring.profiles.active",
                System.getProperty("spring.profiles.active") ?: System.getenv("SPRING_PROFILES_ACTIVE") ?: "test"
            )
        }

        extensions.configure(FlywayExtension::class.java) {
            configurations = arrayOf("runtimeClasspath")
        }
    }

    dependencies {
        implementation(platform(libs.findLibrary("spring-boot-dependencies").get()))
        testImplementation(platform(libs.findLibrary("spring-boot-dependencies").get()))
        implementation(platform(libs.findLibrary("jackson-2-bom").get()))
        implementation(platform(libs.findLibrary("jackson-3-bom").get()))
        testImplementation(platform(libs.findLibrary("jackson-2-bom").get()))
        testImplementation(platform(libs.findLibrary("jackson-3-bom").get()))
        implementation(libs.findLibrary("protobuf-java").get())
        implementation(libs.findLibrary("grpc-netty-shaded").get())
        implementation(libs.findLibrary("grpc-protobuf").get())
        implementation(libs.findLibrary("grpc-stub").get())
        implementation("javax.annotation:javax.annotation-api:1.3.2")
        testImplementation(libs.findLibrary("spring-boot-starter-test").get())
        testImplementation(libs.findLibrary("spring-boot-starter-restclient-test").get())
        testImplementation(libs.findLibrary("spring-boot-resttestclient").get())
        testImplementation(libs.findLibrary("spring-boot-starter-webmvc-test").get())
        testRuntimeOnly(libs.findLibrary("junit-platform-launcher").get())
        if (projectDir.parentFile.name == "services" && !name.startsWith("common-")) {
            testImplementation(testFixtures(project(":common-test-support")))
        }
    }

    plugins.withId("java-test-fixtures") {
        dependencies {
            add("testFixturesImplementation", platform(libs.findLibrary("jackson-2-bom").get()))
            add("testFixturesImplementation", platform(libs.findLibrary("jackson-3-bom").get()))
        }
    }

    val testcontainersVersion = libs.findVersion("testcontainers").get().requiredVersion
    val tomcatVersion = libs.findVersion("tomcat").get().requiredVersion
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.testcontainers") {
                useVersion(testcontainersVersion)
                because("Testcontainers modules must resolve on one catalog-managed version train")
            }
            if (requested.group == "org.apache.tomcat" || requested.group == "org.apache.tomcat.embed") {
                useVersion(tomcatVersion)
                because("Tomcat modules must resolve on one catalog-managed security patch train")
            }
        }
    }

    spotless {
        java {
            // Keep formatter upgrades limited to layout; do not rewrite Java syntax.
            googleJavaFormat(libs.findVersion("google-java-format").get().requiredVersion).cleanup(false)
            targetExclude("build/generated/**", "build/generated-src/**")
        }
    }

    checkstyle {
        configFile = rootProject.file("config/checkstyle/checkstyle.xml")
        toolVersion = checkstyleToolVersion
    }

    spotbugs {
        toolVersion.set(spotbugsToolVersion)
        useAuxclasspathFile.set(true)
    }

    // --- Gate Checkstyle & SpotBugs ---
    tasks.withType<Checkstyle>().configureEach {
        enabled = fullCheck
    }

    tasks.withType<SpotBugsTask>().configureEach {
        enabled = fullCheck
        reports.create("xml") {
            required.set(true)
        }
        excludeFilter.set(rootProject.file("config/spotbugs/spotbugs-exclude.xml"))
        when (name) {
            "spotbugsMain" -> dependsOn("compileJava", "processResources")
            "spotbugsTest" -> dependsOn("compileTestJava", "processTestResources")
            "spotbugsIntegrationTest" -> dependsOn("compileIntegrationTestJava", "processIntegrationTestResources")
            "spotbugsCrossServiceTest" -> dependsOn("compileCrossServiceTestJava", "processCrossServiceTestResources")
        }
        // Exclude generated sources and protobuf-generated packages from analysis
        val generatedDir = "${File.separator}generated${File.separator}"
        val protoAndJooqPackages = listOf(
            "net/firedevops/firemud/**/v1/**",
            "net/firedevops/firemud/**/jooq/**"
        )
        val originalClassDirs = classDirs.files
        classDirs.setFrom(
            originalClassDirs
                .filterNot { it.path.contains(generatedDir) }
                .map { fileTree(it) { exclude(protoAndJooqPackages) } }
        )
        // Keep source roots unexpanded so -sourcepath stays a compact argument.
        sourceDirs.setFrom(
            sourceDirs.files
                .filterNot { it.path.contains(generatedDir) }
        )
        auxClassPaths.from(originalClassDirs)
    }

    // Gate Spotless checks behind fullCheck (CI or -PfullCheck)
    tasks.matching { it.name.startsWith("spotless") && it.name.endsWith("Check") }
    .configureEach { enabled = fullCheck }

    tasks.withType<Test>().configureEach {
        testLogging {
            exceptionFormat = TestExceptionFormat.FULL
            showExceptions = true
            showCauses = true
            showStackTraces = true
        }
        // A stuck test fails by name after ten minutes, with a dump of every thread. JUnit does this
        // by interrupting it; StuckTestGuard ends the JVM where that cannot help.
        systemProperty("junit.jupiter.execution.timeout.default", "10 m")
        systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
        systemProperty("firemud.test.stuck-minutes", "15")
    }

    tasks.test {
        useJUnitPlatform()
    }

    val coverageTestTaskNames = buildList {
        add("test")
        if (file("src/test/java/integration").exists()) add("integrationTest")
        if (file("src/test/java/crossservice").exists()) add("crossServiceTest")
    }
    val slowServiceCiCoverageAggregate =
        providers.gradleProperty("slowServiceCiCoverageAggregate").orNull
    val slowServiceCiCoverageClassesDirectory =
        providers.gradleProperty("slowServiceCiCoverageClassesDirectory").orNull
    if (
        slowServiceCiCoverageAggregate != null &&
        slowServiceCiCoverageAggregate !in slowServiceCiModules
    ) {
        throw GradleException("slowServiceCiCoverageAggregate must name an allowed slow service")
    }
    val verifiedSlowServiceCiClassesDirectory =
        if (project.name == slowServiceCiCoverageAggregate) {
            val configuredDirectory = slowServiceCiCoverageClassesDirectory
                ?: throw GradleException(
                    "slowServiceCiCoverageClassesDirectory is required for coverage aggregation"
                )
            val configuredFile = file(configuredDirectory).canonicalFile
            val expectedFile = layout.buildDirectory.dir("slow-service-ci-verified-classes")
                .get().asFile.canonicalFile
            if (configuredFile != expectedFile) {
                throw GradleException(
                    "slowServiceCiCoverageClassesDirectory must use the verified build output"
                )
            }
            configuredFile
        } else {
            null
        }
    if (project.name == slowServiceCiPartitionModule) {
        tasks.withType<Test>().configureEach {
            // Physical isolation tasks apply the class chosen by the integrationTest manifest.
            if (project.name in setOf("game-session-service", "account-service") &&
                name == "integrationTestIsolated"
            ) {
                return@configureEach
            }
            val selectorFile = layout.buildDirectory.file(
                "slow-service-ci-partition/" + project.name +
                    "/partition-$slowServiceCiPartition/$name.txt"
            ).get().asFile
            if (!selectorFile.isFile) {
                throw GradleException("Slow-service test selector is missing for $name: $selectorFile")
            }
            val selectedClasses = selectorFile.readLines().filter(String::isNotBlank)
            if (selectedClasses.isEmpty()) {
                enabled = false
            } else {
                val includePatterns = selectedClasses.flatMap { className ->
                    listOf(className, "$className${'$'}*")
                }
                filter.setIncludePatterns(*includePatterns.toTypedArray())
                filter.setFailOnNoMatchingTests(false)
            }
        }
    }
    tasks.named<JacocoReport>("jacocoTestReport") {
        enabled = fullCheck
        dependsOn(coverageTestTaskNames)
        executionData.setFrom(
            coverageTestTaskNames.map { taskName ->
                layout.buildDirectory.file("jacoco/$taskName.exec")
            }
        )
        if (project.name == slowServiceCiCoverageAggregate) {
            val measuredClassesDirectory = requireNotNull(verifiedSlowServiceCiClassesDirectory)
            setDependsOn(emptyList<String>())
            executionData.setFrom(
                fileTree(layout.buildDirectory.dir("slow-service-ci-partition-inputs")) {
                    include("**/jacoco/*.exec")
                }
            )
            val measuredClassFiles = fileTree(measuredClassesDirectory) {
                include("**/*.class")
            }
            classDirectories.setFrom(
                measuredClassFiles
            )
            doFirst {
                if (!measuredClassesDirectory.isDirectory || measuredClassFiles.isEmpty) {
                    throw GradleException("verified slow-service production classes are missing")
                }
            }
        }
        reports {
            xml.required.set(true)
            csv.required.set(false)
            html.required.set(true)
        }
    }

    tasks.named("check") {
        if (fullCheck) dependsOn("jacocoTestReport")
    }
}

// Reuse the checked-in npm authority instead of resolving a separate npx tool version.
val openApiToolingDir = layout.projectDirectory.dir("config/openapi")
val installMarkdownLint = tasks.register<NpmTask>("installMarkdownLint") {
    workingDir.set(openApiToolingDir.asFile)
    npmCommand.set(listOf("ci", "--include=dev", "--ignore-scripts", "--no-audit", "--no-fund"))
}

// Execute the installed package's declared bin directly, with no registry fallback.
val markdownLintScript = openApiToolingDir.file("node_modules/markdownlint-cli2/markdownlint-cli2-bin.mjs")
val markdownLintConfigArgs = listOf("--config", "config/markdownlint/.markdownlint-cli2.jsonc")

tasks.register<NodeTask>("lintMarkdown") {
    dependsOn(installMarkdownLint)
    workingDir.set(layout.projectDirectory)
    script.set(markdownLintScript)
    args.set(markdownLintConfigArgs + "**/*.md")
}

tasks.register<NodeTask>("lintMarkdownFix") {
    dependsOn(installMarkdownLint)
    workingDir.set(layout.projectDirectory)
    script.set(markdownLintScript)
    args.set(markdownLintConfigArgs + listOf("--fix", "**/*.md"))
}

tasks.register<Exec>("linkCheck") {
    commandLine("bash", "./dev-tools/docs/link-check.sh")
    environment("CHECK_EXTERNAL_LINKS", if (fullCheck) "1" else "0")
}

tasks.register<Exec>("checkFlywayVersions") {
    group = "verification"
    description = "Checks combined Flyway migration versions and additions against an immutable parent when available."
    val baseRef = providers.gradleProperty("flywayBaseRef").orNull
    commandLine(
        listOf("bash", "dev-tools/validation/check-flyway-versions.sh") +
            if (baseRef != null) listOf("--base-ref", baseRef) else emptyList<String>()
    )
}

tasks.register<Exec>("checkGrpcTransportConfig") {
    group = "verification"
    description = "Checks gRPC transport configuration for stale server TLS property usage."
    commandLine("bash", "dev-tools/validation/check-grpc-transport-config.sh")
}

tasks.register<Exec>("checkGrpcPublicMethods") {
    group = "verification"
    description = "Checks gRPC public-method allowlists against proto declarations."
    commandLine("bash", "dev-tools/validation/check-grpc-public-methods.sh")
}

tasks.register<Exec>("checkProtoTimeFields") {
    group = "verification"
    description = "Checks proto time-related field names for explicit time domains or units."
    commandLine("python3", "dev-tools/validation/check-proto-time-fields.py")
}

tasks.register<Exec>("validateObservabilityContract") {
    group = "verification"
    description = "Validates the design-level observability contract (metric names/labels) against dashboards and snippets."
    commandLine("python3", "dev-tools/observability/validate-observability-contract.py")
}

tasks.register<Exec>("updatePlatformSettingsDocs") {
    group = "documentation"
    description = "Regenerates and updates the checked-in surfaced platform settings schema and Markdown reference."
    inputs.files(platformSettingsMetadataFiles + listOf(platformSettingsPublicationSpec, platformSettingsGeneratorScript))
    outputs.files(checkedInPlatformSettingsSchema, checkedInPlatformSettingsReference)
    commandLine(
        "python3",
        "dev-tools/docs/generate-platform-settings-docs.py",
        "--mode",
        "write"
    )
}

tasks.register<Exec>("verifyPlatformSettingsDocs") {
    group = "verification"
    description = "Fails if the checked-in surfaced platform settings docs drift from the generator inputs."
    inputs.files(platformSettingsMetadataFiles + listOf(platformSettingsPublicationSpec, platformSettingsGeneratorScript, checkedInPlatformSettingsSchema, checkedInPlatformSettingsReference))
    mustRunAfter("updatePlatformSettingsDocs")
    commandLine(
        "python3",
        "dev-tools/docs/generate-platform-settings-docs.py",
        "--mode",
        "check"
    )
}

tasks.named("check") {
    // Always run Markdown lint and link checks; they are relatively fast.
    dependsOn(
        "lintMarkdown",
        "linkCheck",
        "checkFlywayVersions",
        "checkGrpcTransportConfig",
        "checkGrpcPublicMethods",
        "checkProtoTimeFields",
        "validateObservabilityContract",
        "verifyPlatformSettingsDocs"
    )
    if (fullCheck) {
        dependsOn(
            "checkstyleMain",
            "spotbugsMain",
            "jacocoTestReport"
        )
    }
}

tasks.register("crossServiceTest") {
    group = "verification"
    description = "Runs the cross-service LOOK regression suites."
    dependsOn(":game-session-service:crossServiceTest", ":tcp-proxy-service:crossServiceTest")
}

tasks.register("codeqlClasses") {
    group = "build"
    description = "Compiles the source sets needed for CodeQL analysis without running tests."
    dependsOn(
        subprojects.map { project -> "${project.path}:classes" }
    )
}

tasks.register<Exec>("buildBaseImage") {
    commandLine(
        "docker",
        "build",
        "-f",
        "docker/base.Dockerfile",
        "-t",
        "ghcr.io/benhook1013/firemud-base:latest",
        "."
    )
}

tasks.register<Exec>("buildPgDumpCronImage") {
    commandLine(
        "docker",
        "build",
        "-f",
        "docker/pg-dump-cron.Dockerfile",
        "-t",
        "pg-dump-cron:0.1.0",
        "."
    )
}

tasks.register("buildDockerImages") {
    dependsOn(
        "buildBaseImage",
        "buildPgDumpCronImage",
        "buildHostedEnvironmentIdentityControllerImage",
        ":account-service:bootBuildImage",
        ":automation-scripting-service:bootBuildImage",
        ":entity-management-service:bootBuildImage",
        ":game-design-service:bootBuildImage",
        ":game-logic-service:bootBuildImage",
        ":game-session-service:bootBuildImage",
        ":logging-admin-service:bootBuildImage",
        ":social-groups-service:bootBuildImage",
        ":spring-cloud-gateway:bootBuildImage",
        ":tcp-proxy-service:bootBuildImage",
        ":world-management-service:bootBuildImage"
    )
}

tasks.register("buildHostedEnvironmentIdentityControllerImage") {
    group = "build"
    description = "Builds the Kubernetes hosted-environment identity controller image."
    dependsOn(":hosted-environment-identity-controller:bootBuildImage")
}

tasks.register("buildDockerImagesSmoke") {
    dependsOn(
        "buildBaseImage",
        ":account-service:bootBuildImage",
        ":entity-management-service:bootBuildImage",
        ":game-logic-service:bootBuildImage",
        ":game-session-service:bootBuildImage",
        ":spring-cloud-gateway:bootBuildImage",
        ":tcp-proxy-service:bootBuildImage",
        ":world-management-service:bootBuildImage"
    )
}

tasks.register<Exec>("generateDevCerts") {
    commandLine("bash", "dev-tools/certs/generate-dev-certs.sh")
}

val localComposeMtlsCertRoot = providers.provider {
    System.getenv("FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT")?.takeIf { it.isNotBlank() }
        ?: run {
            val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.local/share"
            "$dataHome/firemud/local-compose-mtls"
        }
}

tasks.register<Exec>("ensureLocalComposeMtlsCerts") {
    val certificateRoot = localComposeMtlsCertRoot.get()
    environment("FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT", certificateRoot)
    commandLine("bash", "dev-tools/certs/ensure-local-compose-mtls.sh", certificateRoot)
}

tasks.register<Exec>("ensureLocalComposeEnv") {
    commandLine("bash", "dev-tools/ensure-local-compose-env.sh")
}

tasks.register<Exec>("devUp") {
    val certificateRoot = localComposeMtlsCertRoot.get()
    dependsOn("ensureLocalComposeMtlsCerts", "buildDockerImages", "ensureLocalComposeEnv")
    environment("FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT", certificateRoot)
    commandLine(
        "docker",
        "compose",
        "-f",
        "docker/docker-compose.yml",
        "-f",
        "docker/docker-compose.override.yml",
        "-f",
        "docker/docker-compose.local-images.override.yml",
        "-f",
        "docker/docker-compose.local-mtls.override.yml",
        "up",
        "-d",
        "--wait",
        "--wait-timeout",
        "180",
        "--no-build",
        "postgres",
        "redis-coord",
        "redis-cache",
        "minio",
        "redisinsight",
        "pg-dump-cron",
        "account-service",
        "gateway",
        "automation-scripting-service",
        "entity-management-service",
        "game-design-service",
        "game-logic-service",
        "game-session-service",
        "logging-admin-service",
        "social-groups-service",
        "tcp-proxy-service",
        "world-management-service"
    )
}

tasks.register<Exec>("devDown") {
    val certificateRoot = localComposeMtlsCertRoot.get()
    environment("FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT", certificateRoot)
    commandLine(
        "docker",
        "compose",
        "-f",
        "docker/docker-compose.yml",
        "-f",
        "docker/docker-compose.override.yml",
        "-f",
        "docker/docker-compose.local-images.override.yml",
        "-f",
        "docker/docker-compose.local-mtls.override.yml",
        "down"
    )
}

tasks.register<Exec>("erd") {
    commandLine("bash", "dev-tools/docs/generate-erd.sh")
}

tasks.register<Exec>("seed") {
    commandLine("bash", "dev-tools/seed/seed.sh")
}
