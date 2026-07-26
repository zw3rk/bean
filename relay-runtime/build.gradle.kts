plugins {
    id("cardano-bean.java-conventions")
    `java-test-fixtures`
}

dependencies {
    api(project(":node-diffusion"))
    implementation(project(":crypto"))
    implementation(project(":storage"))
    // Relay product tests use test-only storage/forge fixtures and remain independent of both the
    // retained zw3rk node application and the Bitgong application/CLI layer.
    testImplementation(project(":ledger-conway"))
    testImplementation(project(":consensus"))
    testImplementation(project(":crypto-ffi-sodium"))
    testFixturesImplementation(project(":storage"))
    testFixturesImplementation(project(":crypto"))
    testFixturesImplementation(project(":network-protocols"))
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty(
        "bean.relay.diffusion.csv",
        layout.buildDirectory.file("tmp/test-relay-diffusion.csv").get().asFile.absolutePath,
    )
}
