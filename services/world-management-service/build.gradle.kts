
apply(from = "${rootDir}/gradle/proto-convention.gradle")

plugins {
    id("net.firedevops.firemud.secured-stateful-service-conventions")
    id("net.firedevops.firemud.openapi-conventions")
    id("net.firedevops.firemud.temporal-conventions")
    id("net.firedevops.firemud.jooq-conventions")
}

apply(from = "${rootDir}/gradle/world-proof-migration-inputs.gradle")

firemudJooq {
    packageName.set("net.firedevops.firemud.worldmanagement.jooq")
}

dependencies {
    implementation(project(":common-security"))
    // Resolve the annotations declared provided/optional by the pinned jOOQ API during analysis.
    compileOnly(libs.jetbrains.annotations)
  testImplementation(testFixtures(project(":common-platform-core")))
  testImplementation(testFixtures(project(":common-test-support")))
  testImplementation(libs.bouncycastle.pkix)
  testCompileOnly(libs.spotbugs.annotations)
  add("integrationTestCompileOnly", libs.spotbugs.annotations)
  add("crossServiceTestCompileOnly", libs.spotbugs.annotations)
  add(
      "crossServiceTestImplementation",
      project(mapOf("path" to ":account-service", "configuration" to "accountOriginalOrderProof"))
  )
  add(
      "crossServiceTestImplementation",
      project(mapOf("path" to ":game-session-service", "configuration" to "gameSessionClassesProof"))
  )
  add(
      "crossServiceTestImplementation",
      project(mapOf("path" to ":entity-management-service", "configuration" to "entityClassesProof"))
  )
  add(
      "crossServiceTestImplementation",
      project(mapOf("path" to ":game-logic-service", "configuration" to "gameLogicClassesProof"))
  )
  add("crossServiceTestImplementation", project(":spring-cloud-gateway"))
  add("crossServiceTestImplementation", testFixtures(project(":tcp-proxy-service")))
  add("crossServiceTestImplementation", project(":common-redis-contracts"))
  add("crossServiceTestImplementation", testFixtures(project(":common-test-support")))
  add("crossServiceTestImplementation", libs.spring.boot.starter.test)
  add("crossServiceTestImplementation", "io.netty:netty-resolver-dns")
  add("crossServiceTestImplementation", "io.projectreactor.netty:reactor-netty-http")
  add("crossServiceTestImplementation", "io.grpc:grpc-util:${libs.versions.grpc.get()}")
}

sourceSets["crossServiceTest"].resources.srcDir("src/test/crossservice-resources")

// The first-walk proof starts the other owners' real applications in this JVM. Their settings and
// migrations are read from the checkout, so only what they load by classpath name is added here.
val firstWalkRuntimeResources =
    listOf("account-service", "game-session-service", "game-logic-service").map { owner ->
        tasks.register<Sync>("firstWalkRuntimeResources-$owner") {
            from(project(":$owner").file("src/main/resources")) {
                include("META-INF/services/**", "redis/**", "templates/**", "presentation-messages*.properties")
            }
            into(layout.buildDirectory.dir("first-walk-runtime-resources/$owner"))
        }
    }

tasks.named<Test>("crossServiceTest") {
    classpath += files(firstWalkRuntimeResources)
    inputs.files(
            rootProject.fileTree(rootProject.projectDir) {
                include("services/*/src/main/resources/application*.yml")
            }
        )
        .withPropertyName("firstWalkOwnerSettings")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.named<Test>("test") {
    inputs.file(rootProject.file("dev-tools/deploy/fixtures/runtime-installation/candidate.json"))
}

// Receiving owner proof uses World classes without its application or Flyway resources.
val worldClassesProofJar by tasks.registering(Jar::class) {
    archiveClassifier.set("classes-proof")
    dependsOn(tasks.named("classes"))
    from(sourceSets.main.get().output.classesDirs)
}

val worldClassesProof by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
    extendsFrom(configurations.implementation.get())
    outgoing.artifact(worldClassesProofJar)
}

// Only the selected-publication fixture classes cross the proof boundary; service resources stay local.
val worldSelectedPublicationProofJar by tasks.registering(Jar::class) {
    archiveClassifier.set("selected-publication-proof")
    dependsOn(tasks.named("integrationTestClasses"))
    from(sourceSets["integrationTest"].output.classesDirs) {
        include("net/firedevops/firemud/worldmanagement/tenant/WorldSelectedFullPublicationEvidenceFixture.class")
        include("net/firedevops/firemud/worldmanagement/tenant/WorldSelectedFullPublicationEvidenceFixture\$*.class")
    }
}

val worldSelectedPublicationProof by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
    extendsFrom(configurations.implementation.get())
    outgoing.artifact(worldSelectedPublicationProofJar)
}
