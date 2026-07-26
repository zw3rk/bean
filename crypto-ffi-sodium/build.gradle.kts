plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Blake2b via BouncyCastle — needed for the VRF message hashing used in leader election.
    implementation(project(":crypto"))
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Point Ed25519BatchNativeTest at the in-repo cdylib if it has been built (make ed25519-batch-lib);
    // the test self-skips when the property is absent, so the JVM-only build needs no Rust toolchain.
    val batchLib = file("native/ed25519-batch/target/release/${System.mapLibraryName("ed25519batch")}")
    if (batchLib.exists()) {
        systemProperty("cardano.bean.libed25519batch.path", batchLib.absolutePath)
    }
}
