plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry-forktracker: replays the ingest's machine-readable event feed (events.cbor.log) into
// a block DAG and surfaces competing tips / chain splits + observed rollbacks. Pure data-structure
// logic over the shared event model — no ledger, no network. See
// lode/plan/bean-sentry-infrastructure.md §2 + lode/plan/bean-sentry-design.md §9.
dependencies {
    implementation(project(":sentry-domain")) // BlockDag / ForkEvent neutral domain
    implementation(project(":sentry-event"))
}

application {
    mainClass = "com.zw3rk.bean.sentry.forktracker.ForkTrackerMain"
}
