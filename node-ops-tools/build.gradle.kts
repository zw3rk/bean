plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":bean-commons"))
    implementation(project(":node-diagnostics"))
    implementation(project(":node-diffusion"))
    implementation(project(":network-protocols"))
    implementation(project(":consensus"))
    implementation(project(":crypto"))
    implementation(project(":ledger-conway"))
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
