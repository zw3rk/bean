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
