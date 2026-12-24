plugins {
    id("gropius.application-conventions")
}

dependencies {
    implementation(project(":api-common"))
    implementation(libs.jjwt.api)
    runtimeOnly(libs.jjwt.impl)
    runtimeOnly(libs.jjwt.jackson)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Integration tests start a Neo4j container (ghcr.io/graphglue/neo4j:main) via Testcontainers.
    // Set -Dgropius.apipublic.test.neo4jUri=bolt://host:port to use an existing database (NEO4J_AUTH=none) instead.
    // Attachments are stored in a temporary directory, or in S3 with -Dgropius.test.s3Endpoint=http://host:port
    // (keys: gropius-test-access / gropius-test-secret).
    for (name in listOf("gropius.apipublic.test.neo4jUri", "gropius.test.s3Endpoint")) {
        System.getProperty(name)?.let { systemProperty(name, it) }
    }
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
