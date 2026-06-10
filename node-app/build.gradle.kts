plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":network-protocols")) // api-exposes network-mux + cbor
    implementation(project(":storage"))
    implementation(project(":ledger-conway"))
    implementation(project(":consensus"))
    implementation(project(":crypto")) // KES/Ed25519/Blake2b
    implementation(project(":crypto-ffi-sodium")) // VRF via FFM

    testImplementation("com.tngtech.archunit:archunit:1.3.0")
}

application {
    mainClass.set("com.zw3rk.bean.node.Main")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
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

// Full node: follow the network, diffuse the mempool over N2N, and serve N2C — so cardano-cli can
// submit through us and the tx reaches the network.
//   nix develop -c gradle :node-app:fullNode -PnodeArgs="--network preview --socket <path>"
tasks.register<JavaExec>("fullNode") {
    group = "application"
    description = "Run as a full node: follow + diffuse the mempool over N2N + serve N2C."
    mainClass.set("com.zw3rk.bean.node.FullNodeMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("nodeArgs")) {
        args((project.property("nodeArgs") as String).split(" "))
    }
}
