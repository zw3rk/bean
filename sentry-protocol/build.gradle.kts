import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
}

// bean-sentry capture protocol layer: the capturing TxConsumer, the empty ChainReader, the
// provider-backed outbound capture, capture policies, the seen-cache, and the spool-backed event sink.
// Depends ONLY on the network stack + event model + spool — NO ledger, NO storage. This is the
// "lightweight" promise of lode/plan/bean-sentry-design.md §2.
dependencies {
    api(zw3rkDependency(":network-protocols")) // api-exposes network-mux + cbor
    api(project(":sentry-event"))
    api(project(":sentry-spool"))
    implementation(zw3rkDependency(":crypto")) // Blake2b for optional edge txid verification + peer HMAC
}
