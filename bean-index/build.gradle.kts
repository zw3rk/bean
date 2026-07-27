import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-index is an optional, first-party history/analytics indexer (ADR-0011). It runs alongside a
// bean node, consumes the chain, and serves derived/historical/analytic queries. Dependencies flow
// downward only (the dep-direction gate ranks it 6, a leaf): it reuses ledger-conway decoding,
// storage's off-heap segments, plutus-uplc Data decoding (CIP-68 + DEX datums), and the N2C client.
// The node (node-app) never depends on it — it stays a pure leaf consumer.
dependencies {
    implementation(project(":dex-pending"))
    implementation(project(":kalxas-chain-model"))
    implementation(project(":kalxas-chain-adapter"))
    implementation(zw3rkDependency(":cbor"))
    implementation(zw3rkDependency(":crypto"))
    implementation(zw3rkDependency(":ledger-byron"))
    implementation(zw3rkDependency(":ledger-conway"))
    implementation(zw3rkDependency(":plutus-uplc"))
    implementation(zw3rkDependency(":storage"))
    // For the ingest path: BlockView (era-tagged block decode) + the N2C chain-sync client.
    implementation(zw3rkDependency(":network-protocols"))
    // The pre-Babbage (TPraos) block-header decode for the from-genesis block-producer id (W1b of
    // lode/plan/from-genesis-accounting-and-checkpoint.md). A legal downward edge (consensus rank 5
    // < bean-index rank 6); the dep-direction gate enforces it.
    implementation(zw3rkDependency(":consensus"))
    // Experimental backend only. The artifact carries its supported native libraries in the jar;
    // keep this dependency module-local so lower ledger/storage modules remain RocksDB-free.
    implementation("org.rocksdb:rocksdbjni:10.10.1")
    // Step 3 (lode/plan/bean-index-100k-scaling.md): Helidon Nima WebServer — a virtual-thread-native,
    // blocking, HTTP/1.1 + HTTP/2 server (Apache-2.0). Replaces the JDK com.sun.net.httpserver
    // (HTTP/1.1, reference-grade) on the query surfaces so 100k req/s is transport-feasible.
    implementation("io.helidon.webserver:helidon-webserver:4.4.0")
    implementation("io.helidon.webserver:helidon-webserver-http2:4.4.0")

    // Test-only (like JUnit/jqwik — never on the runtime classpath, so rule 10 holds): validate the
    // Ogmios endpoint's responses against the vendored ogmios.dev v7.0 JSON schema. Brings Jackson
    // (used only to parse bean's response strings into a JsonNode for the validator). See
    // bean-index/src/test/resources/ogmios/v7.0/PROVENANCE.md and lode/plan/ogmios-conformance.md.
    testImplementation("com.networknt:json-schema-validator:1.5.6")
}

val beanIndexNativeAccessArg = "--enable-native-access=ALL-UNNAMED"

// Deployable entrypoint (`make dist-index`): the `application` plugin's `installDist` produces a
// self-contained `bin/bean-index` + `lib/` bundle (mirrors bean-wallet). The generated launcher
// carries `--enable-native-access` for storage/ledger mmap and RocksDB JNI in the RocksDB backend.
application {
    mainClass.set("com.zw3rk.bean.index.BeanIndexMain")
    applicationDefaultJvmArgs = listOf(beanIndexNativeAccessArg)
}

// bean-index backs indexes with storage mmap and the RocksDB backend's JNI library.
// Grant native access on test/exec JVMs under ADR-0008's module allow-list; bean-index is registered
// in scripts/check-native-access.sh.
tasks.withType<Test>().configureEach {
    jvmArgs(beanIndexNativeAccessArg)
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs(beanIndexNativeAccessArg)
}

