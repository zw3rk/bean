plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Conway transaction/witness decoding + (M2) phase-1 validation rules.
    api(project(":cbor"))
    implementation(project(":crypto"))
    // M5: Plutus phase-2 script evaluation (UPLC CEK machine)
    implementation(project(":plutus-uplc"))
    // Shared test support, incl. CddlSupport (CDDL conformance gate for the ledger wire format).
    testImplementation(project(":testkit"))
    // Existing block-vector integration harnesses decode network BlockView values. Keep that
    // dependency test-only; ledger production remains independent of network protocols.
    "integrationTestImplementation"(project(":network-protocols"))
}
