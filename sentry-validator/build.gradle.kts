import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry-validator (ADR-0025): the DEEP dry-run validator. Judges captured txs with the full
// Conway rules against a real, live UTxO + protocol params bootstrapped from a Mithril snapshot and
// evolved by the winning chain. Quarantined — a read-only ledger view, never the live node — so it
// reuses the ledger-conway validators + the storage LSM rather than coupling to the node/bean-index
// (see lode/research/bean-sentry/validity-labeling.md).
//
// Dependencies flow downward only (ADR-0009). The snapshot scan mmaps via FileChannel.map — a
// restricted-method warning, exactly like ledger-conway's SnapshotLoader.forEachUtxo, NOT an FFM
// downcall — so this module deliberately takes NO native-access grant (ADR-0008): the only true
// native access (the LSM's mmap / FFM) stays confined inside the `storage` module.
dependencies {
    implementation(zw3rkDependency(":cbor")) // CborReader (the snapshot UTxO scan)
    implementation(zw3rkDependency(":crypto")) // Blake2b (protocol-params hash)
    implementation(zw3rkDependency(":network-protocols")) // BlockView (era-aware block decode)
    implementation(zw3rkDependency(":ledger-conway")) // ConwayTx / SnapshotLoader / MemPackTxOut / validators
    implementation(zw3rkDependency(":storage")) // LsmUtxoStore / UtxoRun (off-heap, bounded UTxO)
    implementation(project(":sentry-event")) // CborEventLog / SentryPayload (the captured feed)
    implementation(project(":sentry-domain")) // Body fetch contract + winning-chain domain
}

// DryRunValidatorMain assembles the components into the runnable per-network service (ADR-0025).
application {
    mainClass = "com.zw3rk.bean.sentry.validator.DryRunValidatorMain"
}
