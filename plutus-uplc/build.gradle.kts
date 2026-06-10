plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // UPLC programs are CBOR/flat-encoded — reuse the existing CBOR codec.
    implementation(project(":cbor"))
    // Non-crypto builtins use Blake2b from BouncyCastle.
    implementation(project(":crypto"))
    // Native Schnorr BIP340 via libsecp256k1 FFM (production verification).
    implementation(project(":crypto-ffi-sodium"))
    testImplementation(project(":testkit"))
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
}

tasks.test {
    maxHeapSize = "4g"
    maxParallelForks = 1
    // Conformance tests disabled by default.
    // Enable: remove this line and set pluc.conformance.subset=...
    systemProperty("pluc.conformance.dir", System.getProperty("user.home") + "/Projects/zw3rk/pluc-claude-code/data/conformance-tests/uplc/evaluation")
}
