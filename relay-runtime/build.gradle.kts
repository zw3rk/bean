import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    `java-test-fixtures`
}

dependencies {
    api(zw3rkDependency(":node-diffusion"))
    implementation(zw3rkDependency(":crypto"))
    implementation(zw3rkDependency(":storage"))
    // Relay product tests use test-only storage/forge fixtures and remain independent of both the
    // retained zw3rk node application and the Bitgong application/CLI layer.
    testImplementation(zw3rkDependency(":ledger-conway"))
    testImplementation(zw3rkDependency(":consensus"))
    testImplementation(zw3rkDependency(":crypto-ffi-sodium"))
    testFixturesImplementation(zw3rkDependency(":storage"))
    testFixturesImplementation(zw3rkDependency(":crypto"))
    testFixturesImplementation(zw3rkDependency(":network-protocols"))
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty(
        "bean.relay.diffusion.csv",
        layout.buildDirectory.file("tmp/test-relay-diffusion.csv").get().asFile.absolutePath,
    )
}
