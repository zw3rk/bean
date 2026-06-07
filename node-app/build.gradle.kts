plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":network-protocols")) // api-exposes network-mux + cbor
    implementation(project(":storage"))
    implementation(project(":ledger-conway"))
}

application {
    mainClass.set("com.zw3rk.bean.node.Main")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
