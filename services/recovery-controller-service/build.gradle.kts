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
        val baseline = "V1__initial_gameplay_release_journal.sql"
        check(baseline in jooqInputs) {
            "Recovery migrations must include $baseline under src/main/resources/$recoveryMigrationLocation"
        }
        val versionedMigrationName = Regex("""V[1-9][0-9]*__[a-z0-9]+(?:_[a-z0-9]+)*\.sql""")
        val invalidMigrationNames = jooqInputs.keys.filterNot(versionedMigrationName::matches)
        check(invalidMigrationNames.isEmpty()) {
            "Recovery migration filenames must match V<positive integer>__<snake_case_description>.sql: ${invalidMigrationNames.sorted()}"
        }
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
