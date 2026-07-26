plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    api(project(":network-protocols"))
    implementation(project(":crypto"))
    testImplementation(project(":testkit"))
}
