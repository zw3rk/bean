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
    // Conformance tests load 2,476 PluC vectors — gated on pluc.conformance.dir
    // being present. In CI without PluC, they're skipped gracefully.
    // To run: -Dpluc.conformance.subset=example (or remove subset for all)
}
