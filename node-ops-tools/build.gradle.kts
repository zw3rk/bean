import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":bean-commons"))
    implementation(zw3rkDependency(":node-diagnostics"))
    implementation(zw3rkDependency(":node-diffusion"))
    implementation(zw3rkDependency(":network-protocols"))
    implementation(zw3rkDependency(":consensus"))
    implementation(zw3rkDependency(":crypto"))
    implementation(zw3rkDependency(":ledger-conway"))
}

application {
    mainClass.set("com.zw3rk.bean.node.tools.NodeOpsToolsMain")
    applicationDefaultJvmArgs = listOf("-Xmx2g", "--enable-native-access=ALL-UNNAMED")
}

// Preserve the historical Gradle entrypoints while the installed dispatcher provides one
// external Bitgongjakso distribution.
tasks.register<JavaExec>("utxoHealth") {
    group = "verification"
    description = "Check the UTxO overlay point vs the durable chain-store tip (the no-gap invariant)."
    mainClass.set("com.zw3rk.bean.node.UtxoHealthMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("utxoHealthArgs")) {
        args((project.property("utxoHealthArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("followStallProbe") {
    group = "application"
    description = "Trace the live pipelined ChainSync window against real peers (Cause-B RCA)."
    mainClass.set("com.zw3rk.bean.node.FollowStallProbeMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("probeArgs")) {
        args((project.property("probeArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("captureStakingQueries") {
    group = "application"
    description = "Capture N2C staking-query reply goldens from a node socket (oracle or bean)."
    mainClass.set("com.zw3rk.bean.node.localclient.StakingQueryCaptureMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("captureArgs")) {
        args((project.property("captureArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("blockCapture") {
    group = "application"
    description = "Capture a single block from a live peer to a file (Dijkstra body-hash RCA)."
    mainClass.set("com.zw3rk.bean.node.leios.BlockCaptureMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    if (project.hasProperty("captureArgs")) {
        args((project.property("captureArgs") as String).split(" ").filter { it.isNotBlank() })
    }
}

tasks.register<JavaExec>("leiosKeyGen") {
    group = "application"
    description = "Generate a Leios BLS committee voting key (no-clobber; separate from Preview keys)."
    mainClass.set("com.zw3rk.bean.node.leios.LeiosKeyGenMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    if (project.hasProperty("leiosArgs")) {
        args((project.property("leiosArgs") as String).split(" ").filter { it.isNotBlank() })
    }
}

tasks.register<JavaExec>("voteMisses") {
    group = "application"
    description = "Print each non-catch-up Leios vote miss with full RCA context from the vote ledger."
    mainClass.set("com.zw3rk.bean.node.leios.VoteMissReport")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("csv")) {
        args(project.property("csv") as String)
    }
}

tasks.register<JavaExec>("etaScheduleProbe") {
    group = "verification"
    description = "Probe one pool's leader slots for a given η/σ (η insurance tie-in)."
    mainClass.set("com.zw3rk.bean.node.replay.EtaScheduleProbeMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = "2g"
    if (project.hasProperty("etaProbeArgs")) {
        args(
            (project.property("etaProbeArgs") as String)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() })
    }
}

tasks.register<JavaExec>("etaContinue") {
    group = "verification"
    description = "Continue a praos-nonce checkpoint over peer headers to the freeze (η probe)."
    mainClass.set("com.zw3rk.bean.node.replay.EtaContinueMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = "2g"
    if (project.hasProperty("etaContinueArgs")) {
        args(
            (project.property("etaContinueArgs") as String)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() })
    }
}

tasks.register<JavaExec>("genesisRatifyCompare") {
    group = "application"
    description = "Diff bean's genesis-ratify per-boundary candidates vs a cardano-node oracle."
    mainClass.set("com.zw3rk.bean.node.replay.GenesisRatifyCompareMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("compareArgs")) {
        args(
            (project.property("compareArgs") as String)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() })
    }
}

tasks.register<JavaExec>("discoverPeers") {
    group = "verification"
    description = "Discover relays via the N2N PeerSharing protocol (M8-net peer fan-out)."
    mainClass.set("com.zw3rk.bean.node.sync.PeerDiscoveryMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("discoverArgs")) {
        args((project.property("discoverArgs") as String).split(" "))
    }
}

// #157 — OFFLINE real-ImmutableDb VERIFY soak: replay a real settled ImmutableDb through the
// production σ+gov fold, writing/validating a LedgerCheckpoint at each settled epoch boundary and
// asserting byte-exact σ+gov (fresh-fold ≡ restore-then-fold, incl. the incremental-UTxO-stake
// re-derivation the live VERIFY path skips). No network — reads only the on-disk db + Mithril
// snapshot. Exits non-zero on any DIVERGENCE. See LedgerCheckpointRealDbSoak.
//   nix develop -c gradle :node-ops-tools:ledgerCheckpointRealDbSoak \
//     -Dsoak.immutabledb=/path/to/db/preprod/immutable \
//     -Dsoak.snapshot=/path/to/mithril/snapshot-dir -Dsoak.network=preprod
tasks.register<JavaExec>("ledgerCheckpointRealDbSoak") {
    group = "verification"
    description = "#157 offline real-ImmutableDb VERIFY soak: byte-exact σ+gov fresh-fold ≡ resume-fold."
    mainClass.set("com.zw3rk.bean.node.LedgerCheckpointRealDbSoak")
    classpath = sourceSets["main"].runtimeClasspath
    // The off-heap overlay (SnapshotUtxoLsm) uses the Foreign Function & Memory API.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Forward the -Dsoak.* knobs to the forked JVM (Gradle runs this in a child process).
    for (p in listOf(
        "soak.immutabledb", "soak.snapshot", "soak.network", "soak.workdir", "soak.k",
        "soak.boundary.stride", "soak.shadow.max", "soak.settled-checkpointer",
    )) {
        System.getProperty(p)?.let { systemProperty(p, it) }
    }
    // Also accept the space-separated -PsoakArgs="--immutable-db … --snapshot …" style.
    if (project.hasProperty("soakArgs")) {
        args((project.property("soakArgs") as String).split(" "))
    }
}

// Offline epoch-nonce (η) refold over a COPY of a from-genesis ChainDb — the RCA harness for the
// leios ep17 η divergence: drives the production FromGenesisEpochNonce fold over the settled
// canonical chain and prints η at every epoch transition (compare vs the live node's logged η).
//   gradle :node-ops-tools:etaRefold -PetaRefoldArgs="--immutable <dirCopy> --shelley-genesis <file>"
tasks.register<JavaExec>("etaRefold") {
    group = "verification"
    description = "RCA: refold the Praos epoch nonce η from a ChainDb copy (per-epoch η prints)."
    mainClass.set("com.zw3rk.bean.node.replay.EtaRefoldMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = "4g"
    if (project.hasProperty("etaRefoldArgs")) {
        args((project.property("etaRefoldArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// RCA diagnostic (work/v2ctx-rca): drive ONE target Conway tx through the production phase-2
// ScriptContext builder the way Phase2GenesisSoak does, dumping bean's built ScriptContext for a
// field-level diff vs the node (ctxdump). Run:
//   gradle :node-ops-tools:v2CtxRca -Pv2Args="<immutableDir> <txIdHex> <outDir> [stopChunk]"
tasks.register<JavaExec>("v2CtxRca") {
    group = "verification"
    description = "RCA: build bean's V2 ScriptContext for a single tx (diff vs node ctxdump)."
    mainClass.set("com.zw3rk.bean.node.replay.V2CtxRcaMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = project.findProperty("v2Heap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-XX:+UseG1GC")
    // Forward the CEK per-category tally flag so the evalV2/evalV3 cost-accounting RCA can diff
    // bean's per-builtin / per-step ExBudget against the node's ctxdump tally.
    if (project.hasProperty("cekTally")) {
        systemProperty("cardano.bean.cek.tally", project.property("cekTally").toString())
    }
    if (project.hasProperty("bsDump")) {
        systemProperty("cardano.bean.rca.bsdump", project.property("bsDump").toString())
    }
    if (project.hasProperty("cekTrace")) {
        systemProperty("cardano.bean.cek.trace", project.property("cekTrace").toString())
    }
    // Pin the ledger protocol major for the PV-conditional ScriptContext translation (the Conway
    // bootstrap-phase deposit drop) when the header's advertised version runs ahead of the enacted
    // pv. Diagnostic only — the soak/live path uses the real per-block / enacted version.
    if (project.hasProperty("pvOverride")) {
        systemProperty("cardano.bean.rca.pvOverride", project.property("pvOverride").toString())
    }
    // Wire the network SlotTime (slot→POSIX) for the ScriptContext validity interval, so the lean
    // dump's ctx matches the soak byte-for-byte (the pre-Conway budget RCA).
    if (project.hasProperty("rcaNetwork")) {
        systemProperty("cardano.bean.rca.network", project.property("rcaNetwork").toString())
    }
    if (project.hasProperty("v2Args")) {
        args((project.property("v2Args") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// M8-net research probe: intersect at origin on a live peer and dump the first ChainSync headers.
//   gradle :node-ops-tools:genesisSyncProbe -PprobeArgs="<host> <port> <magic> [n]"
tasks.register<JavaExec>("genesisSyncProbe") {
    group = "verification"
    description = "Probe a live peer's from-origin ChainSync headers (M8-net Byron header research)."
    mainClass.set("com.zw3rk.bean.node.sync.GenesisSyncProbe")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("probeArgs")) {
        args((project.property("probeArgs") as String).split(" "))
    }
}
