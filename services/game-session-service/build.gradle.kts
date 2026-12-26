plugins {
    `java-test-fixtures`
    id("net.firedevops.firemud.jooq-conventions")
    id("net.firedevops.firemud.stateful-service-conventions")
}

import com.google.gradle.osdetector.OsDetector
import java.io.File
import java.nio.file.Files
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.application.tasks.CreateStartScripts
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.springframework.boot.gradle.tasks.run.BootRun

abstract class MigrationDriverTestClasspathArgumentProvider : CommandLineArgumentProvider {
    @get:Classpath abstract val testClasspath: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> =
        listOf("-Dfiremud.migration-driver-test-classpath=${testClasspath.asPath}")
}

@CacheableTask
abstract class GenerateServiceProtoTask @Inject constructor(
    private val archives: ArchiveOperations,
    private val files: FileSystemOperations,
    private val processes: ExecOperations,
) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val protoSources: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val importedProtos: ConfigurableFileCollection

    @get:Internal
    abstract val protoRoots: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val protoc: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val grpc: RegularFileProperty

    @get:Classpath
    abstract val standardProtos: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val staging = Files.createTempDirectory(temporaryDir.toPath(), "protoc-").toFile()
        try {
            val generated = staging.resolve("generated")
            val java = generated.resolve("java").apply { mkdirs() }
            val grpcJava = generated.resolve("grpc").apply { mkdirs() }
            if (!protoSources.isEmpty) {
                val includes = staging.resolve("includes")
                files.copy {
                    from(archives.zipTree(standardProtos.get().asFile)) { include("google/protobuf/**/*.proto") }
                    into(includes)
                }
                val compiler = stageExecutable(protoc.get().asFile, staging)
                val grpcPlugin = stageExecutable(grpc.get().asFile, staging)
                val arguments = staging.resolve("protoc.args")
                arguments.writeText(
                    buildList {
                        (protoRoots.files.filter(File::isDirectory) + includes).forEach { add("--proto_path=${it.absolutePath}") }
                        add("--plugin=protoc-gen-grpc=${grpcPlugin.absolutePath}")
                        add("--java_out=${java.absolutePath}")
                        add("--grpc_out=@generated=omit:${grpcJava.absolutePath}")
                        protoSources.files.map { it.absolutePath }.sorted().forEach(::add)
                    }.joinToString("\n", postfix = "\n")
                )
                processes.exec {
                    executable(compiler)
                    workingDir(staging)
                    args("@${arguments.absolutePath}")
                }.assertNormalExitValue()
            }
            // Publish only successful generation and drop stubs for deleted or renamed schemas.
            files.sync {
                from(generated)
                into(outputDirectory.get())
            }
        } finally {
            files.delete { delete(staging) }
        }
    }

    private fun stageExecutable(artifact: File, staging: File): File {
        val executable = artifact.copyTo(staging.resolve(artifact.name))
        check(executable.setExecutable(true) || executable.canExecute()) {
            "Cannot make ${executable.name} executable"
        }
        return executable
    }
}

apply(plugin = "com.google.osdetector")
val protoToolClassifier = extensions.getByType<OsDetector>().classifier

fun protobufArtifact(coordinate: String) = layout.file(
    configurations.detachedConfiguration(dependencies.create(coordinate))
        .apply { isTransitive = false }
        .elements.map { it.single().asFile }
)

val protocArtifact = protobufArtifact(
    "com.google.protobuf:protoc:${libs.versions.protobuf.get()}:${protoToolClassifier}@exe"
)
val grpcArtifact = protobufArtifact(
    "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}:${protoToolClassifier}@exe"
)
val standardProtobufIncludes = protobufArtifact(
    "com.google.protobuf:protobuf-java:${libs.versions.protobuf.get()}"
)
val sharedProtoDirectory = rootProject.layout.projectDirectory.dir("protos")
val sharedProtoSources = sharedProtoDirectory.asFileTree.matching { include("**/*.proto") }

