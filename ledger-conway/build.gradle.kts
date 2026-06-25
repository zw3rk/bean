plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // Conway transaction/witness decoding + (M2) phase-1 validation rules.
    api(project(":cbor"))
    implementation(project(":crypto"))
    // M5: Plutus phase-2 script evaluation (UPLC CEK machine)
    implementation(project(":plutus-uplc"))
    // M9 T2.1 Leios EB production: Mempool.ebTxRefs() snapshots the mempool as ordered
    // EndorserBlock.TxRef value objects (Blake2b-256(rawBody) + size). network-protocols is a
    // lower rank (2 < ledger-conway 3), so this is a permitted downward edge; the EB value type
    // is a pure CBOR record (no native access — the ledger stays native-free, ADR-0009).
    implementation(project(":network-protocols"))
    // Shared test support, incl. CddlSupport (CDDL conformance gate for the ledger wire format).
    testImplementation(project(":testkit"))
}
