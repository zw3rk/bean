plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // Conway transaction/witness decoding + (M2) phase-1 validation rules.
    api(project(":cbor"))
    implementation(project(":crypto"))
}