sourceSets.configureEach {
    val sourceSet = name
    val main = sourceSet == SourceSet.MAIN_SOURCE_SET_NAME
    val localProtoDirectory = layout.projectDirectory.dir("src/${sourceSet}/proto")
    val localProtoSources = localProtoDirectory.asFileTree.matching { include("**/*.proto") }
    val generate = tasks.register<GenerateServiceProtoTask>(getTaskName("generate", "Proto")) {
        group = "build"
        description = "Generate Java protobuf messages and gRPC stubs for ${sourceSet}."
        protoSources.from(localProtoSources)
        if (main) {
            protoSources.from(sharedProtoSources)
        } else {
            importedProtos.from(sharedProtoSources)
        }
        protoRoots.from(localProtoDirectory, sharedProtoDirectory)
        protoc.set(protocArtifact)
        grpc.set(grpcArtifact)
        standardProtos.set(standardProtobufIncludes)
        outputDirectory.set(layout.buildDirectory.dir("generated/sources/proto/${sourceSet}"))
    }
    java.srcDir(generate.flatMap { it.outputDirectory.dir("java") })
    java.srcDir(generate.flatMap { it.outputDirectory.dir("grpc") })
    tasks.named<ProcessResources>(processResourcesTaskName) {
        from(localProtoSources)
        if (main) from(sharedProtoSources)
    }
}

tasks.named<JavaCompile>("compileJava") {
    options.isIncremental = false
}

tasks.named("spotlessJava") {
    dependsOn("generateProto")
}

dependencies {
    annotationProcessor(libs.spring.boot.configuration.processor)
    // Resolve the annotations declared provided/optional by the pinned jOOQ API during analysis.
    compileOnly(libs.jetbrains.annotations)
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation(libs.spring.boot.starter.websocket)
    implementation(project(":common-saga"))
    implementation(project(":common-security"))
    implementation(project(":common-redis-contracts"))
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.junixsocket.common)
    implementation(libs.postgresql)
    implementation(libs.jjwt.api)
    runtimeOnly(libs.junixsocket.native.common)
    runtimeOnly(libs.jjwt.impl)
    runtimeOnly(libs.jjwt.jackson)
    testFixturesImplementation(project(":entity-management-service"))
    testFixturesApi(testFixtures(project(":entity-management-service")))
    testFixturesImplementation(project(":game-logic-service"))
    testFixturesImplementation(project(":social-groups-service"))
    testFixturesImplementation(project(":world-management-service"))
    testFixturesImplementation(testFixtures(project(":common-test-support")))
    testFixturesImplementation(testFixtures(project(":common-platform-core")))
    testFixturesImplementation(project(":common-security"))
    testFixturesImplementation(project(":common-data-runtime"))
    testFixturesImplementation(libs.jooq)
    testFixturesImplementation(libs.flyway.core)
    testFixturesImplementation(libs.flyway.database.postgresql)
    testFixturesImplementation(platform(libs.spring.boot.dependencies))
    testFixturesImplementation("com.fasterxml.jackson.core:jackson-databind")
    testFixturesImplementation(libs.spring.boot.starter.actuator)
    testFixturesImplementation(libs.spring.boot.starter.data.redis)
    testFixturesImplementation(libs.spring.boot.starter.test)
    testFixturesImplementation(libs.spring.boot.starter.web)
    testFixturesImplementation(libs.grpc.spring.boot.starter)
    testFixturesCompileOnly(libs.spotbugs.annotations)
    testCompileOnly(libs.spotbugs.annotations)
    add("integrationTestCompileOnly", libs.spotbugs.annotations)
    add("integrationTestImplementation", libs.bouncycastle.pkix)
    testFixturesImplementation("io.grpc:grpc-netty-shaded:${libs.versions.grpc.get()}")
    testFixturesImplementation("io.grpc:grpc-protobuf:${libs.versions.grpc.get()}")
    testFixturesImplementation("io.grpc:grpc-stub:${libs.versions.grpc.get()}")
    testFixturesImplementation("com.google.protobuf:protobuf-java:${libs.versions.protobuf.get()}")
    testFixturesImplementation(libs.spring.boot.starter.jdbc)
    testFixturesCompileOnly(libs.testcontainers.postgresql)
    testFixturesCompileOnly(libs.testcontainers)
    testImplementation(libs.grpc.inprocess)
    testImplementation(testFixtures(project(":common-platform-core")))
    testImplementation(testFixtures(project(":game-session-service")))
    testImplementation(testFixtures(project(":common-test-support")))
    testImplementation(libs.bouncycastle.pkix)
    testImplementation(project(":game-logic-service"))
}

tasks.named<BootRun>("bootRun") {
    val activeProfile =
        System.getProperty("spring.profiles.active") ?: System.getenv("SPRING_PROFILES_ACTIVE")
    if (!activeProfile.isNullOrBlank()) {
        systemProperty("spring.profiles.active", activeProfile)
    }
}

val isWindows = System.getProperty("os.name").lowercase().contains("windows")

