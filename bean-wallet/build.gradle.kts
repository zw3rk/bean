import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    id("org.openjfx.javafxplugin") version "0.1.0"
    application
}

javafx {
    version = "23.0.2"
    modules("javafx.controls", "javafx.fxml", "javafx.graphics")
}

dependencies {
    implementation(zw3rkDependency(":cbor"))
    implementation(zw3rkDependency(":crypto"))
    // BIP32-Ed25519 (CIP-1852) HD derivation needs Ed25519 group ops that BouncyCastle does not
    // expose (arbitrary-scalar [n]·B, extended-key signing); those come from libsodium via the
    // sanctioned native leaf (rule 10 / ADR-0008). bean-wallet is on the native-access allow-list.
    implementation(zw3rkDependency(":crypto-ffi-sodium"))
    implementation(zw3rkDependency(":network-protocols"))
    implementation(zw3rkDependency(":ledger-conway"))
}

// The HD-derivation tests exercise SodiumBip32Ed25519 (FFM downcalls into libsodium); grant the
// same native access the app JVM gets. SodiumLibrary resolves libsodium via DYLD_/LD_LIBRARY_PATH,
// which the nix dev shell exports and the forked test JVM inherits.
tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

application {
    mainClass.set("com.zw3rk.bean.wallet.App")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("walletCli") {
    group = "application"
    description = "Run bean-wallet CLI (headless mode)."
    mainClass.set("com.zw3rk.bean.wallet.App")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    if (project.hasProperty("walletArgs")) {
        args((project.property("walletArgs") as String).split(" "))
    }
}

// Unified headless CLI: send (single payment), braid (chained self-payments — load-gen for the
// forge land-proof), pool reregister (wraps the proven PoolRegMain flow). Era-agnostic over N2C.
// See lode/runbooks/bean-wallet-cli.md.
//   gradle :bean-wallet:cli --args="send --help"        (or -PcliArgs="send --help")
tasks.register<JavaExec>("cli") {
    group = "application"
    description = "bean-wallet headless CLI: send, braid, pool — pass --args=\"<subcommand> ...\""
    mainClass.set("com.zw3rk.bean.wallet.cli.WalletCliMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    if (project.hasProperty("cliArgs")) {
        args((project.property("cliArgs") as String).split(" "))
    }
}

// Stake-pool re-registration (Dijkstra-native, magic-164) — build/sign/submit a pool metadata
// update over a bean N2C socket. Replaces the retired /tmp/leios-cli path. See
// lode/runbooks/leios-pool-reregistration.md.
//   gradle :bean-wallet:poolReregister -PregArgs="--socket ... --magic 164 ..."
tasks.register<JavaExec>("poolReregister") {
    group = "application"
    description = "Build, sign and submit a stake-pool re-registration (metadata update)."
    mainClass.set("com.zw3rk.bean.wallet.reg.PoolRegMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    if (project.hasProperty("regArgs")) {
        args((project.property("regArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("walletGui") {
    group = "application"
    description = "Launch bean-wallet GUI."
    mainClass.set("com.zw3rk.bean.wallet.App")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    val socket = project.findProperty("WALLET_SOCKET") as? String
        ?: System.getProperty("wallet.socket")
        ?: System.getenv("WALLET_SOCKET")
        ?: "db/node.socket"
    args("gui", "--socket", socket)
}

// HE-D6 reject-differential: submit manufactured-invalid txs to a STOCK cardano-node and confirm it
// rejects each (pins bean's reject set to the reference node's). Run on the node's host.
//   gradle :bean-wallet:rejectDiff -PrejectArgs="--socket <stock-node-socket> --magic 2"
tasks.register<JavaExec>("rejectDiff") {
    group = "verification"
    description = "Reject-side differential vs a stock cardano-node (HE-D6)."
    mainClass.set("com.zw3rk.bean.wallet.reject.RejectDifferentialMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    workingDir = rootProject.projectDir
    if (project.hasProperty("rejectArgs")) {
        args((project.property("rejectArgs") as String).split(" "))
    }
}
