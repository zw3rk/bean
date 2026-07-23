plugins {
    java
}

dependencies {
    api(project(":mid"))
    compileOnly(project(":leaf"))
    runtimeOnly(project(":leaf"))
    testImplementation(project(":mid"))
}
