plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // The mux exposes CBOR types (CborDecoder/CborReader) on MuxChannel.receive,
    // so cbor is part of its API. See lode/research/ouroboros-network/.
    api(project(":cbor"))
}
