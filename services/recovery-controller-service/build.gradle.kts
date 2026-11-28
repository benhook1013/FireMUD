import org.gradle.language.jvm.tasks.ProcessResources
import java.nio.file.Files

plugins {
    id("net.firedevops.firemud.secured-sql-aop-service-conventions")
    id("net.firedevops.firemud.jooq-conventions")
}

firemudJooq {
    packageName.set("net.firedevops.firemud.recovery.jooq")
}

dependencies {
    implementation(project(":common-platform-core"))
    implementation(libs.flyway.database.postgresql)
    testImplementation(project(":common-test-support"))
}

tasks.named<ProcessResources>("processResources") {
    val recoveryMigrationLocation = "db/recovery-control-migration"
    val recoveryMigrationSource = layout.projectDirectory.dir("src/main/resources/$recoveryMigrationLocation").asFile
    inputs.dir(recoveryMigrationSource).withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        val jooqInputs =
            recoveryMigrationSource.listFiles().orEmpty()
                .filter { it.isFile && it.extension == "sql" }
                .associateBy { it.name }
        val packagedRoot = (this as ProcessResources).destinationDir.resolve(recoveryMigrationLocation)
        val packaged =
            packagedRoot.walkTopDown()
                .filter { it.isFile }
                .associateBy { it.relativeTo(packagedRoot).invariantSeparatorsPath }
        check(
            packaged.keys == jooqInputs.keys && jooqInputs.all { (path, source) ->
                Files.mismatch(source.toPath(), packaged.getValue(path).toPath()) == -1L
            },
        ) {
            "Recovery packaged Flyway migrations must match the jOOQ SQL inputs under src/main/resources/$recoveryMigrationLocation"
        }
    }
}
