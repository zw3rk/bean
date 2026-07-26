plugins {
    id("cardano-bean.java-conventions")
    `java-library`
}

// Kalxas-owned, transport-free pending DEX order domain and protocol decoders. The artifact accepts
// immutable ledger values but has no Bean Index, sentry, HTTP, JSON, storage, or application edge.
dependencies {
    implementation(project(":cbor"))
    api(project(":ledger-conway"))
}
