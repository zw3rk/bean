pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

rootProject.name = "bitgongjakso-cardano-operations"
apply(from = "gradle/zw3rk-cut-repository.settings.gradle.kts")

// Exact owner inventory. Inclusion is unconditional; cold proof remains pending.
include("bean-commons", "bean-wallet", "node-ops-forge", "node-ops-perf", "node-ops-tools", "relay-app", "relay-runtime", "tx-fuzzer")
