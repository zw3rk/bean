plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":network-protocols")) // api-exposes network-mux + cbor
    implementation(project(":storage"))
    implementation(project(":ledger-conway"))
    implementation(project(":crypto")) // KES/VRF/Ed25519/Blake2b for the forge loop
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
