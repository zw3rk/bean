pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

rootProject.name = "kalxas-cardano-data"
apply(from = "gradle/zw3rk-cut-repository.settings.gradle.kts")

// Exact owner inventory. Inclusion is unconditional; cold proof remains pending.
include("bean-index", "dex-pending", "kalxas-chain-adapter", "kalxas-chain-model", "sentry-agent", "sentry-coordinator", "sentry-domain", "sentry-enricher", "sentry-event", "sentry-forktracker", "sentry-ingest", "sentry-protocol", "sentry-spool", "sentry-validator")
