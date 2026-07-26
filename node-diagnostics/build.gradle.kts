plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    implementation(project(":cbor"))
    implementation(project(":crypto"))
    implementation(project(":crypto-ffi-sodium"))
    implementation(project(":ledger-byron"))
    implementation(project(":ledger-conway"))
    implementation(project(":consensus"))
    implementation(project(":network-protocols"))
    implementation(project(":plutus-uplc"))
    implementation(project(":storage"))

    testImplementation(project(":testkit"))
}

tasks.test {
    // Mithril certificate verification exercises blst through crypto-ffi-sodium.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
