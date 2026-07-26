plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    api(project(":network-protocols"))
    implementation(project(":crypto"))
    testImplementation(project(":testkit"))
}
