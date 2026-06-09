plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // UPLC programs are CBOR/flat-encoded — reuse the existing CBOR codec.
    implementation(project(":cbor"))
    // Non-crypto builtins use Blake2b from BouncyCastle.
    implementation(project(":crypto"))
    testImplementation(project(":testkit"))
}

tasks.test {
    maxHeapSize = "4g"
    maxParallelForks = 1
    // Conformance tests disabled by default (2,476 PluC vectors).
    // Run with: gradle plutus-uplc:test -Dpluc.conformance.subset=example
    systemProperty("pluc.conformance.dir", "")
}
