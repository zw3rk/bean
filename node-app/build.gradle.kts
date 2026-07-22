plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":network-protocols")) // api-exposes network-mux + cbor
    implementation(project(":storage"))
    // Shared trust-boundary utility libraries (G2): BoundedJson parses the fork-oracle's
    // /v1/chain response (SentryChainClient, com.zw3rk.bean.node.forkoracle) — untrusted
    // network JSON with hard size/depth/string caps, rather than a hand-rolled parser.
    implementation(project(":bean-commons"))
    implementation(project(":ledger-conway"))
    // Dijkstra phase-1 validator + standalone-tx decoder for the Leios D1 TxApplier<LedgerHandle>
    // binding (LedgerHandleTxApplier). Reuses ledger-conway byte-exact; node-app is the only module
    // already depending on consensus + storage + ledger-conway, so it is the natural home for the
    // cross-module binding (consensus must NOT depend on node-app).
    implementation(project(":ledger-dijkstra"))
    implementation(project(":ledger-byron")) // Byron address codec for the genesis-UTxO loader (M8)
    implementation(project(":consensus"))
    implementation(project(":crypto")) // KES/Ed25519/Blake2b
    implementation(project(":crypto-ffi-sodium")) // VRF via FFM
    // The from-genesis phase-2 cost-model fold (ADR-0027 G2.5/G4, harness-only) flattens the named
    // alonzo-genesis PlutusV1 cost model into the canonical wire order (CostModelParamOrder). A
    // downward edge (node-app rank 6 → plutus-uplc rank 2); plutus-uplc is already on node-app's
    // runtime classpath transitively via ledger-conway (which uses it for Phase2Validator).
    implementation(project(":plutus-uplc"))

    // In-node Mithril snapshot download (ADR-0014): decompress + untar the .tar.zst archives.
    // zstd-jni is commons-compress's zstd backend. Non-crypto deps — the snapshot is re-verified
    // fail-closed regardless of what fetched it, so the codec is untrusted plumbing.
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("com.github.luben:zstd-jni:1.5.6-8")

    testImplementation("com.tngtech.archunit:archunit:1.3.0")
    // Test-only: the from-genesis phase-2 cost-model regressions construct the canonical deployed
    // PlutusV1/V2 cost vectors + flat-encode a UPLC validator (CostModelFromFlat / UplcFlatEncoder).
    // plutus-uplc is a leaf below ledger-conway (which already uses it at runtime); the
    // dependency-direction gate excludes testImplementation, so this is a test-classpath edge only.
    testImplementation(project(":plutus-uplc"))
}

// node-app uses the Foreign Function & Memory API at runtime (VRF via crypto-ffi-sodium, mmap
// storage, and ProcessMemory's proc_pid_rusage self-report). Grant native access on the test JVMs
// too so FFM-touching tests run without the restricted-method warning.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

application {
    mainClass.set("com.zw3rk.bean.node.Main")
    applicationDefaultJvmArgs =
        listOf(
            "--enable-native-access=ALL-UNNAMED",
            // TP-4: NonBlockingDnsResolver reads the system nameservers via sun.net.dns reflection;
            // without this export it transparently falls back to the system resolver (no fast path).
            "--add-exports=java.base/sun.net.dns=ALL-UNNAMED")
}

// #61: embed the build's git short hash (the same identity the deploy bundle carries,
// cardano-bean-<git-short-hash>) as a classpath resource so the running producer can stamp its
// version into forge-restarts-<net>.csv for the forge PDF — replacing the manual append in the
// deploy swap script. Reproducible: `git rev-parse --short HEAD`, degrading to "unknown" when git or
// a .git dir is unavailable at build time (e.g. a source tarball), so the build never breaks.
// BuildVersion reads it from /build-info.properties at runtime.
val buildInfoDir = layout.buildDirectory.dir("generated/build-info")
val generateBuildInfo by tasks.registering {
    val outFile = buildInfoDir.map { it.file("build-info.properties") }
    val repoDir = projectDir // captured for the configuration cache (no Project access at exec time)
    outputs.file(outFile)
    outputs.upToDateWhen { false } // cheap; a new commit changes the hash without changing inputs
    doLast {
        val gitShort =
            runCatching {
                val proc =
                    ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                        .directory(repoDir)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                if (proc.waitFor() == 0 && out.isNotEmpty()) out else null
            }.getOrNull() ?: "unknown"
        val f = outFile.get().asFile
        f.parentFile.mkdirs()
        f.writeText("git.short=$gitShort\n")
    }
}

// Wire the generated resource onto the main classpath (lands at /build-info.properties).
sourceSets["main"].resources.srcDir(buildInfoDir)
tasks.named("processResources") { dependsOn(generateBuildInfo) }