tasks.withType<Test>().configureEach {
    inputs.file(
        rootProject.file("services/account-service/src/testFixtures/resources/charactercreate/public-action.json"),
    )
    jvmArgumentProviders.add(
        objects.newInstance<MigrationDriverTestClasspathArgumentProvider>().apply {
            testClasspath.from(classpath)
        },
    )
    if (isWindows) {
        maxParallelForks = 1
        forkEvery = 0
        doNotTrackState("Workaround for Windows file locking on test binary output")
    }
}

tasks.named<Test>("integrationTest") {
    // Isolate fixture statics in separate JVMs; JUnit methods remain serial within each suite.
    // Keep other platforms' existing single-fork behavior and respect a one-worker invocation.
    if (System.getProperty("os.name").lowercase().startsWith("linux")) {
        maxParallelForks = minOf(2, gradle.startParameter.maxWorkerCount)
    }
    // Each fork runs a whole shard's suites in one JVM. The 512m default ran out on CI
    // (Validation run 48971346062), and two 1g forks fit the 16 GB hosted runner.
    maxHeapSize = "1g"
}

if (providers.gradleProperty("slowServiceCiPartitionModule").orNull == project.name) {
    val partition = providers.gradleProperty("slowServiceCiPartition").get()
    val integrationSelector = layout.buildDirectory.file(
        "slow-service-ci-partition/${project.name}/partition-$partition/integrationTest.txt",
    ).get().asFile
    val isolatedClass = "net.firedevops.firemud.gamesession.repository." +
        "CanonicalGameplayRegionTransferMixedInventoryIntegrationTest"
    if (integrationSelector.isFile && isolatedClass in integrationSelector.readLines()) {
        val ordinaryIntegration = tasks.named<Test>("integrationTest")
        ordinaryIntegration.configure {
            filter.excludeTestsMatching(isolatedClass)
            filter.excludeTestsMatching("$isolatedClass${'$'}*")
        }
        val integrationSources = sourceSets["integrationTest"]
        val isolatedIntegration = tasks.register<Test>("integrationTestIsolated") {
            description = "Run the selected mixed-inventory suite without another test JVM."
            group = "verification"
            testClassesDirs = integrationSources.output.classesDirs
            classpath = integrationSources.runtimeClasspath
            javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
            useJUnitPlatform()
            maxHeapSize = "1g"
            maxParallelForks = 1
            filter.includeTestsMatching(isolatedClass)
            filter.includeTestsMatching("$isolatedClass${'$'}*")
            mustRunAfter(tasks.named("test"), ordinaryIntegration, tasks.named("crossServiceTest"))
        }
        tasks.named("check") { dependsOn(isolatedIntegration) }
        tasks.named<JacocoReport>("jacocoTestReport") {
            dependsOn(isolatedIntegration)
            executionData(isolatedIntegration.get())
        }
    }
}

val migrationDriverMainClass =
    "net.firedevops.firemud.gamesession.repository.CanonicalGameplayMigrationDriverLauncher"
val migrationDriverDistribution = layout.buildDirectory.dir("distributions/game-session-migration-driver")
val migrationDriverScripts = layout.buildDirectory.dir("generated/game-session-migration-driver-scripts")

val createMigrationDriverStartScripts =
    tasks.register<CreateStartScripts>("createMigrationDriverStartScripts") {
        group = "distribution"
        description = "Creates the finite Game Session canonical gameplay migration driver launcher."
        applicationName = "game-session-migration-driver"
        mainClass.set(migrationDriverMainClass)
        classpath = files(tasks.named("jar"), configurations.named("runtimeClasspath"))
        outputDir = migrationDriverScripts.get().asFile
    }

val gameSessionMigrationDriverDist =
    tasks.register<Sync>("gameSessionMigrationDriverDist") {
        group = "distribution"
        description = "Packages the finite, non-listening Game Session migration driver and runtime classpath."
        dependsOn(tasks.named("jar"), createMigrationDriverStartScripts)
        into(migrationDriverDistribution)
        from(createMigrationDriverStartScripts) {
            into("bin")
        }
        from(tasks.named("jar")) {
            into("lib")
        }
        from(configurations.named("runtimeClasspath")) {
            into("lib")
        }
    }

