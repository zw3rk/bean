plugins {
    id("cardano-bean.java-conventions")
    application
}

// from-genesis-indexer (#143): the fold-during-sync binary. The ONE module that joins node-app (the
// from-genesis sync engine) and bean-index (the off-heap index + runLive), sitting ABOVE both — so
// ADR-0011 (the node never depends on the indexer) still holds. It builds the off-heap index AS the
// chain syncs, in one process, so the whole chain need never land on disk at once (only the retention
// window + the index). See lode/research/genesis-sync/sync-and-fold-paths.md.
dependencies {
    implementation(project(":node-app"))
    // bean-index serves its query surfaces over Helidon; from-genesis-indexer uses only its
    // ingest/off-heap-index classes (it folds during sync, never serves HTTP), so keep the whole
    // io.helidon.* subtree — rooted at io.helidon.webserver — off this module's classpath. Enforced
    // by scripts/check-helidon-confined.sh.
    implementation(project(":bean-index")) {
        exclude(group = "io.helidon.webserver")
    }
    implementation(project(":storage"))

    testImplementation(project(":testkit"))
}

application {
    mainClass.set("com.zw3rk.bean.indexer.FromGenesisLiveMain")
}

// `:from-genesis-indexer:foldDuringSync -PsyncArgs="--db … --off-heap-dir … --peers …"`
tasks.register<JavaExec>("foldDuringSync") {
    group = "application"
    description = "From-genesis sync + off-heap fold in one process (fold-during-sync)."
    mainClass.set("com.zw3rk.bean.indexer.FromGenesisLiveMain")
    classpath = sourceSets.main.get().runtimeClasspath
    (project.findProperty("syncArgs") as String?)?.let { args = it.split(" ").filter { a -> a.isNotEmpty() } }
}