tasks.test {
    // node-app unit tests that exercise FFM (e.g. DalekBatchVerifierTest) need native access and the
    // in-repo ed25519-dalek cdylib path; the affected test self-skips when the lib is absent, so the
    // JVM-only build still passes without the Rust toolchain.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val batchLib = project(":crypto-ffi-sodium")
        .file("native/ed25519-batch/target/release/${System.mapLibraryName("ed25519batch")}")
    if (batchLib.exists()) {
        systemProperty("cardano.bean.libed25519batch.path", batchLib.absolutePath)
    }
    // #77 follow-path fail-open toggles: a `-D` on the gradle CLI sets the property on the daemon,
    // not this forked test JVM — forward the kill-switch + quorum override so a test/soak can pin the
    // old ban-all behaviour or a custom quorum explicitly.
    listOf("cardano.bean.follow.failopen.off", "cardano.bean.follow.failopen.quorum").forEach { p ->
        System.getProperty(p)?.let { systemProperty(p, it) }
    }
}

// M3.5 cross-check: forge a genesis-successor block as a real pool and serve it over N2N, so a
// stock cardano-node (run as a relay) can adopt it. Run:
//   nix develop -c gradle :node-app:forgeServe -PforgeArgs="<pool-keys-dir> <epoch-nonce-hex> [port]"
tasks.register<JavaExec>("forgeServe") {
    group = "application"
    description = "Forge a block as a pool and serve it over Node-to-Node (M3.5 cross-check)."
    mainClass.set("com.zw3rk.bean.node.forge.ForgeServeMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("forgeArgs")) {
        args((project.property("forgeArgs") as String).split(" "))
    }
}

// #152 — authoritative on-chain win-rate generator: turn a forge-metrics-<net>.csv into
// forge-adoption-authoritative-<net>.csv by asking the #150 ForgeAdoptionOracle (Koios/KleioScan)
// the real fate of every settled forged block. The forge report reads that CSV as the HEADLINE win
// rate (replacing the proven-broken follow-back tracker). Run:
//   nix develop -c gradle :node-app:forgeAdoptionAuthoritative \
//     -PadoptionArgs="--network preprod --metrics forge-metrics-preprod.csv"
tasks.register<JavaExec>("forgeAdoptionAuthoritative") {
    group = "verification"
    description = "Generate the authoritative on-chain win-rate CSV from forge-metrics (#152)."
    mainClass.set("com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritativeMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("adoptionArgs")) {
        args((project.property("adoptionArgs") as String).split(" "))
    }
}

// Phase 3 consumer C — SHADOW ONLY: the sentry fleet's passive fork oracle (GET /v1/chain via
// SentryAdoptionOracle) run into its OWN forge-adoption-sentry-<net>.csv, kept separate from the
// authoritative forge-adoption-authoritative-<net>.csv above so its verdicts can be diffed against
// Koios/KleioScan over an epoch before anyone trusts it. Does not touch forgeAdoptionAuthoritative
// or its output. Run:
//   nix develop -c gradle :node-app:forgeAdoptionSentry \
//     -PadoptionArgs="--network preprod --metrics forge-metrics-preprod.csv"
tasks.register<JavaExec>("forgeAdoptionSentry") {
    group = "verification"
    description = "Generate the SHADOW sentry-fork-oracle win-rate CSV from forge-metrics (Phase 3 consumer C)."
    mainClass.set("com.zw3rk.bean.node.forge.SentryAdoptionMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("adoptionArgs")) {
        args((project.property("adoptionArgs") as String).split(" "))
    }
}

