import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":relay-runtime"))
    implementation(zw3rkDependency(":node-diffusion"))
    implementation(zw3rkDependency(":crypto"))
}

application {
    mainClass.set("com.zw3rk.bean.node.relay.RelayMain")
    applicationDefaultJvmArgs =
        listOf(
            "--enable-native-access=ALL-UNNAMED",
            "--add-exports=java.base/sun.net.dns=ALL-UNNAMED")
}

fun registerRelayMain(
    name: String,
    main: String,
    property: String,
    descriptionText: String,
    standardInputEnabled: Boolean = false,
) {
    tasks.register<JavaExec>(name) {
        group = "application"
        description = descriptionText
        mainClass.set(main)
        classpath = sourceSets["main"].runtimeClasspath
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        if (standardInputEnabled) {
            standardInput = System.`in`
        }
        if (project.hasProperty(property)) {
            args(
                (project.property(property) as String)
                    .trim()
                    .split(Regex("\\s+"))
                    .filter { it.isNotEmpty() })
        }
    }
}

registerRelayMain(
    "relay",
    "com.zw3rk.bean.node.relay.RelayMain",
    "relayArgs",
    "Run the light fan-out relay.")
registerRelayMain(
    "relayAuthKeygen",
    "com.zw3rk.bean.node.relay.RelayAuthKeygen",
    "keygenArgs",
    "Mint a relay-auth key and cold-signed certificate.")
registerRelayMain(
    "relayProbe",
    "com.zw3rk.bean.node.relay.RelayProbeMain",
    "probeArgs",
    "Probe a relay's public fan-out.")
registerRelayMain(
    "relayFreshnessSpike",
    "com.zw3rk.bean.node.relay.RelayFreshnessSpikeMain",
    "spikeArgs",
    "Follow a network node into a fresh relay window.")
registerRelayMain(
    "relayFleetHealth",
    "com.zw3rk.bean.node.relay.RelayFleetHealthMain",
    "fleetArgs",
    "Probe or aggregate relay-fleet health.",
    true)
registerRelayMain(
    "relayTipWavefront",
    "com.zw3rk.bean.node.relay.TipWavefrontMain",
    "wavefrontArgs",
    "Aggregate relay tip-arrival wavefronts.",
    true)

val verifyLeanRelayDistribution by tasks.registering {
    group = "verification"
    description = "Reject heavyweight or unexpected jars in the deployable relay distribution."
    dependsOn(tasks.named("installDist"))

    doLast {
        val libDirectory = layout.buildDirectory.dir("install/relay-app/lib").get().asFile
        val jars = libDirectory.listFiles { file -> file.extension == "jar" }?.toList().orEmpty()
        check(jars.isNotEmpty()) { "relay-app installDist produced no jars in $libDirectory" }

        val allowedPrefixes =
            listOf(
                "relay-app-",
                "relay-runtime-",
                "node-diffusion-",
                "network-protocols-",
                "network-mux-",
                "storage-",
                "crypto-",
                "cbor-",
                "bcprov-jdk18on-")
        val unexpected = jars.map { it.name }.filter { name -> allowedPrefixes.none(name::startsWith) }
        check(unexpected.isEmpty()) {
            "relay-app installDist contains jars outside the lean allowlist: ${unexpected.sorted()}"
        }

        val maximumBytes = 12L * 1024 * 1024
        val actualBytes = jars.sumOf { it.length() }
        check(actualBytes <= maximumBytes) {
            "relay-app installDist jars total $actualBytes bytes; lean ceiling is $maximumBytes"
        }
    }
}

tasks.named("check") {
    dependsOn(verifyLeanRelayDistribution)
}
