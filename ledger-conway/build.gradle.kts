plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // Conway transaction/witness decoding + (M2) phase-1 validation rules.
    api(project(":cbor"))
    implementation(project(":crypto"))
    // M5: Plutus phase-2 script evaluation (UPLC CEK machine)
    implementation(project(":plutus-uplc"))
}
