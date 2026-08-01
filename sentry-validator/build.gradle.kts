import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry-validator (ADR-0025): the DEEP dry-run validator. Judges captured txs with the full
// Conway rules against a real, live UTxO + protocol params bootstrapped from a supported snapshot
// cursor and evolved by the winning chain. Quarantined — a read-only ledger view, never the live
// node — so it composes owner-neutral ledger and rollback-store APIs rather than coupling to the
// node/bean-index or provider implementation models (see
// lode/research/bean-sentry/validity-labeling.md).
dependencies {
    implementation(zw3rkDependency(":crypto")) // Blake2b (protocol-params hash)
    implementation(zw3rkDependency(":network-protocols")) // BlockView (era-aware block decode)
    implementation(zw3rkDependency(":ledger-conway")) // neutral snapshot/projection/dry-run APIs
    implementation(zw3rkDependency(":storage")) // neutral exact-frontier rollback UTxO API
    implementation(project(":sentry-event")) // CborEventLog / SentryPayload (the captured feed)
    implementation(project(":sentry-domain")) // Body fetch contract + winning-chain domain
    testImplementation(zw3rkDependency(":cbor")) // exact snapshot/transaction fixtures
}

// DryRunValidatorMain assembles the components into the runnable per-network service (ADR-0025).
application {
    mainClass = "com.zw3rk.bean.sentry.validator.DryRunValidatorMain"
}
