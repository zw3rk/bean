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
    implementation(project(":cbor"))
    implementation(project(":crypto"))
    implementation(project(":ledger-byron"))
    implementation(project(":ledger-conway"))
    implementation(project(":plutus-uplc"))
    implementation(project(":storage"))
    // For the ingest path: BlockView (era-tagged block decode) + the N2C chain-sync client.
    implementation(project(":network-protocols"))

    testImplementation(project(":testkit"))
    // Test-only (like JUnit/jqwik — never on the runtime classpath, so rule 10 holds): validate the
    // Ogmios endpoint's responses against the vendored ogmios.dev v7.0 JSON schema. Brings Jackson
    // (used only to parse bean's response strings into a JsonNode for the validator). See
    // bean-index/src/test/resources/ogmios/v7.0/PROVENANCE.md and lode/plan/ogmios-conformance.md.
    testImplementation("com.networknt:json-schema-validator:1.5.6")
}

// Deployable entrypoint (`make dist-index`): the `application` plugin's `installDist` produces a
// self-contained `bin/bean-index` + `lib/` bundle (mirrors bean-wallet). The generated launcher
// carries `--enable-native-access` for storage's IndexSegment mmap + ledger-conway's snapshot mmap.
application {
    mainClass.set("com.zw3rk.bean.index.BeanIndexMain")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// bean-index backs the index off-heap with storage's IndexSegment (mmap via the Foreign Function &
// Memory API), a restricted method — grant native access on the test/exec JVMs (ADR-0008 allow-list;
// bean-index is registered in scripts/check-native-access.sh).
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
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
    if (project.hasProperty("cntDexExportArgs")) {
        args((project.property("cntDexExportArgs") as String).split(" "))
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
