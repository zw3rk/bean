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

import com.zw3rk.bean.build.resolveLibsodiumPath

plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":node-diagnostics"))
    implementation(project(":node-diffusion"))
    implementation(project(":node-observability-api"))
    implementation(project(":network-protocols")) // api-exposes network-mux + cbor
    implementation(project(":storage"))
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

    testImplementation(project(":testkit"))
    // S3 (fold-l0): run the S1 LiveLedger contract kit against TrackerLiveLedger. Test-scope
    // only; the dependency-direction gate excludes testImplementation edges.
    testImplementation(testFixtures(project(":consensus")))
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

// Make the shipped jar self-describing about its producer entry point, so a launcher never has to
// hardcode a fully-qualified class name that can drift out of step with the bytes it launches.
//
// It already did, with an outage: the io.iohk -> io.iog rename rewrote the class string in the
// deployed launchers while the deployed bundles still shipped io.iohk, and because nothing had
// restarted since, the mismatch stayed invisible until a restart turned a wedged preprod into a
// down preprod (ClassNotFoundException every 30s for ~5 minutes, 2026-08-03). The same hazard exists
// in the opposite direction the moment a post-rename bundle meets a launcher pinned to the old name.
//
// A launcher should therefore READ this attribute out of the jar and exec whatever it names:
//   MAIN=$(unzip -p "$BUNDLE"/lib/node-app-*.jar META-INF/MANIFEST.MF \
//            | awk -F': ' '/^Bean-Producer-Main-Class:/{print $2}' | tr -d '\r')
// A deliberate custom attribute rather than Main-Class: the `application` plugin owns Main-Class for
// its own start scripts (com.zw3rk.bean.node.Main), and the producer entry point is a different
// class. ProducerEntryPointTest pins that this name still resolves to a real launchable class.
val producerMainClass = "com.zw3rk.bean.node.FullNodeMain"

tasks.jar {
    manifest { attributes("Bean-Producer-Main-Class" to producerMainClass) }
}

// #61: embed the build's git short hash (the same identity the deploy bundle carries,
// cardano-bean-<git-short-hash>) as a classpath resource so the running producer can stamp its
// version into forge-restarts-<net>.csv for the forge PDF — replacing the manual append in the
// deploy swap script. Reproducible: `git rev-parse --short=12 HEAD` (fixed length — a bare
// --short varies with the repo's object count, so dists built on different hosts were not
// byte-identical), degrading to "unknown" when git or a .git dir is unavailable at build time
// (e.g. a source tarball), so the build never breaks.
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
                    ProcessBuilder("git", "rev-parse", "--short=12", "HEAD")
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
    // node-app unit tests that exercise FFM (libsodium, blst) need native access.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // EbTxStore keeps 10 GiB free by default; tests must not depend on the host's free disk.
    systemProperty("cardano.bean.ebTxs.compactMinFreeBytes", "0")
    // #77 follow-path fail-open toggles: a `-D` on the gradle CLI sets the property on the daemon,
    // not this forked test JVM — forward the kill-switch + quorum override so a test/soak can pin the
    // old ban-all behaviour or a custom quorum explicitly.
    listOf("cardano.bean.follow.failopen.off", "cardano.bean.follow.failopen.quorum").forEach { p ->
        System.getProperty(p)?.let { systemProperty(p, it) }
    }
    // Forward the libsodium absolute path to the forked test JVM (CRY-1), same as the fullNode/
    // genesisReplay run-tasks: a test that boots the real node (FullNodeBootHarnessTest) hits
    // NativeCrypto.requireLibsodiumEd25519. macOS strips DYLD_* from a forked JVM, so a `-D` on the
    // gradle CLI is the reliable channel. No-op when unset (the nix dev shell resolves libsodium via
    // DYLD on its own), so this does not change the in-shell test flow.
    System.getProperty("cardano.bean.libsodium.path")?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    // #156 Gate 1: the mainnet wedge replay reads real chain evidence (a copy of node-1's immutable
    // segments) from outside the repo — the bytes are never committed. Forward the pointer so the
    // test can find it; without it the test self-skips.
    System.getProperty("bean.evidence.dir")?.let { systemProperty("bean.evidence.dir", it) }
    // Mithril local-only real-data gates (opt-in, no default; see the mithril test package-info).
    System.getProperty("cardano.bean.mithril.realdata.dir")?.let {
        systemProperty("cardano.bean.mithril.realdata.dir", it)
    }
    // The boot-harness tests boot the REAL node, which calls NativeCrypto.requireLibsodiumEd25519()
    // exactly as production does. Ed25519 latches its verification backend on FIRST USE and then
    // refuses to swap it (CRY-1), and the default backend is the BouncyCastle lambda — so whichever
    // test in this shared JVM verifies a signature first latches BouncyCastle, and the later boot
    // cannot install libsodium. That made the harness pass alone and fail in the full suite purely
    // on class order. They run in their own JVM instead: see the bootHarnessTest task below, which
    // `check` depends on, so this splits the JVM without dropping the coverage.
    //
    // The same applies to EVERY test that drives FullNodeMain.run: the boot also arms the
    // process-global Leios wire latch (LeiosPrototype.arm, W35 without a dijkstra-genesis), which a
    // later W36 test in the same JVM cannot re-arm — Regression_w36_gateB_partial_withdrawal_closure
    // failed exactly that way when Regression_k_kparam_* first landed in the shared JVM. Any new
    // boot-driving class belongs in this list and in bootHarnessTest's include below.
    filter {
        excludeTestsMatching("*BootHarnessTest")
        excludeTestsMatching("*Regression_k_kparam_*")
        excludeTestsMatching("*Regression_k_fparam_*")
        // FS-W3: the catch-up parity harness boots the production composition (many times).
        excludeTestsMatching("*Regression_fs_w3_parity_harness*")
        // The budgeted forge benchmark runs only through `make forge-bench` (forgeBench below).
        excludeTestsMatching("*ForgeBodyBench")
        // The ~40-minute real-data soak regression runs only through `make soak-regression`.
        excludeTestsMatching("*Regression_v3cm_soak_validator_follows_enacted_cost_models")
        // The live fresh-Mithril-boot regression dials the network; only `make mithril-boot-regression`.
        excludeTestsMatching("*Regression_mithril_boot_stall_live_fresh_snapshot_boot")
    }
}

