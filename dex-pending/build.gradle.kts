plugins {
    id("cardano-bean.java-conventions")
    `java-library`
}

// Kalxas-owned, transport-free pending DEX order domain and protocol decoders. The artifact accepts
// Kalxas chain-model values but has no zw3rk-private ledger model, Bean Index, sentry, HTTP, JSON,
// storage, or application edge.
dependencies {
    implementation(project(":cbor"))
    api(project(":kalxas-chain-model"))
}
