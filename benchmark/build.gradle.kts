plugins {
    id("cardano-bean.java-conventions")
}

// The JMH micro-benchmark module — the only place JMH appears, kept off every other module's
// classpath (JMH is a benchmark-only dependency, like JUnit/jqwik are test-only). Set up manually
// (annotation processor + a JavaExec runner) rather than via a Gradle plugin, so it is independent
// of plugin/Gradle-version churn and the @Benchmark classes live in src/main where the smoke test
// can exercise them. See lode/plan/sync-measurement-harness.md §4/§7.
dependencies {
    // node-app's deps are `implementation` (not `api`), so they are not transitive — declare every
    // module the benchmarks import directly.
    implementation(project(":node-app")) // adoptDecodedBlock, BlockSink, BlockValidator
    implementation(project(":network-protocols")) // BlockView
    implementation(project(":ledger-conway")) // ConwayBlockBody, Mempool
    implementation(project(":storage")) // ChainDb, ImmutableDb
    implementation(project(":crypto")) // Ed25519, Blake2b
    implementation(project(":cbor")) // CborWriter
    implementation(project(":bean-index")) { // LeiosIndex/RocksDbLeiosIndex profile harness
        exclude(group = "io.helidon.webserver") // profiling uses index classes, not the HTTP server
    }

    val jmh = "1.37"
    implementation("org.openjdk.jmh:jmh-core:$jmh")
    annotationProcessor("org.openjdk.jmh:jmh-generator-annprocess:$jmh")
}

// `gradle :benchmark:jmh` runs the benchmarks. Defaults are quick (1 fork, 3 warmup, 5 iters);
// override/scope with -PjmhArgs="-f 2 -wi 5 -i 10 WitnessVerify -rf json -rff micro.json".
tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    description = "Run JMH micro-benchmarks (scope/scale with -PjmhArgs=\"…\")."
    mainClass.set("org.openjdk.jmh.Main")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("jmhArgs")) {
        args((project.property("jmhArgs") as String).split(" "))
    } else {
        args("-f", "1", "-wi", "3", "-i", "5")
    }
}

// Compile the benchmarks (runs the JMH annotation processor) on `check`, so a broken benchmark is
// caught by `make test`, not only when someone runs `make bench`.
tasks.named("check") {
    dependsOn(tasks.named("classes"))
}

// `bean-perf` — the offline JFR analyser (lode/plan/live-performance-framework.md §5). Reads a
// recording (-Dbean.perf.rec) and prints blockprop / machperf CDFs. The java-conventions JavaExec
// block forwards the bean.* system properties into this JVM, so `make perf-analyse REC=… MODE=…`
// reaches BeanPerfMain.
tasks.register<JavaExec>("perfAnalyse") {
    group = "benchmark"
    description = "Analyse a .jfr recording → blockprop / machperf CDFs (bean-perf)."
    mainClass.set("com.zw3rk.bean.benchmark.perf.BeanPerfMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// `bean-perf cluster` — cross-host block-diffusion CDF from a directory of per-node .jfr
// (lode/plan/live-performance-framework.md §6). `make perf-cluster RECS=<dir>` reaches it via the
// forwarded bean.* system properties.
tasks.register<JavaExec>("perfCluster") {
    group = "benchmark"
    description = "Cross-host block-diffusion CDF from per-node .jfr recordings (bean-perf)."
    mainClass.set("com.zw3rk.bean.benchmark.perf.ClusterDiffusionMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("mempoolScalabilityProfile") {
    group = "benchmark"
    description = "Exact-N mempool op sweep (admit/revalidate/prune/re-admit) → ns+alloc TSV; optional JFR."
    mainClass.set("com.zw3rk.bean.benchmark.MempoolScalabilityMain")
    classpath = sourceSets["main"].runtimeClasspath
    // 250k held txs + an O(mempool) overlay each keep the heap busy; give it room.
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xmx6g", "-Dcardano.bean.mempool.trace=false")
    project.findProperty("mempoolSizes")?.toString()?.let { args("--sizes=$it") }
    project.findProperty("mempoolCopySizes")?.toString()?.let { args("--copy-sizes=$it") }
    project.findProperty("mempoolSpare")?.toString()?.let { args("--spare=$it") }
    project.findProperty("mempoolRevalReps")?.toString()?.let { args("--reval-reps=$it") }
    project.findProperty("mempoolFullReps")?.toString()?.let { args("--full-reps=$it") }
    project.findProperty("mempoolDrained")?.toString()?.let { args("--drained=$it") }
    project.findProperty("mempoolOut")?.toString()?.let { args("--out=$it") }
    project.findProperty("mempoolJfr")?.toString()?.let { args("--jfr=$it") }
}

tasks.register<JavaExec>("mempoolContentionProfile") {
    group = "benchmark"
    description = "Mempool monitor-contention: ingest admit latency under an adopt revalidate storm (N=100k)."
    mainClass.set("com.zw3rk.bean.benchmark.MempoolContentionMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xmx6g", "-Dcardano.bean.mempool.trace=false")
    project.findProperty("mempoolSize")?.toString()?.let { args("--size=$it") }
    project.findProperty("mempoolSpare")?.toString()?.let { args("--spare=$it") }
    project.findProperty("mempoolPhaseMillis")?.toString()?.let { args("--phase-millis=$it") }
}

tasks.register<JavaExec>("leiosIndexProfile") {
    group = "benchmark"
    description = "Profile synthetic Leios RocksDB insert/query/reopen workload and emit TSV evidence."
    mainClass.set("com.zw3rk.bean.benchmark.LeiosIndexProfileMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    project.findProperty("leiosProfileOutDir")?.toString()?.let { args("--out-dir=$it") }
    project.findProperty("leiosProfileEbs")?.toString()?.let { args("--ebs=$it") }
    project.findProperty("leiosProfileVotesPerEb")?.toString()?.let { args("--votes-per-eb=$it") }
    project.findProperty("leiosProfileTxRefsPerEb")?.toString()?.let { args("--tx-refs-per-eb=$it") }
    project.findProperty("leiosProfileDuplicates")?.toString()?.let { args("--duplicates=$it") }
    project.findProperty("leiosProfileQuerySamples")?.toString()?.let { args("--query-samples=$it") }
}
