plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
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
    // Conformance corpus. Defaults to the vendored current upstream
    // plutus-conformance corpus (plutus-uplc/conformance/, see its README);
    // override with -Dpluc.conformance.dir=<path> to run against another copy
    // (e.g. a freshly-fetched upstream tree or the legacy PluC snapshot).
    systemProperty("pluc.conformance.dir", System.getProperty("pluc.conformance.dir")
        ?: layout.projectDirectory.dir("conformance/uplc/evaluation").asFile.absolutePath)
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
    // Differential-test overrides (PluC binary + on-chain corpus / sample size).
    for (key in listOf("pluc.bin", "onchain.corpus", "onchain.sample")) {
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
}
