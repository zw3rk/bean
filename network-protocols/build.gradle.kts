plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Typed mini-protocol state machines + CBOR codecs, driven over the mux.
    // Both are part of this module's API (protocol clients take a MuxChannel and
    // expose CborReader-based codecs). See lode/research/ouroboros-network/.
    api(project(":cbor"))
    api(project(":network-mux"))
    // Hashing for block/header identity and (M2) witness validation.
    implementation(project(":crypto"))
    testImplementation(project(":testkit"))
}
