import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry-ingest: the central collection gateway. Receives batched observations from edge
// agents over HTTP (JDK HttpServer — caddy/nginx terminates TLS in front per the infra design),
// validates + dedupes, and writes raw tx/block CBOR to an object store and decoded metadata to a
// metadata sink (both pluggable: local FS / JSONL for MVP, R2 / ClickHouse later). See
// lode/plan/bean-sentry-infrastructure.md §2.
dependencies {
    implementation(project(":dex-pending"))
    implementation(project(":kalxas-chain-adapter"))
    implementation(zw3rkDependency(":ledger-conway"))
    implementation(project(":sentry-event"))
}

application {
    mainClass = "com.zw3rk.bean.sentry.ingest.IngestMain"
}

tasks.register<JavaExec>("pendingOrderEvidence") {
    group = "verification"
    description = "Write deterministic local pending-order evidence artifacts"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.zw3rk.bean.sentry.ingest.PendingOrderEvidenceMain"
    val outDir = providers.gradleProperty("pendingOrderEvidenceOut")
        .orElse(layout.buildDirectory.dir("pending-order-evidence").map { it.asFile.absolutePath })
    doFirst {
        args("--out", outDir.get())
    }
}
