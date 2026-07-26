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
        // The runner copies the exact Bitgongjakso-owned bean-commons production source here.
        // This is owner source, not an zw3rk artifact, project dependency, composite, or substitute.
        java.srcDir("owner-source/bean-commons")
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
    implementation("$cutGroup:cbor:$cutVersion")
    implementation("$cutGroup:network-protocols:$cutVersion")
    implementation("$cutGroup:node-diffusion:$cutVersion")
    implementation("$cutGroup:node-observability-api:$cutVersion")
    implementation("$cutGroup:consensus:$cutVersion")
    implementation("$cutGroup:ledger-conway:$cutVersion")
    implementation("$cutGroup:crypto:$cutVersion")
    implementation("$cutGroup:crypto-ffi-sodium:$cutVersion")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.2")
}

application {
    mainClass.set("kr.co.bitgongjakso.cut04.BitgongjaksoConsumerMain")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val sodiumLeaf = System.mapLibraryName("sodium")
    val sodiumPath = sequenceOf(
        "DYLD_FALLBACK_LIBRARY_PATH",
        "DYLD_LIBRARY_PATH",
        "LD_LIBRARY_PATH",
    )
        .mapNotNull(System::getenv)
        .flatMap { it.split(System.getProperty("path.separator")).asSequence() }
        .filter(String::isNotBlank)
        .map { file("$it/$sodiumLeaf") }
        .firstOrNull { it.isFile }
        ?: error("Bitgongjakso cold tests require an explicit Nix-provided $sodiumLeaf")
    systemProperty("cardano.bean.libsodium.path", sodiumPath.absolutePath)
}
