plugins {
    id("io.gatling.gradle") version "3.17.0"
}

dependencies {
    implementation("io.gatling:gatling-core:3.17.0")
    implementation("io.gatling:gatling-http:3.17.0")
}

// keep simulations under src/gatling
