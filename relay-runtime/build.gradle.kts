plugins {
    id("cardano-bean.java-conventions")
    `java-test-fixtures`
}

dependencies {
    api(project(":node-diffusion"))
    implementation(project(":crypto"))
    implementation(project(":storage"))
    // Relay product integrations exercise the published zw3rk node adapters and validation
    // artifacts from the Bitgongjakso side. The retained node never depends back on relay-runtime.
    testImplementation(project(":node-app"))
    testImplementation(project(":relay-app"))
    testImplementation(project(":ledger-conway"))
    testImplementation(project(":consensus"))
    testImplementation(project(":crypto-ffi-sodium"))
    testFixturesImplementation(project(":storage"))
    testFixturesImplementation(project(":crypto"))
    testFixturesImplementation(project(":network-protocols"))
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
