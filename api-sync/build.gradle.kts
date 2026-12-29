plugins {
    id("gropius.application-conventions")
}

dependencies {
    implementation(project(":api-common"))

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Integration tests start a Neo4j container (ghcr.io/graphglue/neo4j:main) via Testcontainers.
    // Set -Dgropius.apisync.test.neo4jUri=bolt://host:port to use an existing database (NEO4J_AUTH=none) instead.
    System.getProperty("gropius.apisync.test.neo4jUri")?.let { systemProperty("gropius.apisync.test.neo4jUri", it) }
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
