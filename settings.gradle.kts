pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

rootProject.name = "cardano-bean"
apply(from = "gradle/zw3rk-cut-repository.settings.gradle.kts")

// Exact owner inventory. Inclusion is unconditional; cold proof remains pending.
include("bean-platform", "benchmark", "cbor", "consensus", "crypto", "crypto-ffi-sodium", "ledger-byron", "ledger-conway", "ledger-dijkstra", "network-mux", "network-protocols", "node-app", "node-diagnostics", "node-diffusion", "node-observability-api", "plutus-uplc", "storage", "testkit")
