plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    implementation(project(":cbor"))
    implementation(project(":ledger-conway"))
    implementation(project(":consensus"))
    implementation(project(":network-protocols"))
    implementation(project(":storage"))

    testImplementation(project(":testkit"))
}
