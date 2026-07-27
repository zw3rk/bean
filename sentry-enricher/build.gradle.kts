import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry-enricher: the central structural decoder. It reads the raw block/tx CBOR the ingest
// captured and runs bean's ledger codec over it — work the lightweight edge deliberately skips
// (§2). Output: tx-ids per block + each tx's real Cardano txid, as enriched JSONL. Depends on
// ledger-conway (ConwayBlockBody/ConwayTx — native-free) + network-protocols (BlockView) + the
// shared event model. See lode/plan/bean-sentry-infrastructure.md §11.4.
dependencies {
    implementation(project(":sentry-domain")) // BodyFetcher + pure-JDK HTTP adapter
    implementation(zw3rkDependency(":network-protocols")) // BlockView (era-aware block decode)
    implementation(zw3rkDependency(":ledger-conway")) // ConwayBlockBody / ConwayTx (tx-id extraction)
    implementation(project(":sentry-event")) // RawObject.Kind — the object-store layout
}

application {
    mainClass = "com.zw3rk.bean.sentry.enricher.EnricherMain"
}