// Budgeted forge-body benchmark (make forge-bench): a 10,000-tx mempool through the production body
// closure, fresh and as a pre-build hit, checked against forge-bench-baseline.properties and the
// absolute caps. Never part of `check`. Knobs are BEAN_FORGE_BENCH* environment variables, which the
// forked test JVM inherits; see ForgeBodyBench.
tasks.register<Test>("forgeBench") {
    group = "verification"
    description = "Budgeted forge-body benchmark at production scale (make forge-bench)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    maxHeapSize = project.findProperty("forgeBenchHeap")?.toString() ?: "3g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    useJUnitPlatform()
    filter { includeTestsMatching("*ForgeBodyBench") }
    environment("BEAN_FORGE_BENCH", "1")
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    outputs.upToDateWhen { false }
}

// V3CM: the monitored soak over the preview epoch-646 snapshot and the chunks past the epoch-736
// cost-model growth, which must report zero phase-1 divergences (make soak-regression). About 40
// minutes and a 4 GiB replay, so it is excluded from `test` above; it self-skips without both
// evidence paths, which are local real chain data and never committed.
//   nix develop -c gradle :node-app:soakRegression -Dbean.v3cm.snapshot=<dir> -Dbean.v3cm.chunks=<dir>
tasks.register<Test>("soakRegression") {
    group = "verification"
    description = "Real-data monitored-soak regression across preview's epoch-736 parameter change."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    maxHeapSize = project.findProperty("soakHeap")?.toString() ?: "5g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    useJUnitPlatform()
    filter { includeTestsMatching("*Regression_v3cm_soak_validator_follows_enacted_cost_models") }
    listOf("bean.v3cm.snapshot", "bean.v3cm.chunks", "cardano.bean.libsodium.path").forEach { p ->
        System.getProperty(p)?.let { systemProperty(p, it) }
    }
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    outputs.upToDateWhen { false }
}

