plugins {
    id("cardano-bean.java-conventions")
}

// bean-index is an optional, first-party history/analytics indexer (ADR-0011). It runs alongside a
// bean node, consumes the chain, and serves derived/historical/analytic queries. Dependencies flow
// downward only (the dep-direction gate ranks it 6, a leaf): it reuses ledger-conway decoding,
// storage's off-heap segments, plutus-uplc Data decoding (CIP-68 + DEX datums), and the N2C client.
// The node (node-app) never depends on it — it stays a pure leaf consumer.
dependencies {
    implementation(project(":cbor"))
    implementation(project(":crypto"))
    implementation(project(":ledger-conway"))
    implementation(project(":plutus-uplc"))
    implementation(project(":storage"))
    // For the ingest path: BlockView (era-tagged block decode) + the N2C chain-sync client.
    implementation(project(":network-protocols"))

    testImplementation(project(":testkit"))
}

// Run the indexer: backfill an optional ImmutableDb and serve the Kupo / Ogmios / UtxoRPC surfaces.
// Pass args via -PindexArgs="--immutabledb=node-app/db/preview/db/immutable --kupo-port=1442".
tasks.register<JavaExec>("indexServe") {
    group = "application"
    description = "Run bean-index: backfill + serve Kupo + Ogmios + UtxoRPC."
    mainClass.set("com.zw3rk.bean.index.BeanIndexMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("indexArgs")) {
        args((project.property("indexArgs") as String).split(" "))
    }
}
