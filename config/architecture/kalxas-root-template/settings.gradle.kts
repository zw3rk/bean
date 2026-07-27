rootProject.name = "kalxas-cardano-data"

// Exact CUT-05B owner inventory. Inclusion is unconditional; the root remains structurally blocked.
include(
    "bean-index",
    "dex-pending",
    "kalxas-chain-model",
    "sentry-agent",
    "sentry-coordinator",
    "sentry-domain",
    "sentry-enricher",
    "sentry-event",
    "sentry-forktracker",
    "sentry-ingest",
    "sentry-protocol",
    "sentry-spool",
    "sentry-validator",
)