// mithril-boot-stall: a fresh Mithril snapshot boot with the relay flags (--peers + --ledger-peers,
// multi-peer, ledger gate ENFORCE) must adopt and reach the tip. LIVE (dials the public network) and
// minutes long, so excluded from `test` above; it self-skips without both paths.
//   nix develop -c gradle :node-app:mithrilBootRegression -Dbean.mithrilboot.snapshot=<ledger/slot dir> \
//     -Dbean.mithrilboot.genesis=<shelley-genesis.json>
tasks.register<Test>("mithrilBootRegression") {
    group = "verification"
    description = "Live fresh-Mithril-boot regression: multi-peer relay flags adopt and reach the tip."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    useJUnitPlatform()
    filter { includeTestsMatching("*Regression_mithril_boot_stall_live_fresh_snapshot_boot") }
    listOf(
        "bean.mithrilboot.snapshot",
        "bean.mithrilboot.genesis",
        "bean.mithrilboot.network",
        "bean.mithrilboot.peer",
        "bean.mithrilboot.budgetSeconds",
        "bean.mithrilboot.tipWithinSeconds",
        "bean.mithrilboot.out",
        "cardano.bean.libsodium.path",
    ).forEach { p -> System.getProperty(p)?.let { systemProperty(p, it) } }
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    outputs.upToDateWhen { false }
}

// σ-7 (task #33): the self-frozen-σ measurements against node-1's own settled ledger-checkpoint and
// the Mithril-certified per-epoch Cardano stake distribution. Split out of `test` because decoding a
// mainnet checkpoint materialises ~4M frozen credentials plus the reward map — far past the default
// test heap — and because the seed-vs-fold diff mmaps a 2 GB UTxO table. Both self-skip without
// -Dbean.evidence.dir, so `check` stays unaffected.
//   nix develop -c gradle :node-app:sigma7Measurement -Dbean.evidence.dir=$HOME/bean-156-evidence
tasks.register<Test>("sigma7Measurement") {
    group = "verification"
    description = "σ-7: measure bean's self-frozen σ against certified mainnet evidence."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    maxHeapSize = project.findProperty("sigmaHeap")?.toString() ?: "22g"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-XX:+UseG1GC")
    useJUnitPlatform()
    filter { includeTestsMatching("*Regression_156_sigma7_*") }
    // Forward the evidence pointer plus the production freeze diagnostics, so the offline fold
    // replay can print the SAME [freeze-diag] ΣutxoStake/Σrewards split the live producer does —
    // the only way to attribute a residual Δ to the UTxO half or the reward half. All read via
    // Boolean.getBoolean at class-init, so they must be set on the forked test JVM, not the daemon.
    listOf(
            "bean.evidence.dir",
            "bean.sigma7.seed",
            "cardano.bean.header.diag",
            "cardano.bean.freeze.perpool")
        .forEach { p -> System.getProperty(p)?.let { systemProperty(p, it) } }
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    outputs.upToDateWhen { false }
}

// Boot-harness isolation (see the exclude in tasks.test above): booting the real node installs the
// libsodium Ed25519 backend, which only succeeds while nothing has verified yet in this JVM. A
// dedicated JVM makes that precondition true regardless of what the other 2300+ unit tests do.
tasks.register<Test>("bootHarnessTest") {
    group = "verification"
    description = "Boot FullNodeMain to the follow seam in a dedicated JVM (Ed25519 latch isolation)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    useJUnitPlatform()
    filter {
        includeTestsMatching("*BootHarnessTest")
        // K-KPARAM: boots the real node six times to read the k each network's store is bounded by.
        includeTestsMatching("*Regression_k_kparam_*")
        // K-FPARAM / C-KESGEN: boots the real node to read the f and KES bounds the validator uses.
        includeTestsMatching("*Regression_k_fparam_*")
        // FS-W3: boots the production composition for the catch-up parity harness.
        includeTestsMatching("*Regression_fs_w3_parity_harness*")
    }
    // The harnesses boot fixture snapshots of a public network with --insecure-snapshot. Since F4
    // (pinned roots on by default) a public follower or producer takes that flag only with the
    // documented dev/test override, which this test JVM sets; the refusal itself is unit-tested in
    // MithrilSnapshotVerificationTest and Regression_f4_pinned_snapshot_roots_default_on.
    environment("BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT", "1")
    // Same daemon-vs-forked-JVM gotcha as tasks.test: forward the native paths the boot needs.
    listOf(
            "cardano.bean.libsodium.path",
            "cardano.bean.libblst.path")
        .forEach { p -> System.getProperty(p)?.let { systemProperty(p, it) } }
}
tasks.named("check") { dependsOn("bootHarnessTest") }

