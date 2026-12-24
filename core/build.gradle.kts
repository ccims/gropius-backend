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
    // S3BlobStoreTest needs an S3 server: -Dgropius.test.s3Endpoint=http://host:port (keys: gropius-test-access /
    // gropius-test-secret, or s3AccessKey and s3SecretKey), or =docker to start RustFS (an image of 1.1 GB).
    for (name in listOf("gropius.test.s3Endpoint", "gropius.test.s3AccessKey", "gropius.test.s3SecretKey")) {
        System.getProperty(name)?.let { systemProperty(name, it) }
    }
}
