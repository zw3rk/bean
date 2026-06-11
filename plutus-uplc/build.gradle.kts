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
    maxHeapSize = "16g"
    maxParallelForks = 1
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("pluc.conformance.dir", System.getProperty("user.home") + "/Projects/zw3rk/pluc-claude-code/data/conformance-tests/uplc/evaluation")
    // Forward subset property from Gradle JVM to test JVM
    val subset = System.getProperty("pluc.conformance.subset")
    if (subset != null) {
        systemProperty("pluc.conformance.subset", subset)
    }
    // BLS12-381 builtins load libblst via FFM. The nix dev shell puts libblst on
    // the loader path (DYLD/LD); allow an explicit absolute override from -D too.
    System.getProperty("cardano.bean.libblst.path")?.let {
        systemProperty("cardano.bean.libblst.path", it)
    }
}
