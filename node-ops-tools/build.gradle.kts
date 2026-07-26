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
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
