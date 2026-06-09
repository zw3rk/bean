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
}