// SHADOW win-rate CSV sourced over N2N ChainSync (findIntersect membership) instead of any external
// indexer — asks live network peers "is this forged block on your chain?". Writes a SEPARATE
// forge-adoption-n2n-<net>.csv for diffing against Koios/KleioScan before anyone trusts it. Does not
// touch forgeAdoptionAuthoritative or its output. Needs --enable-native-access (mux/crypto). Run:
//   nix develop -c gradle :node-app:forgeAdoptionN2n \
//     -Pn2nArgs="--network leios --peer leios:149.248.207.219:3003:164"
tasks.register<JavaExec>("forgeAdoptionN2n") {
    group = "verification"
    description = "Generate the SHADOW N2N-wire win-rate CSV from forge-metrics (no external indexer)."
    mainClass.set("com.zw3rk.bean.node.forge.N2NAdoptionMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("n2nArgs")) {
        args((project.property("n2nArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// M4.5 cross-check: serve the Node-to-Client socket so a stock cardano-cli can submit through us.
//   nix develop -c gradle :node-app:localNode -PlocalNodeArgs="--socket <path> --magic <n>"
tasks.register<JavaExec>("localNode") {
    group = "application"
    description = "Serve the Node-to-Client socket (N2C handshake + LocalTxSubmission → mempool)."
    mainClass.set("com.zw3rk.bean.node.localclient.LocalNodeMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("localNodeArgs")) {
        args((project.property("localNodeArgs") as String).split(" "))
    }
}

// #75 — on-demand UTxO-overlay health check: compare the persisted overlay point against the
// durable chain-store tip (no node start, no UTxO scan). Exits non-zero when the overlay is AHEAD
// of the chain store (the no-gap invariant violation — `query utxo` may be gapped).
//   nix develop -c gradle :node-app:utxoHealth -PutxoHealthArgs="--db-dir db/preview"
tasks.register<JavaExec>("utxoHealth") {
    group = "verification"
    description = "Check the UTxO overlay point vs the durable chain-store tip (the no-gap invariant)."
    mainClass.set("com.zw3rk.bean.node.UtxoHealthMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("utxoHealthArgs")) {
        args((project.property("utxoHealthArgs") as String).split(" "))
    }
}

// #157 — OFFLINE real-ImmutableDb VERIFY soak: replay a real settled ImmutableDb through the
// production σ+gov fold, writing/validating a LedgerCheckpoint at each settled epoch boundary and
// asserting byte-exact σ+gov (fresh-fold ≡ restore-then-fold, incl. the incremental-UTxO-stake
// re-derivation the live VERIFY path skips). No network — reads only the on-disk db + Mithril
// snapshot. Exits non-zero on any DIVERGENCE. See LedgerCheckpointRealDbSoak.
//   nix develop -c gradle :node-app:ledgerCheckpointRealDbSoak \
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

// Full node: follow the network, diffuse the mempool over N2N, and serve N2C — so cardano-cli can
// submit through us and the tx reaches the network.
//   nix develop -c gradle :node-app:fullNode -PnodeArgs="--network preview --socket <path>"
tasks.register<JavaExec>("fullNode") {
    group = "application"
    description = "Run as a full node: follow + diffuse the mempool over N2N + serve N2C."
    mainClass.set("com.zw3rk.bean.node.FullNodeMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Forward the libsodium absolute path to the forked JVM (CRY-1): macOS strips DYLD_* from a
    // hardened-runtime fork, so a bare leaf name fails to dlopen here even though the nix shell sets
    // DYLD_FALLBACK_LIBRARY_PATH. run-node.sh resolves the absolute path and passes it via -D;
    // SodiumEd25519/SodiumVrf honour it (else fall back to the platform name — a no-op on Linux).
    System.getProperty("cardano.bean.libsodium.path")?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    // Forward the phase-2 forensic-capture dir (diagnostic; off unless set) to the forked JVM.
    System.getProperty("cardano.bean.phase2.capture")?.let {
        systemProperty("cardano.bean.phase2.capture", it)
    }
    // Always-on JDK Flight Recording (lode/plan/live-performance-framework.md §8 B6/E12). With
    // -PbeanJfr=<live|forensic>, start a recording on THIS forked JVM (not the Gradle JVM) using the
    // bundled bean .jfc profile, dumping on exit to -PbeanJfrOut. `maxsize` bounds a long SPO run.
    if (project.hasProperty("beanJfr")) {
        val profile = project.property("beanJfr") as String
        val jfc = file("src/main/resources/jfr/bean-$profile.jfc")
        require(jfc.exists()) { "unknown JFR profile '$profile' — no $jfc (expected live|forensic)" }
        val out = (project.findProperty("beanJfrOut") as String?) ?: "bean-$profile.jfr"
        jvmArgs(
            // NativeMemoryTracking=summary so the profiles' jdk.NativeMemoryUsage events actually
            // populate (JFR records nothing for them without NMT). Modest overhead, opt-in via JFR.
            "-XX:NativeMemoryTracking=summary",
            "-XX:StartFlightRecording=settings=${jfc.absolutePath},filename=$out," +
                "dumponexit=true,name=bean,maxsize=512m",
        )
    }
    if (project.hasProperty("nodeArgs")) {
        args((project.property("nodeArgs") as String).split(" "))
    }
}

// Light fan-out relay (#58): follow ONE upstream (a NAT'd bean producer over its WireGuard link)
// and fan its chain out to public peers — no ledger, no validation, no block production, so NO
// native crypto. bean's datacenter amplifier, replacing the per-port socat/SSH forwarder.
//   gradle :node-app:relay -PrelayArgs="--network preview --upstream 10.2.0.4:3001 --listen 3001"
tasks.register<JavaExec>("relay") {
    group = "application"
    description = "Run the light fan-out relay: follow one upstream + fan its chain out to peers."
    mainClass.set("com.zw3rk.bean.node.relay.RelayMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("relayArgs")) {
        args((project.property("relayArgs") as String).split(" "))
    }
}

// Topology-(i) offline ceremony (#58): mint a relay-auth key + cold-signed cert so a NAT'd producer
// can authenticate to its relay's --upstream-listen port. Reads the pool cold key from a FILE; run
// OFFLINE where the cold key lives. Full procedure: lode/runbooks/relay-auth-keygen.md
//   gradle :node-app:relayAuthKeygen -PkeygenArgs="/path/to/cold.skey [counter]"
tasks.register<JavaExec>("relayAuthKeygen") {
    group = "application"
    description = "Mint a relay-auth key + cold-signed cert (offline) for topology (i) producer auth."
    mainClass.set("com.zw3rk.bean.node.relay.RelayAuthKeygen")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("keygenArgs")) {
        args((project.property("keygenArgs") as String).split(" "))
    }
}

// In-node Mithril snapshot download (ADR-0014): fetch the latest certified snapshot for a network,
// in-process (no mithril-client binary). The download path is native-free (HTTP + zstd + tar + a
// pure Merkle-root content check); the full chain-of-trust is re-verified at boot (`make node`).
// --enable-native-access only quiets zstd-jni's System.load warning.
//   gradle :node-app:downloadSnapshot -PsnapshotArgs="--network preview"
tasks.register<JavaExec>("downloadSnapshot") {
    group = "application"
    description = "Download the latest certified Mithril snapshot in-node (no mithril-client binary)."
    mainClass.set("com.zw3rk.bean.node.SnapshotMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("snapshotArgs")) {
        args((project.property("snapshotArgs") as String).split(" "))
    }
}

// Cause-B follow-stall reproduction probe (fix/follow-stall-stale-forge RCA): drive the exact
// production pipelined ChainSync consume path (tcpFactory + ChainSyncPipeline + pipelinedReceive)
// against live peers with full message-level tracing, to pin the all-peers-frozen wedge the
// producer logs cannot explain (thread-dump evidence 2026-07-17).
//   gradle :node-app:followStallProbe \
//     -PprobeArgs="--magic 2 --minutes 9 --out /tmp/probe.log --peers host:port,host:port"
tasks.register<JavaExec>("followStallProbe") {
    group = "application"
    description = "Trace the live pipelined ChainSync window against real peers (Cause-B RCA)."
    mainClass.set("com.zw3rk.bean.node.FollowStallProbeMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("probeArgs")) {
        args((project.property("probeArgs") as String).split(" "))
    }
}

// N2C staking-query cross-check capture tool (n2c-staking-queries I6): connect to a node's N2C
// socket (a stock cardano-node oracle, or a running bean), run the nine staking LSQ queries, and
// write each reply's raw MsgResult payload CBOR (binary + hex) to an output dir — the goldens the
// offline StakingQueryGoldenCrossCheckIT asserts bean's encoder matches byte-for-byte.
//   gradle :node-app:captureStakingQueries -PcaptureArgs="--socket <path> --out <dir> [--magic 2] [--creds …] [--pools …]"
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

// Follow the live Ouroboros Leios testnet (M9.1): chain-sync the Dijkstra RB chain + the Leios EB
// layer (LeiosNotify offers/votes + LeiosFetch EB bodies) over the mocked/demo wire. Defaults to the
// public Leios relay (leios-node.play.dev.cardano.org:3001, magic 164). With --listen it also relays
// (Level 1); with --vote-key DIR --voter-id N it also casts committee votes (Level 2).
//   gradle :node-app:leiosFollow \
//     -PleiosArgs="[--host H] [--port P] [--magic N] [--db DIR] [--listen PORT] [--vote-key DIR --voter-id N]"
// One-shot fixture capture: pipelined ChainSync from origin to a target slot on a live magic-164
// peer, then BlockFetch that block and dump its bytes + body-hash diagnostics.
//   gradle :node-app:blockCapture -PcaptureArgs="--peer 52.58.138.208:3001 --magic 164 --slot 1657673 --out <file>"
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

tasks.register<JavaExec>("leiosFollow") {
    group = "application"
    description = "Follow the live Leios testnet: RB chain (chain-sync/block-fetch) + EB layer."
    mainClass.set("com.zw3rk.bean.node.leios.LeiosFollowMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Resolve relative paths (--db db/leios, --vote-key devnet/data/leios-keys) against the repo
    // root — next to the voting keys (devnet/data/leios-keys), not the node-app subproject dir —
    // matching leiosKeyGen so the key a `make leios-keygen` wrote is found by `make leios-follow`.
    workingDir = rootProject.projectDir
    if (project.hasProperty("leiosArgs")) {
        args((project.property("leiosArgs") as String).split(" ").filter { it.isNotBlank() })
    }
}

// Export node-app's runtime classpath to a file so the node can be launched as a *plain* java
// process — not through `gradle run`, which would hold a Gradle daemon for the whole (open-ended)
// run and contend with other builds. Use: `gradle :node-app:leiosClasspath` then
// `java -cp "$(cat node-app/build/leios-classpath.txt)" --enable-native-access=ALL-UNNAMED \
//   com.zw3rk.bean.node.leios.LeiosFollowMain <args>` from the repo root.
tasks.register("leiosClasspath") {
    group = "application"
    description = "Write node-app's runtime classpath to build/leios-classpath.txt (run the node standalone)."
    val out = layout.buildDirectory.file("leios-classpath.txt")
    val cp = sourceSets["main"].runtimeClasspath
    inputs.files(cp)
    outputs.file(out)
    doLast { out.get().asFile.writeText(cp.asPath) }
}

// Generate a Leios committee BLS voting key (CIP-0164) into a directory, never clobbering existing
// keys (incl. the Preview SPO keys in devnet/data/preview-pool). Default out: devnet/data/leios-keys.
//   gradle :node-app:leiosKeyGen -PleiosArgs="[--out DIR]"
tasks.register<JavaExec>("leiosKeyGen") {
    group = "application"
    description = "Generate a Leios BLS committee voting key (no-clobber; separate from Preview keys)."
    mainClass.set("com.zw3rk.bean.node.leios.LeiosKeyGenMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Resolve relative paths (devnet/data/leios-keys) against the repo root — next to the Preview
    // pool keys (devnet/data/preview-pool), not the node-app subproject dir.
    workingDir = rootProject.projectDir
    if (project.hasProperty("leiosArgs")) {
        args((project.property("leiosArgs") as String).split(" ").filter { it.isNotBlank() })
    }
}

// Per-EB vote-miss RCA (the LeiosVoteLedger consumer): print each NON-catch-up miss row from
// vote-ledger-<net>.csv with its full context (announce/seen slots, EB hash, closure acquisition
// path + arrival slot, service gate detail) plus the headline votable-voted/votable metric.
//   gradle :node-app:voteMisses [-Pcsv=path/to/vote-ledger-leios.csv]
tasks.register<JavaExec>("voteMisses") {
    group = "application"
    description = "Print each non-catch-up Leios vote miss with full RCA context from the vote ledger."
    mainClass.set("com.zw3rk.bean.node.leios.VoteMissReport")
    classpath = sourceSets["main"].runtimeClasspath
    // Resolve the default vote-ledger-leios.csv (and relative -Pcsv paths) against the repo root,
    // where the node writes its telemetry CSVs.
    workingDir = rootProject.projectDir
    if (project.hasProperty("csv")) {
        args(project.property("csv") as String)
    }
}

// Measurement harness (lode/plan/sync-measurement-harness.md): export a fixed block corpus from a
// local ImmutableDb (the blocks a prior `make node` run settled).
//   gradle :node-app:corpusExport -PcorpusArgs="--immutable <file> --out <dir> --from-block N --count M"
tasks.register<JavaExec>("corpusExport") {
    group = "benchmark"
    description = "Export a fixed block corpus from a local ImmutableDb (the harness's input)."
    mainClass.set("com.zw3rk.bean.node.bench.CorpusExportMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("corpusArgs")) {
        args((project.property("corpusArgs") as String).split(" "))
    }
}

// Measurement harness: replay a corpus against a snapshot with NO network — the reproducible,
// network-free macro benchmark of decode + validation + apply + persist + mempool.
//   gradle :node-app:replayBench -PreplayArgs="--snapshot <dir> --corpus <dir> --validate enforce"
tasks.register<JavaExec>("replayBench") {
    group = "benchmark"
    description = "Replay a block corpus with no network and emit metrics JSON (macro benchmark)."
    mainClass.set("com.zw3rk.bean.node.bench.ReplayBenchmarkMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("replayArgs")) {
        args((project.property("replayArgs") as String).split(" "))
    }
}

// From-genesis validating replay over a local ImmutableDB (genesis-sync #5): seed the Byron AVVM
// genesis, replay genesis→tip validating vkey witnesses + ADA value conservation, carrying the UTxO
// across era boundaries. The heap default is large because the live UTxO grows toward the tip.
//   gradle :node-app:genesisReplay -PgenesisArgs="--immutable <dir> --byron-genesis <file> --chunks N"
tasks.register<JavaExec>("genesisReplay") {
    group = "application"
    description = "Validate the chain from genesis (witnesses + value conservation) over an ImmutableDB."
    mainClass.set("com.zw3rk.bean.node.replay.GenesisReplayMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("genesisHeap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // libsodium gives the ~3.4x Ed25519 verify speedup (the replay's hot path). macOS strips DYLD_*
    // from a forked JVM, so resolve libsodium's absolute path from the dev-shell library path here
    // and pass it via -D (the same CRY-1 trick run-node.sh uses for the node). Falls back to
    // BouncyCastle if not found.
    val libDirs = listOf("DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
        .mapNotNull { System.getenv(it) }.flatMap { it.split(":") }
    val libsodium = libDirs.asSequence()
        .flatMap { d -> sequenceOf("$d/libsodium.dylib", "$d/libsodium.so") }
        .firstOrNull { File(it).isFile }
    (System.getProperty("cardano.bean.libsodium.path") ?: libsodium)?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    // The in-repo ed25519-dalek batch cdylib (make ed25519-batch-lib) — used for the settled-history
    // witness fast path. Optional: the replay keeps the libsodium per-verify if it is not built.
    val batchLib = project(":crypto-ffi-sodium")
        .file("native/ed25519-batch/target/release/${System.mapLibraryName("ed25519batch")}")
    if (batchLib.exists()) {
        systemProperty("cardano.bean.libed25519batch.path", batchLib.absolutePath)
    }
    // Forward the phase-2 soak system properties to the forked JVM. A `-D` on the gradle CLI sets
    // the property on the daemon, not on this JavaExec child — so the concurrent-evaluation toggle
    // (ADR-0029, cardano.bean.phase2.parallel=N) and the forensic-capture dir
    // (cardano.bean.phase2.capture=<dir>) must be propagated explicitly, like libsodium above.
    listOf("cardano.bean.phase2.parallel", "cardano.bean.phase2.capture").forEach { p ->
        System.getProperty(p)?.let { systemProperty(p, it) }
    }
    if (project.hasProperty("genesisArgs")) {
        // Split on any whitespace run + drop empties — the Makefile's optional $(if …) segments
        // (e.g. CHUNKS, or the --phase2 block) can leave a trailing/double space otherwise.
        args((project.property("genesisArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// From-genesis recurring-RATIFY certification driver (lode/plan/staking-ledger-from-genesis.md #47).
//   gradle :node-app:genesisRatify -PratifyArgs="--immutable <dir> --shelley-genesis <f>
//      --byron-genesis <f> --conway-genesis <f> --network preprod [--pparams <hex> --ratify-from <e>]"
tasks.register<JavaExec>("genesisRatify") {
    group = "application"
    description =
        "From-genesis recurring-RATIFY cert: replay an ImmutableDB, log the per-boundary candidate."
    mainClass.set("com.zw3rk.bean.node.replay.GenesisStakingReplayMain")
    classpath = sourceSets["main"].runtimeClasspath
    // Run from the repo root so the make target's repo-relative paths (config/<net>/*.json,
    // db/<net>/db/immutable) resolve — the JavaExec default working dir is the node-app subproject.
    workingDir = rootProject.projectDir
    maxHeapSize = project.findProperty("genesisHeap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // libsodium for the faster (byte-identical) Blake2b block-header hashing; resolve its absolute
    // path from the dev-shell library path (macOS strips DYLD_* from a forked JVM — the CRY-1 trick).
    val libDirs = listOf("DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
        .mapNotNull { System.getenv(it) }.flatMap { it.split(":") }
    val libsodium = libDirs.asSequence()
        .flatMap { d -> sequenceOf("$d/libsodium.dylib", "$d/libsodium.so") }
        .firstOrNull { File(it).isFile }
    (System.getProperty("cardano.bean.libsodium.path") ?: libsodium)?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    // Forward the RATIFY diagnostic flag (-Dcardano.bean.ratify.explain=true) to the forked JVM.
    System.getProperty("cardano.bean.ratify.explain")?.let {
        systemProperty("cardano.bean.ratify.explain", it)
    }
    if (project.hasProperty("ratifyArgs")) {
        // Split on any whitespace run + drop empties — the Makefile's optional $(if …) segments can
        // leave a double space when a flag (e.g. PPARAMS) is unset.
        args((project.property("ratifyArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Offline epoch-nonce (η) refold over a COPY of a from-genesis ChainDb — the RCA harness for the
// leios ep17 η divergence: drives the production FromGenesisEpochNonce fold over the settled
// canonical chain and prints η at every epoch transition (compare vs the live node's logged η).
//   gradle :node-app:etaRefold -PetaRefoldArgs="--immutable <dirCopy> --shelley-genesis <file>"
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

// Offline leadership-schedule probe — the η insurance tie-in: sweep an epoch's slots through the
// production leadership predicate with an independently computed η + σ and print the leader slots
// (compare vs the slots the live node logged at schedule emission).
//   gradle :node-app:etaScheduleProbe -PetaProbeArgs="--eta <hex> --from <slot> --to <slot>
//     --f 1/20 --vrf-skey <path> --sigma <num>/<den>"
tasks.register<JavaExec>("etaScheduleProbe") {
    group = "verification"
    description = "Probe one pool's leader slots for a given η/σ (η insurance tie-in)."
    mainClass.set("com.zw3rk.bean.node.replay.EtaScheduleProbeMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = "2g"
    if (project.hasProperty("etaProbeArgs")) {
        args((project.property("etaProbeArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Praos nonce continuation: seed from a copied praos-nonce checkpoint and fold peer-streamed
// headers to (and past) the stability point — finishes a frozen-candidate/next-η computation
// when the settled store has not crossed the freeze yet (η insurance check).
//   gradle :node-app:etaContinue -PetaContinueArgs="--checkpoint <copy> --peer host:port:magic
//     --first-slot-next-epoch <slot> --stability-window <slots>"
tasks.register<JavaExec>("etaContinue") {
    group = "verification"
    description = "Continue a praos-nonce checkpoint over peer headers to the freeze (η probe)."
    mainClass.set("com.zw3rk.bean.node.replay.EtaContinueMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = "2g"
    if (project.hasProperty("etaContinueArgs")) {
        args((project.property("etaContinueArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Oracle-compare harness for the from-genesis recurring-RATIFY cert (#47): diff bean's logged
// per-boundary candidates against a cardano-node's captured pparams.
//   gradle :node-app:genesisRatifyCompare -PcompareArgs="--log <out> --oracle-dir <dir>"
tasks.register<JavaExec>("genesisRatifyCompare") {
    group = "application"
    description = "Diff bean's genesis-ratify per-boundary candidates vs a cardano-node oracle."
    mainClass.set("com.zw3rk.bean.node.replay.GenesisRatifyCompareMain")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    if (project.hasProperty("compareArgs")) {
        args((project.property("compareArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// RCA diagnostic (work/v2ctx-rca): drive ONE target Conway tx through the production phase-2
// ScriptContext builder the way Phase2GenesisSoak does, dumping bean's built ScriptContext for a
// field-level diff vs the node (ctxdump). Run:
//   gradle :node-app:v2CtxRca -Pv2Args="<immutableDir> <txIdHex> <outDir> [stopChunk]"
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

// Decode-path A/B microbench (#20): legacy byte[]-copy path vs zero-copy slice path. Decode-only,
// single-threaded, reporting throughput and per-pass allocation. Run:
//   gradle :node-app:decodeBench -PdecodeArgs="<immutable-dir> <startChunk> <nChunks> <passes>"
tasks.register<JavaExec>("decodeBench") {
    group = "verification"
    description = "Bench the replay decode path: legacy byte[] copies vs zero-copy chunk slices."
    mainClass.set("com.zw3rk.bean.node.replay.DecodeBench")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("decodeHeap")?.toString() ?: "4g"
    // getCurrentThreadAllocatedBytes needs the com.sun.management extension (present on Temurin).
    jvmArgs("-XX:+UseG1GC")
    if (project.hasProperty("decodeArgs")) {
        args((project.property("decodeArgs") as String).split(" "))
    }
}

// M8-net: trustless from-genesis N2N sync — build a validated ImmutableDb from a peer (no Mithril).
//   gradle :node-app:fromGenesisSync -PsyncArgs="--db <file> --max <n> --window <w> [--host..]"
tasks.register<JavaExec>("fromGenesisSync") {
    group = "application"
    description = "Trustless from-genesis N2N sync: origin intersect -> blockfetch -> validate+store."
    mainClass.set("com.zw3rk.bean.node.sync.FromGenesisSyncMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("syncHeap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val libDirs = listOf("DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
        .mapNotNull { System.getenv(it) }.flatMap { it.split(":") }
    libDirs.asSequence()
        .flatMap { d -> sequenceOf("$d/libsodium.dylib", "$d/libsodium.so") }
        .firstOrNull { File(it).isFile }
        ?.let { systemProperty("cardano.bean.libsodium.path", it) }
    // The in-repo ed25519-dalek batch cdylib (make ed25519-batch-lib) — the settled-history witness
    // fast path (~2-3x). Optional: the sync keeps the libsodium per-verify if it is not built.
    val batchLib = project(":crypto-ffi-sodium")
        .file("native/ed25519-batch/target/release/${System.mapLibraryName("ed25519batch")}")
    if (batchLib.exists()) {
        systemProperty("cardano.bean.libed25519batch.path", batchLib.absolutePath)
    }
    if (project.hasProperty("syncArgs")) {
        args((project.property("syncArgs") as String).split(" "))
    }
}

// M8-net #29: turbo bulk-chunk sync — bypass the ChainSync header limit by pulling whole chunk
// files in parallel (local dir or HTTP mirror) and validating them with the sharded fold.
//   gradle :node-app:turboSync -PturboArgs="--dir <immutable> --byron-genesis <json> --db <file>"
//   gradle :node-app:turboSync -PturboArgs="--mirror <url> --chunks <n> --byron-genesis <json> --db <file>"
tasks.register<JavaExec>("turboSync") {
    group = "application"
    description = "Turbo bulk-chunk sync: parallel chunk download -> sharded validate -> store (no ChainSync)."
    mainClass.set("com.zw3rk.bean.node.sync.TurboChunkSyncMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("turboHeap")?.toString() ?: "20g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val libDirs = listOf("DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
        .mapNotNull { System.getenv(it) }.flatMap { it.split(":") }
    libDirs.asSequence()
        .flatMap { d -> sequenceOf("$d/libsodium.dylib", "$d/libsodium.so") }
        .firstOrNull { File(it).isFile }
        ?.let { systemProperty("cardano.bean.libsodium.path", it) }
    val batchLib = project(":crypto-ffi-sodium")
        .file("native/ed25519-batch/target/release/${System.mapLibraryName("ed25519batch")}")
    if (batchLib.exists()) {
        systemProperty("cardano.bean.libed25519batch.path", batchLib.absolutePath)
    }
    if (project.hasProperty("turboArgs")) {
        args((project.property("turboArgs") as String).split(" "))
    }
}

// M8-net: demonstrate PeerSharing discovery of the wider relay set.
//   gradle :node-app:discoverPeers -PdiscoverArgs="<magic> <perSeed> <seed:port,...>"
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

// M8-net research probe: intersect at origin on a live peer and dump the first ChainSync headers.
//   gradle :node-app:genesisSyncProbe -PprobeArgs="<host> <port> <magic> [n]"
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

// Relay fan-out probe: the same check a real peer does — handshake + ChainSync findIntersect against
// a relay's PUBLIC port — to confirm it serves a recent tip (reuses RelayHealthCheck). Run:
//   gradle :node-app:relayProbe -PprobeArgs="<host> <port> <magic> [tipSlot tipHashHex]"
tasks.register<JavaExec>("relayProbe") {
    group = "verification"
    description = "Probe a relay's public fan-out (handshake + ChainSync tip)."
    mainClass.set("com.zw3rk.bean.node.relay.RelayProbeMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("probeArgs")) {
        args((project.property("probeArgs") as String).split(" "))
    }
}

// Phase-0 relay-freshness canary spike (2026-07-17 RCA): follow a network node into a fresh window
// and log the served tip, to prove a network follow keeps a relay window fresh.
//   gradle :node-app:relayFreshnessSpike -PspikeArgs="<host> <port> <magic> [seconds]"
tasks.register<JavaExec>("relayFreshnessSpike") {
    group = "verification"
    description = "Spike: follow a network node into a fresh window; log served-tip freshness."
    mainClass.set("com.zw3rk.bean.node.relay.RelayFreshnessSpikeMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("spikeArgs")) {
        args((project.property("spikeArgs") as String).split(" "))
    }
}

// Unified relay-fleet health probe (relay-metrics plan §C): the reusable, aggregating replacement
// for the ad-hoc `RelayProbeMain` over `fly ssh`. In probe mode it emits per-machine TSV rows; in
// `--aggregate` mode it reads those rows from stdin and renders the one-screen fleet table — so
// `make relay-fly-health` collects each machine's localhost probe over fly ssh and pipes the lot
// here. standardInput is wired to System.in so the aggregate side can read the piped rows.
//   gradle :node-app:relayFleetHealth -PfleetArgs="preview:localhost:3001:2 preprod:localhost:3002:1"
//   … | gradle -q :node-app:relayFleetHealth -PfleetArgs="--aggregate"
tasks.register<JavaExec>("relayFleetHealth") {
    group = "verification"
    description = "Probe/aggregate relay-fleet health (reachability, tip, lag) into one table."
    mainClass.set("com.zw3rk.bean.node.relay.RelayFleetHealthMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    standardInput = System.`in`
    if (project.hasProperty("fleetArgs")) {
        args((project.property("fleetArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Self-contained network-fork CLI: `fork-scan` polls arbitrary nodes and reports same-height,
// different-hash forks; `am-i-forked` classifies whether OUR producer's tip sits on the network's
// branch or is forging ahead on a private fork (the leios-512 signature). Both reuse
// RelayFleetHealthMain's probe/detectForks/renderForkSection — see NetworkForkMain's javadoc.
//   gradle :node-app:networkFork -PnetArgs="fork-scan preview:host1:3001:2 preview:host2:3001:2"
//   gradle :node-app:networkFork -PnetArgs="am-i-forked --producer leios:h:3003:164 leios:ref:3003:164"
tasks.register<JavaExec>("networkFork") {
    group = "verification"
    description = "fork-scan / am-i-forked: detect network forks, or classify our producer vs. them."
    mainClass.set("com.zw3rk.bean.node.relay.NetworkForkMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("netArgs")) {
        args((project.property("netArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Tip-diffusion wavefront aggregator (TW-1 / #173). The `relay-tip-wavefront` make target's shell
// collector (scripts/relay-tip-wavefront.sh, reusing the #157 fly-logs pull) scrapes each machine's
// `📥 [tip-arrival]` lines into OBS-tagged TSV and pipes them here on stdin; `--aggregate` aligns them
// by block hash across the fleet and renders the recent-block wavefront (per-machine arrival Δ +
// slowest hop). Mirrors relayFleetHealth's collect/aggregate split. standardInput = System.in.
//   … OBS-line collector … | gradle -q :node-app:relayTipWavefront -PwavefrontArgs="--aggregate [--recent N]"
tasks.register<JavaExec>("relayTipWavefront") {
    group = "verification"
    description = "Aggregate scraped [tip-arrival] lines into the per-block diffusion wavefront."
    mainClass.set("com.zw3rk.bean.node.relay.TipWavefrontMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    standardInput = System.`in`
    if (project.hasProperty("wavefrontArgs")) {
        args((project.property("wavefrontArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Witness-verify A/B microbench (#21): libsodium per-verify vs ed25519-dalek batch, on a real
// witness-dense window. Run:
//   gradle :node-app:witnessBench -PwitnessArgs="<immutable-dir> <startChunk> <nChunks> <passes>"
tasks.register<JavaExec>("witnessBench") {
    group = "verification"
    description = "Bench UTXOW witness verify: libsodium per-verify vs ed25519-dalek batch."
    mainClass.set("com.zw3rk.bean.node.replay.WitnessBench")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("witnessHeap")?.toString() ?: "4g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val libDirs = listOf("DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
        .mapNotNull { System.getenv(it) }.flatMap { it.split(":") }
    libDirs.asSequence()
        .flatMap { d -> sequenceOf("$d/libsodium.dylib", "$d/libsodium.so") }
        .firstOrNull { File(it).isFile }
        ?.let { systemProperty("cardano.bean.libsodium.path", it) }
    val batchLib = project(":crypto-ffi-sodium")
        .file("native/ed25519-batch/target/release/${System.mapLibraryName("ed25519batch")}")
    if (batchLib.exists()) {
        systemProperty("cardano.bean.libed25519batch.path", batchLib.absolutePath)
    }
    if (project.hasProperty("witnessArgs")) {
        args((project.property("witnessArgs") as String).split(" "))
    }
}
