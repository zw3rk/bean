/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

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
    implementation(project(":network-mux")) // Mux, StreamBearer, MiniProtocolId (WS85 loopback relay)
    implementation(project(":consensus")) // BlockPacker, BlockForge
    implementation(project(":ledger-conway")) // ConwayBlockBody, Mempool
    implementation(project(":ledger-dijkstra")) // e70 transaction decoding
    implementation(project(":storage")) // ChainDb, ImmutableDb
    implementation(project(":crypto")) // Ed25519, Blake2b
    implementation(project(":cbor")) // CborWriter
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
    // -PjmhJava=<java binary> runs the harness (and, unless -jvm is given, its forks) on another JDK,
    // e.g. GraalVM next to the devshell's Temurin (make bench-nightly BENCH_JAVA=...).
    project.findProperty("jmhJava")?.toString()?.let { setExecutable(it) }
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

tasks.register<JavaExec>("mempoolAtCapConvoy") {
    group = "benchmark"
    description = "At-cap admission convoy: reconcile (forge-readiness) wall time below-cap vs at-cap-shed vs at-cap-reject."
    mainClass.set("com.zw3rk.bean.benchmark.MempoolAtCapConvoyMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xmx6g", "-Dcardano.bean.mempool.trace=false")
    project.findProperty("mempoolSize")?.toString()?.let { args("--size=$it") }
    project.findProperty("mempoolSpare")?.toString()?.let { args("--spare=$it") }
    project.findProperty("mempoolAdmitThreads")?.toString()?.let { args("--admit-threads=$it") }
    project.findProperty("mempoolPhaseMillis")?.toString()?.let { args("--phase-millis=$it") }
    project.findProperty("mempoolReconcileEveryMillis")?.toString()?.let { args("--reconcile-every-millis=$it") }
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

tasks.register<JavaExec>("leiosClosurePrefetchProfile") {
    group = "benchmark"
    description = "WS85: serial vs bounded-parallel EB closure fetch on a local loopback relay (before/after)."
    mainClass.set("com.zw3rk.bean.benchmark.LeiosClosurePrefetchMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("leiosPrefetchArgs")) {
        args((project.property("leiosPrefetchArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("e70ValidationProfile") {
    group = "benchmark"
    description = "Profile a fully evaluated e70 reference-script transaction."
    mainClass.set("com.zw3rk.bean.benchmark.E70ValidationProfile")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    project.findProperty("e55Fixture")?.toString()?.let { args("--fixture=$it") }
    project.findProperty("e55Warmup")?.toString()?.let { args("--warmup=$it") }
    project.findProperty("e55Samples")?.toString()?.let { args("--samples=$it") }
    project.findProperty("e55Java")?.toString()?.let { setExecutable(it) }
}

// A single verification fold can be run without collecting timing data.
tasks.register<JavaExec>("e70ClosureProfile") {
    group = "benchmark"
    description = "Profile 50 valid transactions sharing the e70 reference outputs."
    mainClass.set("com.zw3rk.bean.benchmark.E70ClosureProfile")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("e55VerifyOnly")) args("--verify-only")
    project.findProperty("e55Java")?.toString()?.let { setExecutable(it) }
}