// Cross-service proof exports owner classes and the exact companion Redis resources they consume.
// Application configuration, service registration and Flyway resources remain excluded.
val gameSessionClassesProofJar by tasks.registering(Jar::class) {
    archiveClassifier.set("classes-proof")
    dependsOn(tasks.named("classes"), tasks.named("compileIntegrationTestJava"))
    from(sourceSets.main.get().output.classesDirs)
    from("src/main/resources") {
        include("redis/lua/game-session-account-member-repair-add.lua")
        include("redis/scripts/game-session-account-member-repair-add.json")
    }
    from(sourceSets["integrationTest"].output.classesDirs) {
        include("integration/net/firedevops/firemud/gamesession/repository/CanonicalHumanPublicationOwnerTestFixtures*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayBindingRuntimeTestFixtures*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayAdmissionAbortCompositionFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayRegionOwnerCompositionFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalPublishedAdmissionActualOwnerCompositionFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayControlledInitialObservationFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayControlledRegionTransferObservationFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayControlledOriginTransferObservationFixture*.class")
        include("net/firedevops/firemud/gamesession/repository/CanonicalGameplayOriginalNewFinalAdmissionTestFixture*.class")
        include("net/firedevops/firemud/gamesession/service/InitialGameplayLoginPhysicalCompositionFixture*.class")
    }
    from("src/main/resources") {
        include("redis/lua/game-session-initial-context-cas.lua")
        include("redis/scripts/game-session-initial-context-cas.json")
        include("redis/lua/game-session-issuer-bootstrap-partition-build.lua")
        include("redis/scripts/game-session-issuer-bootstrap-partition-build.json")
        include("redis/lua/game-session-issuer-binding-local-add.lua")
        include("redis/scripts/game-session-issuer-binding-local-add.json")
        include("redis/lua/game-session-issuer-binding-local-release.lua")
        include("redis/scripts/game-session-issuer-binding-local-release.json")
        include("redis/lua/game-session-issuer-binding-local-retirement.lua")
        include("redis/scripts/game-session-issuer-binding-local-retirement.json")
    }
    from("src/main/resources") {
        include("redis/lua/game-session-account-admission-barrier-initial-open.lua")
        include("redis/scripts/game-session-account-admission-barrier-initial-open.json")
        include("redis/lua/game-session-issuer-admission-barrier-open.lua")
        include("redis/scripts/game-session-issuer-admission-barrier-open.json")
        include("redis/lua/game-session-issuer-admission-barrier-close.lua")
        include("redis/scripts/game-session-issuer-admission-barrier-close.json")
        include("redis/lua/game-session-original-new-candidate-install.lua")
        include("redis/scripts/game-session-original-new-candidate-install.json")
        include("redis/lua/game-session-original-new-candidate-close.lua")
        include("redis/scripts/game-session-original-new-candidate-close.json")
        include("redis/lua/game-session-original-new-final-admission.lua")
        include("redis/scripts/game-session-original-new-final-admission.json")
        include("redis/lua/game-session-original-new-capacity-origin-custody.lua")
        include("redis/scripts/game-session-original-new-capacity-origin-custody.json")
        include("redis/scripts/game-session-original-new-origin-final-admission.json")
        include("redis/lua/game-session-original-new-admitted-logout.lua")
        include("redis/scripts/game-session-original-new-admitted-logout.json")
        include("redis/lua/game-session-admitted-region-binding-retire.lua")
        include("redis/scripts/game-session-admitted-region-binding-retire.json")
        include("redis/lua/game-session-region-transfer-receipt.lua")
        include("redis/scripts/game-session-region-transfer-receipt.json")
    }
    from("src/main/resources") {
        include("redis/lua/game-session-command-lease.lua")
        include("redis/scripts/game-session-command-lease.json")
        include("redis/lua/game-session-region-lease-acquire.lua")
        include("redis/scripts/game-session-region-lease-acquire.json")
        include("redis/lua/game-session-region-lease-acquire-bounded.lua")
        include("redis/scripts/game-session-region-lease-acquire-bounded.json")
        include("redis/lua/game-session-region-lease-renew.lua")
        include("redis/scripts/game-session-region-lease-renew.json")
        include("redis/lua/game-session-region-lease-read.lua")
        include("redis/scripts/game-session-region-lease-read.json")
        include("redis/lua/game-session-region-timeline-initialize.lua")
        include("redis/scripts/game-session-region-timeline-initialize.json")
        include("redis/lua/game-session-region-movement-pending.lua")
        include("redis/scripts/game-session-region-movement-pending.json")
        include("redis/lua/game-session-region-session-binding-bridge.lua")
        include("redis/scripts/game-session-region-session-binding-bridge.json")
    }
}

val gameSessionClassesProof by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
    extendsFrom(configurations.implementation.get())
    outgoing.artifact(gameSessionClassesProofJar)
}
