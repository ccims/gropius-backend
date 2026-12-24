plugins {
    id("gropius.kotlin-conventions")
}

dependencies {
    api(libs.graphglue.core)
    api(libs.graphqlJava.extendedScalars)
    implementation(libs.springBoot.starter.actuator)

    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test> {
    useJUnitPlatform()
}