// The snapshot-bootstrap integration test (SnapshotBootstrapIT) loads a whole Conway snapshot's UTxO
// set into the in-memory index (a few GB for Preview), so the integration tests need a real heap.
// Unit tests stay on the default lean heap.
tasks.matching { it.name == "integrationTest" }.configureEach {
    (this as? Test)?.maxHeapSize = "8g"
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

tasks.register<JavaExec>("cntDexExport") {
    group = "application"
    description = "Export settled-chain CNT/DEX ClickHouse JSONEachRow rows."
    mainClass.set("com.zw3rk.bean.index.CntDexExportMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    // Bound the export heap so it fits alongside a running mainnet bean-index node (~26g) on the
    // 62g box. --token-metadata now spills CIP-25 mint metadata to disk (OnDiskCip25Records), so a
    // from-genesis mainnet fold of ~10M assets stays well under this cap. Override with
    // -PcntDexExportHeap=<size> when a run genuinely needs more.
    maxHeapSize = (project.findProperty("cntDexExportHeap")?.toString() ?: "16g")
    if (project.hasProperty("cntDexExportArgs")) {
        args((project.property("cntDexExportArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("cip25Backfill") {
    group = "application"
    description = "One-time populate the ASSET_CIP25 CF for an existing RocksDB index (#96)."
    mainClass.set("com.zw3rk.bean.index.Cip25BackfillMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    // One ImmutableDB fold writing only the ASSET_CIP25 CF — bounded heap, no full index rebuild.
    maxHeapSize = (project.findProperty("cip25BackfillHeap")?.toString() ?: "8g")
    if (project.hasProperty("cip25BackfillArgs")) {
        args((project.property("cip25BackfillArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("sundaeV3PoolAudit") {
    group = "application"
    description = "Audit unregistered SundaeSwap V3 pool candidates in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.SundaeSwapV3PoolAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("sundaeV3PoolAuditArgs")) {
        args((project.property("sundaeV3PoolAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("sundaeV3OrderAudit") {
    group = "application"
    description = "Audit SundaeSwap V3 order UTxOs for Record and stake-variant fixture candidates in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.SundaeSwapV3OrderAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("sundaeV3OrderAuditArgs")) {
        args((project.property("sundaeV3OrderAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("sundaeV3PoolSpendAudit") {
    group = "application"
    description = "Audit SundaeSwap V3 spent pool UTxOs for non-swap pool-spend variant candidates in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.SundaeSwapV3PoolSpendAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("sundaeV3PoolSpendAuditArgs")) {
        args((project.property("sundaeV3PoolSpendAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("muesliAmmOneSideDepositAudit") {
    group = "application"
    description = "Audit MuesliSwap AMM batch orders for OneSideDeposit candidates in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.MuesliSwapAmmOneSideDepositAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("muesliAmmOneSideDepositAuditArgs")) {
        args((project.property("muesliAmmOneSideDepositAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("muesliOrderBookAudit") {
    group = "application"
    description = "Audit MuesliSwap order-book order UTxOs for spent fill/cancel candidates in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.MuesliSwapOrderBookAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("muesliOrderBookAuditArgs")) {
        args((project.property("muesliOrderBookAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("geniusYieldOrderBookAudit") {
    group = "application"
    description = "Audit GeniusYield config/reference/order UTxOs for execution candidates in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("geniusYieldOrderBookAuditArgs")) {
        args((project.property("geniusYieldOrderBookAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("splashSpectrumConsumedOrderAudit") {
    group = "application"
    description = "Audit Splash/Spectrum operation-order UTxOs and pool context in an off-heap index."
    mainClass.set("com.zw3rk.bean.index.dex.SplashSpectrumConsumedOrderAuditMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("splashSpectrumConsumedOrderAuditArgs")) {
        args((project.property("splashSpectrumConsumedOrderAuditArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("indexSoak") {
    group = "verification"
    description = "Oracle cross-check: backfill --immutabledb + diff vs a node's --oracle-utxo dump."
    mainClass.set("com.zw3rk.bean.index.OracleSoakMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    // A full-network from-genesis fold holds the whole UTxO + history in memory — needs a real heap.
    maxHeapSize = (project.findProperty("soakHeap")?.toString() ?: "12g")
    if (project.hasProperty("soakArgs")) {
        args((project.property("soakArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("rollbackDriver") {
    group = "application"
    description = "Serve a controlled N2N ChainSync rollback window for preview LSM cutover evidence."
    mainClass.set("com.zw3rk.bean.index.rollback.PreviewLsmRollbackDriverMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("rollbackDriverArgs")) {
        args((project.property("rollbackDriverArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("rollbackFixture") {
    group = "application"
    description = "Build a tiny synthetic LSM + driver ImmutableDB for local rollback evidence drills."
    mainClass.set("com.zw3rk.bean.index.rollback.SyntheticRollbackFixtureMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("rollbackFixtureArgs")) {
        args((project.property("rollbackFixtureArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("leiosIndexProfile") {
    group = "benchmark"
    description = "Profile synthetic Leios RocksDB insert/query/reopen workload and emit TSV evidence."
    mainClass.set("com.zw3rk.bean.index.leios.LeiosIndexProfileMain")
    classpath = sourceSets["main"].runtimeClasspath
    project.findProperty("leiosProfileOutDir")?.toString()?.let { args("--out-dir=$it") }
    project.findProperty("leiosProfileEbs")?.toString()?.let { args("--ebs=$it") }
    project.findProperty("leiosProfileVotesPerEb")?.toString()?.let { args("--votes-per-eb=$it") }
    project.findProperty("leiosProfileTxRefsPerEb")?.toString()?.let { args("--tx-refs-per-eb=$it") }
    project.findProperty("leiosProfileDuplicates")?.toString()?.let { args("--duplicates=$it") }
    project.findProperty("leiosProfileQuerySamples")?.toString()?.let { args("--query-samples=$it") }
}
