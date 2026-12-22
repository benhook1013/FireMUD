plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
}

repositories {
    maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
    mavenCentral()
}

gradlePlugin {
    plugins {
        register("firemudServiceConventions") {
            id = "net.firedevops.firemud.service-conventions"
            implementationClass = "net.firedevops.firemud.FiremudServiceConventionsPlugin"
        }
        register("firemudSqlPostgresConventions") {
            id = "net.firedevops.firemud.sql-postgres-conventions"
            implementationClass = "net.firedevops.firemud.FiremudSqlPostgresConventionsPlugin"
        }
        register("firemudJooqConventions") {
            id = "net.firedevops.firemud.jooq-conventions"
            implementationClass = "net.firedevops.firemud.FiremudJooqConventionsPlugin"
        }
        register("firemudRedisConventions") {
            id = "net.firedevops.firemud.redis-conventions"
            implementationClass = "net.firedevops.firemud.FiremudRedisConventionsPlugin"
        }
        register("firemudStatefulServiceConventions") {
            id = "net.firedevops.firemud.stateful-service-conventions"
            implementationClass = "net.firedevops.firemud.FiremudStatefulServiceConventionsPlugin"
        }
        register("firemudSecuredStatefulServiceConventions") {
            id = "net.firedevops.firemud.secured-stateful-service-conventions"
            implementationClass = "net.firedevops.firemud.FiremudSecuredStatefulServiceConventionsPlugin"
        }
        register("firemudSecuredSqlAopServiceConventions") {
            id = "net.firedevops.firemud.secured-sql-aop-service-conventions"
            implementationClass = "net.firedevops.firemud.FiremudSecuredSqlAopServiceConventionsPlugin"
        }
        register("firemudJwtConventions") {
            id = "net.firedevops.firemud.jwt-conventions"
            implementationClass = "net.firedevops.firemud.FiremudJwtConventionsPlugin"
        }
        register("firemudOpenApiConventions") {
            id = "net.firedevops.firemud.openapi-conventions"
            implementationClass = "net.firedevops.firemud.FiremudOpenApiConventionsPlugin"
        }
        register("firemudAopConventions") {
            id = "net.firedevops.firemud.aop-conventions"
            implementationClass = "net.firedevops.firemud.FiremudAopConventionsPlugin"
        }
        register("firemudTemporalConventions") {
            id = "net.firedevops.firemud.temporal-conventions"
            implementationClass = "net.firedevops.firemud.FiremudTemporalConventionsPlugin"
        }
    }
}

dependencies {
    testImplementation(gradleTestKit())
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    val proofInputs = layout.projectDirectory.file("../gradle/world-proof-migration-inputs.gradle")
    val worldBuild = layout.projectDirectory.file("../services/world-management-service/build.gradle.kts")
    inputs.files(proofInputs, worldBuild).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("firemud.proofInputsScript", proofInputs.asFile.absolutePath)
    systemProperty("firemud.worldBuildScript", worldBuild.asFile.absolutePath)
    systemProperty("firemud.testGradleHome", gradle.gradleHomeDir!!.absolutePath)
}
