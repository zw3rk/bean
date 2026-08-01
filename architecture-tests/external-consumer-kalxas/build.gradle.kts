plugins {
    application
}

val cutGroup = "com.zw3rk.bean"
val cutVersion = providers.gradleProperty("zw3rkCutVersion").get()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

sourceSets {
    main {
        // The runner copies the exact Kalxas-owned production source here.
        // This is owner source, never an zw3rk publication coordinate.
        java.srcDir("owner-source/dex-pending")
        java.srcDir("owner-source/kalxas-chain-model")
    }
}

configurations.configureEach {
    resolutionStrategy {
        failOnDynamicVersions()
        failOnChangingVersions()
        eachDependency {
            if (requested.group == cutGroup) {
                check(requested.version == null || requested.version == cutVersion) {
                    "zw3rk artifact ${requested.name} requested at ${requested.version}, expected $cutVersion"
                }
                useVersion(cutVersion)
                because("the standalone consumer resolves one exact immutable CUT-04 family")
            }
        }
    }
}

dependencies {
    implementation(enforcedPlatform("$cutGroup:bean-platform:$cutVersion"))
    implementation("$cutGroup:ledger-conway:$cutVersion")
    implementation("$cutGroup:network-protocols:$cutVersion")
    implementation("$cutGroup:storage:$cutVersion")
    implementation("$cutGroup:crypto:$cutVersion")
    implementation("$cutGroup:crypto-ffi-sodium:$cutVersion")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.2")
}

application {
    mainClass.set("com.kalxas.cut04.KalxasConsumerMain")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
}
