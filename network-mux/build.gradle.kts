plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // The mux only needs CBOR for the SDU timestamp helpers; it is otherwise
    // protocol-agnostic. See lode/research/ouroboros-network/mux-wire-format.md.
    implementation(project(":cbor"))
}
