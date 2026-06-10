plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    implementation(project(":ledger-conway"))
    testImplementation(project(":testkit"))
}
