plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    implementation(project(":ledger-conway"))
    implementation(project(":crypto"))
    implementation(project(":crypto-ffi-sodium"))
    implementation(project(":storage"))
    implementation(project(":network-protocols"))
    testImplementation(project(":testkit"))
}
