plugins {
    java
}

val cutGroup = "com.zw3rk.bean"
val cutVersion = providers.gradleProperty("zw3rkCutVersion").get()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

dependencies {
    implementation(enforcedPlatform("$cutGroup:bean-platform:$cutVersion"))
    implementation("$cutGroup:consensus:$cutVersion")
}
