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
    implementation(project(":cbor"))
    implementation(project(":crypto"))
    implementation(project(":network-protocols"))
    implementation(project(":ledger-conway"))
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
