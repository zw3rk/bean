import com.zw3rk.bean.build.registerCborDatasetTest

plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Dijkstra transaction decoding (phase-1). Reuses Conway byte-exact: the body keys 0-22 are
    // identical, so the shared decode (ConwayTx/Transaction) is depended on, not copied.
    api(project(":cbor"))
    api(project(":ledger-conway"))
    implementation(project(":crypto"))
    // M5: Plutus phase-2 (Plutus V4 decode/skip is a later increment; the dependency mirrors
    // ledger-conway so the validator increment can reuse the UPLC CEK machine without a build change).
    implementation(project(":plutus-uplc"))
    // Shared test support (CddlSupport, fixtures).
    testImplementation(project(":testkit"))
}

// CBOR dataset conformance (tag `cbor-dataset`): a separate task, excluded from `test`.
registerCborDatasetTest()

// The CBOR dataset mappings reach the header and block decoders the follower uses.
dependencies {
    testImplementation(project(":network-protocols"))
    testImplementation(project(":consensus"))
}