tasks.named<Test>("integrationTest") {
    // Same daemon-vs-forked-JVM gotcha as tasks.test above: forward the live-cardano-cli
    // cross-check's binary path (KesPeriodInfoLiveCliIT) so `-Dkes.crosscheck.cardanoCli=<path>`
    // on the gradle CLI actually reaches the test, not just the daemon.
    System.getProperty("kes.crosscheck.cardanoCli")
        ?.let { systemProperty("kes.crosscheck.cardanoCli", it) }
    // The opt-in inputs every other node-app integration suite gates on (an ImmutableDB, a
    // snapshot, a captured segment, a golden directory, a devnet endpoint): their skip messages say
    // "set -D<name>=<dir>", which on the gradle CLI reaches only the daemon. Forward every property
    // under these prefixes so that instruction works. The live-network switch is excluded: the
    // convention plugin derives `cardano.bean.it.live` from BEAN_IT_LIVE and stays its only source.
    val optInPrefixes =
        listOf(
            "cardano.bean.",
            "bean.",
            "snapshot.",
            "staking.crosscheck.",
            "offheap.crosscheck.",
            "sigma.",
            "devnet.",
            "preview.relay.",
            "leios.relay.",
            "forward.")
    System.getProperties().stringPropertyNames()
        .filter { name -> optInPrefixes.any { name.startsWith(it) } }
        .filter { it != "cardano.bean.it.live" }
        .forEach { systemProperty(it, System.getProperty(it)) }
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

// Read-only deploy gate. Queries an N2C socket. Does not submit.
//   nix develop -c gradle :node-app:deployGateCheck -PgateArgs="check --socket ... --network preview ..."
tasks.register<JavaExec>("deployGateCheck") {
    group = "application"
    description = "Read-only check: fee-pot under-credit and tag-3 datum hashes versus Koios."
    mainClass.set("com.zw3rk.bean.node.deploy.DeployGateCheckMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("gateArgs")) {
        args((project.property("gateArgs") as String).split(" ").filter { it.isNotBlank() })
    }
}

// Bench harness for the deploy-gate proof. Not the operator tool. serve refuses an existing
// socket path. rebuild refuses a non-empty --out. The operator script does not call this.
tasks.register<JavaExec>("deployGateHarness") {
    group = "application"
    description = "Bench only: serve, scan, or rebuild a local deploy-gate fixture. Not for operators."
    mainClass.set("com.zw3rk.bean.node.bench.DeployGateHarnessMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("harnessArgs")) {
        args((project.property("harnessArgs") as String).split(" ").filter { it.isNotBlank() })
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
    // Forward the default-off from-genesis validation-cost split to the forked JVM.
    System.getProperty("cardano.bean.validation.timers")?.let {
        systemProperty("cardano.bean.validation.timers", it)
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

// Follow the live Ouroboros Leios testnet (M9.1): chain-sync the Dijkstra RB chain + the Leios EB
// layer (LeiosNotify offers/votes + LeiosFetch EB bodies) over the mocked/demo wire. Defaults to the
// public Leios relay (leios-node.play.dev.cardano.org:3001, magic 164). With --listen it also relays
// (Level 1); with --vote-key DIR --voter-id N it also casts committee votes (Level 2).
//   gradle :node-app:leiosFollow \
//     -PleiosArgs="[--host H] [--port P] [--magic N] [--db DIR] [--listen PORT] [--vote-key DIR --voter-id N]"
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

// Emit a pool's Dijkstra Leios voting-key registration certificate (on-chain tag 19,
// cardano-ledger#6048) from its key directory. At the respin every pool must submit one in its
// first hour — the key is not committee-visible for two more epoch boundaries — and cardano-cli
// support for tag 19 is an unchecked box upstream, so this keeps us off that critical path.
//   gradle :node-app:leiosKeyCert -PleiosKeyCertArgs="--pool-keys DIR [--out FILE]"
tasks.register<JavaExec>("leiosKeyCert") {
    group = "application"
    description = "Emit a pool's tag-19 Leios voting-key registration certificate (CBOR hex)."
    mainClass.set("com.zw3rk.bean.node.leios.LeiosKeyRegistrationMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Resolve --pool-keys relative to the repo root, like leiosFollow, so a path an operator types
    // means the same thing from either directory.
    workingDir = rootProject.projectDir
    // Forward the PoP domain-separation-tag flip so the respin-day flag reaches the child JVM.
    System.getProperty("cardano.bean.leios.pop.dst")?.let {
        systemProperty("cardano.bean.leios.pop.dst", it)
    }
    if (project.hasProperty("leiosKeyCertArgs")) {
        args((project.property("leiosKeyCertArgs") as String).split(" ").filter { it.isNotBlank() })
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

// Count-mode soak of the monitored block-path rules over a Mithril snapshot plus the immutable
// chunks after it. Turns on script-plan counting for this process only. Does not set any
// *.blockEnforce property.
//   gradle :node-app:monitoredSoak -PsoakArgs="--snapshot <dir> --chunks <dir> --network preview --out report.json"
tasks.register<JavaExec>("monitoredSoak") {
    group = "verification"
    description = "Replay settled blocks through BlockValidator and report monitored-rule divergences."
    mainClass.set("com.zw3rk.bean.node.bench.MonitoredRuleSoakMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("soakHeap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("cardano.bean.script-plan.count", "true")
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    if (project.hasProperty("soakArgs")) {
        args((project.property("soakArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// HC21 Phase A: the cost of keeping queryable ledger states for the last k blocks, measured on a
// snapshot plus the chunks after it (retained heap, per-block deltas, reconstruction at depth d).
//   gradle :node-app:kStateMeasure -PkStateArgs="--snapshot <dir> --chunks <dir> --network preview
//     --out <prefix> --work <dir> [--journal-k 2160] [--blocks 6000] [--sample 1000]"
// It writes build/kstate.classpath, for running the same main on GraalVM by hand. No connection.
tasks.register<JavaExec>("kStateMeasure") {
    group = "verification"
    description = "Measure the retained size and reconstruction cost of past ledger states."
    mainClass.set("com.zw3rk.bean.node.bench.KStateMeasureMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("kStateHeap")?.toString() ?: "6g"
    // The classpath, for running the same main on another JVM (GraalVM) by hand.
    doFirst {
        layout.buildDirectory.file("kstate.classpath").get().asFile.writeText(classpath.asPath)
    }
    jvmArgs(
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.math=ALL-UNNAMED",
        "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
        "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
        "--add-opens=java.base/java.util.concurrent.locks=ALL-UNNAMED",
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-opens=java.base/java.time=ALL-UNNAMED",
        "--add-opens=java.base/java.util.function=ALL-UNNAMED",
        "--add-opens=java.base/jdk.internal.util=ALL-UNNAMED",
        "--add-opens=java.base/java.util.stream=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.ref=ALL-UNNAMED",
    )
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    if (project.hasProperty("kStateArgs")) {
        args((project.property("kStateArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// HC21 replay oracle: past-point LocalStateQuery answers on real data must equal the live answers
// recorded at the point (sessions held across settles), and the cost of a pin held a day.
//   gradle :node-app:pastPointOracle -PoracleArgs="--snapshot <dir> --chunks <dir> --network preview
//     --out <report.json> --work <dir> [--blocks 6000] [--sample 50] [--check 200]"
tasks.register<JavaExec>("pastPointOracle") {
    group = "verification"
    description = "Replay real blocks and check held past-point LocalStateQuery sessions."
    mainClass.set("com.zw3rk.bean.node.PastPointOracleMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("oracleHeap")?.toString() ?: "6g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    if (project.hasProperty("oracleArgs")) {
        args((project.property("oracleArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// The catch-up parity gate: one driver (conventional, stage or the retired residue path) over the real
// blocks after a snapshot, on the production composition, or the comparison of two digest files.
//   gradle :node-app:catchUpParity -PparityArgs="--driver stage --snapshot <dir> --chunks <dir> ..."
//   gradle :node-app:catchUpParity -PparityArgs="--compare a.digest b.digest"
// Use `make catch-up-parity`. Opens no network connection.
tasks.register<JavaExec>("catchUpParity") {
    group = "verification"
    description = "Run one driver of the catch-up parity gate, or compare two digests."
    mainClass.set("com.zw3rk.bean.node.bench.CatchUpParityMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("parityHeap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    if (project.hasProperty("parityArgs")) {
        args((project.property("parityArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// Adoption-latency samples for the multi-peer branch ledger gate. The timing flag is on for this
// process only. It does not set the gate mode (the main constructs MONITOR) and it does not set
// any *.blockEnforce or script-plan property.
//   gradle :node-app:gateLatency -PgateArgs="--snapshot <dir> --chunks <dir> --network preview --out report.json --work <dir>"
tasks.register<JavaExec>("gateLatency") {
    group = "verification"
    description = "Time MultiPeerBranchLedgerGate per block over settled chunks. Default-off in the node."
    mainClass.set("com.zw3rk.bean.node.bench.MultiPeerGateLatencyMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("gateHeap")?.toString() ?: "8g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("cardano.bean.multipeer.ledgerGate.timing", "true")
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    if (project.hasProperty("gateArgs")) {
        args((project.property("gateArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}

// From-genesis validating replay over a local ImmutableDB (genesis-sync #5): seed the Byron AVVM
// genesis, replay genesis→tip validating vkey witnesses + ADA value conservation, carrying the UTxO
// across era boundaries. The heap default is large because the live UTxO grows toward the tip.
//   gradle :node-app:genesisReplay -PgenesisArgs="--immutable <dir> --byron-genesis <file> --chunks N"
// Streaming from the Mithril CDN instead of a local ImmutableDB (verified, bounded on-disk window;
// for a host with a small disk; options in GenesisReplayMain's javadoc and USAGE.md):
//   gradle :node-app:genesisReplay -PgenesisHeap=10g -PgenesisArgs="--mithril-stream --network
//      mainnet --byron-genesis <file> ..."
tasks.register<JavaExec>("genesisReplay") {
    group = "application"
    description = "Validate the chain from genesis (witnesses + value conservation) over an ImmutableDB."
    mainClass.set("com.zw3rk.bean.node.replay.GenesisReplayMain")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = project.findProperty("genesisHeap")?.toString() ?: "12g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // libsodium gives the ~3.4x Ed25519 verify speedup (the replay's hot path). macOS strips DYLD_*
    // from a forked JVM, so resolve libsodium's absolute path from the dev-shell library path here
    // and pass it via -D (the same CRY-1 trick run-node.sh uses for the node). The replay requires
    // libsodium (NativeCrypto.requireLibsodiumEd25519) and fails at startup if it is not found.
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    // Forward the phase-2 soak system properties to the forked JVM. A `-D` on the gradle CLI sets
    // the property on the daemon, not on this JavaExec child — so the concurrent-evaluation toggle
    // (ADR-0029, cardano.bean.phase2.parallel=N) and the forensic-capture dir
    // (cardano.bean.phase2.capture=<dir>) must be propagated explicitly, like libsodium above.
    listOf(
        "cardano.bean.phase2.parallel",
        "cardano.bean.phase2.capture",
        // Default-off heap measurement (HeapProbe): sample every N chunks into a directory.
        "cardano.bean.replay.heapProbe",
        "cardano.bean.replay.heapProbeDir",
        "cardano.bean.replay.heapProbeCensus",
        // Default-off: round-trip every compact carried-UTxO entry against LedgerValidator.entryOf.
        "cardano.bean.replay.compactVerify",
        // Default-off from-genesis validation-cost split (ValidationTimers window lines).
        "cardano.bean.validation.timers",
    ).forEach { p ->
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
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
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
    resolveLibsodiumPath()?.let { systemProperty("cardano.bean.libsodium.path", it) }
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
    resolveLibsodiumPath()?.let { systemProperty("cardano.bean.libsodium.path", it) }
    // Forward the default-off from-genesis validation-cost split to the forked JVM.
    System.getProperty("cardano.bean.validation.timers")?.let {
        systemProperty("cardano.bean.validation.timers", it)
    }
    if (project.hasProperty("turboArgs")) {
        args((project.property("turboArgs") as String).split(" "))
    }
}

// Turbo-sync end-to-end test (`make turbo-sync-e2e`): fetch the first chunks of a Mithril network
// (certified), run turbo chunk sync over them and compare with the conventional fold and a pinned
// expectation. Runs from the TEST source set (TurboSyncE2eMain). Opens a connection only to fetch
// missing inputs; see lode/runbooks/turbo-sync-e2e.md.
tasks.register<JavaExec>("turboSyncE2e") {
    group = "verification"
    description = "Turbo-sync end-to-end: certified Mithril chunks -> turbo sync == conventional fold."
    mainClass.set("com.zw3rk.bean.node.sync.TurboSyncE2eMain")
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = rootProject.projectDir
    maxHeapSize = project.findProperty("turboHeap")?.toString() ?: "2g"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    (System.getProperty("cardano.bean.libsodium.path") ?: resolveLibsodiumPath())?.let {
        systemProperty("cardano.bean.libsodium.path", it)
    }
    if (project.hasProperty("e2eArgs")) {
        args((project.property("e2eArgs") as String).trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
    }
}
