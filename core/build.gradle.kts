plugins {
    id("gropius.kotlin-conventions")
}

dependencies {
    api(libs.graphglue.core)
    api(libs.graphqlJava.extendedScalars)
    implementation(libs.springBoot.starter.actuator)
    implementation(libs.aws.s3) {
        // only the asynchronous client is used
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "apache5-client")
    }
    implementation(libs.aws.nettyClient)

    testImplementation("org.testcontainers:testcontainers")
    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test> {
    useJUnitPlatform()
    // S3BlobStoreTest starts a RustFS container via Testcontainers. Set -Dgropius.test.s3Endpoint=http://host:port to use a
    // running server instead (keys: gropius-test-access / gropius-test-secret).
    System.getProperty("gropius.test.s3Endpoint")?.let { systemProperty("gropius.test.s3Endpoint", it) }
}
