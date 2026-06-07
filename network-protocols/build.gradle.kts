plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // Typed mini-protocol state machines + CBOR codecs, driven over the mux.
    // See lode/research/ouroboros-network/mini-protocols.md.
    implementation(project(":cbor"))
    implementation(project(":network-mux"))
    testImplementation(project(":testkit"))
}
